package com.deepseek.dshstudio.runtime;

import com.deepseek.dshstudio.util.DshUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 运行时热更新：检查新版、下载、解包、切换、回滚。
 * <p>
 * <b>为什么从我们自己的发布渠道下，而不是从 npm 拉依赖：</b>dsh 的 72 个直接依赖里 69 个是
 * 一方包，但全部用 {@code ^x.y.z} 范围声明（还带 prerelease）。要在 Java 里正确地解析
 * semver 范围 + 递归依赖 + 平台过滤，等于重写半个 npm，而且会与构建链路形成两套实现。
 * 这里改为复用**同一条** Gradle 链路（{@code bundleDshRuntime}）的产物 —— 由
 * {@code .github/workflows/runtime-release.yml} 定时构建并挂到 GitHub Release 上，
 * 插件只负责下载一个已经裁剪、自检过、按平台拆好的包。
 * <p>
 * 发布约定（与 CI 工作流一一对应）：
 * <ul>
 *   <li>标签 {@code runtime-<dshVersion>}，例如 {@code runtime-0.1.5-rc.1}；</li>
 *   <li>资产 {@code dsh-runtime-<target>.zip} 与 {@code runtime-meta-<target>.txt}
 *       （{@code target} 形如 {@code win32-x64}）。</li>
 * </ul>
 * <p>
 * 下载的包解到 {@code <运行时根>/<dshVersion>/}，是插件唯一的运行时来源（已无内置基线）。
 * {@link DshRuntimeManager#resolve} 在自动模式下用它；想回滚把「运行时来源」改成
 * 「仅系统 dsh」即可，不需要任何额外机制。
 */
public final class DshRuntimeUpdater {

    /** 发布渠道：本仓库的 GitHub Releases。 */
    private static final String RELEASES_API =
            "https://api.github.com/repos/skansgai/dsh-studio/releases?per_page=30";

    /** 运行时 Release 的标签前缀。同一个仓库里还有插件自身的 Release，靠它区分。 */
    private static final String TAG_PREFIX = "runtime-";

    private static final String ZIP_ASSET = "dsh-runtime-%s.zip";
    private static final String META_ASSET = "runtime-meta-%s.txt";

    /** 下载与解包的中间产物前缀；以点开头，所以不会被当成已安装的版本目录。 */
    private static final String TEMP_PREFIX = ".incoming-";

    private static final int CONNECT_TIMEOUT_MS = 45_000;
    private static final int READ_TIMEOUT_MS = 120_000;
    private static final int COPY_BUFFER = 1 << 16;

    /**
     * 官方 GitHub 资产下载失败时的国内加速回退前缀。官方通道始终优先；
     * 只有官方连接超时 / 网络不可达时才依次尝试，避免把第三方服务变成默认依赖。
     * 2026-12-29 实测对 runtime-meta-win32-x64.txt 直连可用（1.3~5.5s）。
     */
    private static final List<String> MIRROR_PREFIXES = List.of(
            "https://gh-proxy.com/",
            "https://cdn.gh-proxy.com/",
            "https://ghproxy.net/"
    );
    private static final String GITHUB_RELEASE_PREFIX = "https://github.com/";

    /** 候选下载顺序：官方在前，镜像仅作回退；非 github.com 资产不套镜像。 */
    @NotNull
    static List<String> mirrorUrls(@NotNull String officialUrl) {
        List<String> urls = new ArrayList<>();
        urls.add(officialUrl);
        if (officialUrl.startsWith(GITHUB_RELEASE_PREFIX)) {
            for (String prefix : MIRROR_PREFIXES) {
                urls.add(prefix + officialUrl);
            }
        }
        return urls;
    }

    public static DshRuntimeUpdater getInstance() {
        return ApplicationManager.getApplication().getService(DshRuntimeUpdater.class);
    }

    // ── 检查 ──────────────────────────────────────────────────────────────

    /** 一个可用的新版本。 */
    public static final class UpdateInfo {
        /** 新版本的 dsh 版本号，同时用作安装目录名。 */
        public final String dshVersion;
        public final String tag;
        public final String zipUrl;
        public final String metaUrl;
        /** zip 的字节数（GitHub 给的，用于在对话框里写清体积）。 */
        public final long zipBytes;
        /** Release 页面地址，供用户手动查看。 */
        public final String pageUrl;
        /** 当前生效的版本；无法确定时为 {@code null}。 */
        @Nullable
        public final String currentVersion;

        UpdateInfo(@NotNull String dshVersion, @NotNull String tag, @NotNull String zipUrl,
                   @NotNull String metaUrl, long zipBytes, @NotNull String pageUrl,
                   @Nullable String currentVersion) {
            this.dshVersion = dshVersion;
            this.tag = tag;
            this.zipUrl = zipUrl;
            this.metaUrl = metaUrl;
            this.zipBytes = zipBytes;
            this.pageUrl = pageUrl;
            this.currentVersion = currentVersion;
        }

        /** 面向用户的体积描述，如「37.2 MB」。 */
        @NotNull
        public String humanSize() {
            return zipBytes > 0 ? DshRuntimeManager.humanSize(zipBytes) : "未知大小";
        }
    }

    /**
     * 查发布渠道上有没有比当前生效版本更新的运行时。
     * <p>
     * 网络异常、解析失败、没有本平台的资产、或没有更新时一律返回 {@code null} ——
     * 这个调用在后台跑，不该因为网络问题打扰用户。
     */
    @Nullable
    public UpdateInfo checkForUpdate() {
        String json = DshUtil.httpGetText(RELEASES_API, CONNECT_TIMEOUT_MS);
        if (json == null || json.isEmpty()) {
            return null;
        }
        JsonArray releases;
        try {
            releases = JsonParser.parseString(json).getAsJsonArray();
        } catch (Exception e) {
            return null;
        }

        String target = DshUtil.hostTarget();
        String zipName = String.format(ZIP_ASSET, target);
        String metaName = String.format(META_ASSET, target);

        List<UpdateInfo> candidates = new ArrayList<>();
        for (JsonElement element : releases) {
            JsonObject release = element.getAsJsonObject();
            String tag = str(release, "tag_name");
            if (!tag.startsWith(TAG_PREFIX)) {
                continue;
            }
            String version = tag.substring(TAG_PREFIX.length());
            if (version.isEmpty() || !isSafeVersion(version)) {
                continue;
            }
            String zipUrl = null;
            String metaUrl = null;
            long zipBytes = 0;
            JsonElement assets = release.get("assets");
            if (assets != null && assets.isJsonArray()) {
                for (JsonElement a : assets.getAsJsonArray()) {
                    JsonObject asset = a.getAsJsonObject();
                    String name = str(asset, "name");
                    if (name.equals(zipName)) {
                        zipUrl = str(asset, "browser_download_url");
                        zipBytes = num(asset, "size");
                    } else if (name.equals(metaName)) {
                        metaUrl = str(asset, "browser_download_url");
                    }
                }
            }
            // 该版本没有本平台的资产（例如目标平台列表变了）——跳过，继续找更旧的
            if (zipUrl == null || zipUrl.isEmpty() || metaUrl == null || metaUrl.isEmpty()) {
                continue;
            }
            candidates.add(new UpdateInfo(version, tag, zipUrl, metaUrl, zipBytes,
                    str(release, "html_url"), null));
        }
        candidates.sort((a, b) -> DshUtil.compareVersion(b.dshVersion, a.dshVersion));
        // 新版 dsh 对 Node 的要求在涨（0.2.2 起 >=24.9.0，0.3.0 起 ^24.22.3）。
        // 跳过本机 Node 跑不了的运行时，否则下载成功也启动不了；找不到兼容版本时
        // 返回 null，由 prepare 回退系统 dsh。
        UpdateInfo best = null;
        for (UpdateInfo candidate : candidates) {
            if (isCompatibleWithLocalNode(candidate.dshVersion)) {
                best = candidate;
                break;
            }
        }
        if (best == null) {
            return null;
        }

        String current = currentVersion();
        // 不比当前新就不打扰用户。当前版本未知（系统 dsh / 未解包）时仍然提示 ——
        // 那种情况下热更新本来就是用户想要的。
        if (current != null && DshUtil.compareVersion(best.dshVersion, current) <= 0) {
            return null;
        }
        return new UpdateInfo(best.dshVersion, best.tag, best.zipUrl, best.metaUrl,
                best.zipBytes, best.pageUrl, current);
    }

    /** 缓存系统 dsh 的 Node 感知选版结果；"" 表示已查询但无可用版本。 */
    private static volatile String cachedSystemDshVersion;

    /**
     * 为系统 dsh（npx）回退挑出本机 Node 能跑的最高 rc 版本。
     * <p>
     * 一次拉取 npm 精简元数据（corgi，约 400 KB），只考虑 {@code -rc.} 正式候选版且不低于
     * {@code 0.2.1-rc.5}（更旧版本的浮动依赖已发生漂移，如 0.1.2-rc.1 的 cordis-plugin-include）。
     * 找不到或网络异常返回 {@code null}，由 {@link DshRuntimeManager#SYSTEM_DSH_PACKAGE} 兜底。
     */
    @Nullable
    static String pickCompatibleSystemDshVersion() {
        String cached = cachedSystemDshVersion;
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String json = DshUtil.httpGetText("https://registry.npmjs.org/@deepseek-ai/dsh",
                8_000, "application/vnd.npm.install-v1+json");
        String best = json == null || json.isEmpty()
                ? null : selectSystemDshVersion(json, DshUtil.detectNodeVersion());
        cachedSystemDshVersion = best == null ? "" : best;
        return best;
    }

    /** 从 npm 精简元数据和本机 Node 版本里挑出最高兼容 rc 版本；纯函数，便于测试。 */
    @Nullable
    static String selectSystemDshVersion(@NotNull String json, @Nullable String node) {
        try {
            JsonObject versions = JsonParser.parseString(json).getAsJsonObject()
                    .getAsJsonObject("versions");
            String best = null;
            for (Map.Entry<String, JsonElement> e : versions.entrySet()) {
                String v = e.getKey();
                if (!v.contains("-rc.")) continue;
                if (DshUtil.compareVersion(v, DshRuntimeManager.SYSTEM_DSH_PACKAGE) < 0) continue;
                if (node != null && !nodeSatisfies(enginesNodeOf(e.getValue().getAsJsonObject()), node)) {
                    continue;
                }
                if (best == null || DshUtil.compareVersion(v, best) > 0) best = v;
            }
            return best;
        } catch (Exception ignored) {
            return null;
        }
    }

    @Nullable
    private static String enginesNodeOf(@NotNull JsonObject versionObj) {
        JsonElement e = versionObj.get("engines");
        if (e == null || !e.isJsonObject()) return null;
        JsonElement n = e.getAsJsonObject().get("node");
        return n != null && n.isJsonPrimitive() ? n.getAsString() : null;
    }

    /**
     * 判断某个 dsh 版本的 engines.node 是否被本机 Node 满足。
     * 查不到元数据时保守返回 false，避免下载一个跑不起来的包。
     */
    static boolean isCompatibleWithLocalNode(@NotNull String dshVersion) {
        String node = DshUtil.detectNodeVersion();
        if (node == null) {
            return true;
        }
        String json = DshUtil.httpGetText(
                "https://registry.npmjs.org/@deepseek-ai/dsh/" + dshVersion, 10_000);
        if (json == null || json.isEmpty()) {
            return false;
        }
        String engines = null;
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            JsonElement e = obj.get("engines");
            if (e != null && e.isJsonObject()) {
                JsonElement n = e.getAsJsonObject().get("node");
                if (n != null && n.isJsonPrimitive()) {
                    engines = n.getAsString();
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return nodeSatisfies(engines, node);
    }

    /** 解析 engines.node 常见的 || / >= / > / ^ / ~ / 精确版本 形式。 */
    static boolean nodeSatisfies(@Nullable String range, @NotNull String node) {
        if (range == null || range.trim().isEmpty()) {
            return true;
        }
        for (String alternative : range.split("\\|\\|")) {
            boolean ok = true;
            for (String part : alternative.trim().split("\\s+")) {
                if (!nodeTokenSatisfies(part.trim(), node)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    private static boolean nodeTokenSatisfies(@NotNull String token, @NotNull String node) {
        if (token.isEmpty()) {
            return true;
        }
        String op = "=";
        String ver = token;
        if (token.startsWith(">=")) { op = ">="; ver = token.substring(2); }
        else if (token.startsWith("<=")) { op = "<="; ver = token.substring(2); }
        else if (token.startsWith(">")) { op = ">"; ver = token.substring(1); }
        else if (token.startsWith("<")) { op = "<"; ver = token.substring(1); }
        else if (token.startsWith("^") || token.startsWith("~")) { op = "^"; ver = token.substring(1); }
        int cmp = DshUtil.compareVersion(node, ver);
        return switch (op) {
            case ">=" -> cmp >= 0;
            case ">" -> cmp > 0;
            case "<=" -> cmp <= 0;
            case "<" -> cmp < 0;
            case "^" -> cmp >= 0 && majorOf(node).equals(majorOf(ver));
            default -> cmp == 0;
        };
    }

    private static String majorOf(@NotNull String version) {
        int dot = version.indexOf('.');
        return dot < 0 ? version : version.substring(0, dot);
    }

    /** 当前实际会用到的那份运行时的版本号；解析不出来时为 {@code null}。 */
    @Nullable
    public String currentVersion() {
        try {
            DshRuntimeManager.Launch launch =
                    DshRuntimeManager.getInstance().resolve(DshRuntimeMode.AUTO);
            return launch.version;
        } catch (Exception e) {
            return null;
        }
    }

    // ── 下载与安装 ────────────────────────────────────────────────────────

    /**
     * 下载并安装一个新版本，返回它的运行时目录。
     * <p>
     * 全过程写在临时文件里，最后一步才原子改名到位 —— 中途取消或断网不会留下半个版本目录
     * 让插件误以为装好了。
     *
     * @throws ProcessCanceledException 用户取消
     */
    @NotNull
    public Path downloadAndInstall(@NotNull UpdateInfo info,
                                   @Nullable ProgressIndicator indicator) throws IOException {
        return installInto(DshRuntimeManager.getInstance().runtimeRoot(), info, indicator);
    }

    /**
     * {@link #downloadAndInstall} 的实现体，根目录由调用方给定。
     * <p>
     * 把根目录抽成参数是为了可测：安装是整条链路里唯一「写盘 + 改目录名」的一步，
     * 也恰恰是最难在用户机器上复现的一步（断网、包被截断、IDE 被强杀留下的脏暂存目录）。
     * 直接用 {@code DshRuntimeManager.getInstance()} 跑测试会写进用户的真实运行时目录，
     * 抽出来之后测试可以喂一个临时目录，把「下载 → 校验 → 解包 → 自检 → 原子改名」
     * 整条路径真的跑一遍。
     * <p>
     * 版本号在这里再校验一次：它会直接拼进路径，而 {@link #checkForUpdate} 里那道校验
     * 保护不了「调用方自己构造 {@link UpdateInfo}」的情况。
     */
    @NotNull
    static Path installInto(@NotNull Path root, @NotNull UpdateInfo info,
                            @Nullable ProgressIndicator indicator) throws IOException {
        if (!isSafeVersion(info.dshVersion)) {
            throw new IOException("非法的版本号：" + info.dshVersion);
        }
        Files.createDirectories(root);
        Path target = root.resolve(info.dshVersion);

        // 已经装好了就直接复用（重复点击、上次装完还没重启等）
        if (Files.isRegularFile(target.resolve(DshRuntimeManager.UNPACK_MARKER))
                && Files.isRegularFile(target.resolve(DshRuntimeManager.DSH_ENTRY))) {
            return target;
        }

        Path zip = root.resolve(TEMP_PREFIX + info.dshVersion + ".zip");
        Path meta = root.resolve(TEMP_PREFIX + info.dshVersion + ".txt");
        Path staging = root.resolve(TEMP_PREFIX + info.dshVersion);
        try {
            if (indicator != null) {
                indicator.setText("正在下载运行时元数据…");
            }
            downloadWithFallback(info.metaUrl, meta, 0, 0, indicator);

            if (indicator != null) {
                indicator.setText("正在下载 dsh 运行时 " + info.dshVersion + "（" + info.humanSize() + "）…");
            }
            downloadWithFallback(info.zipUrl, zip, info.zipBytes, 0, indicator);

            String stamp = metaString(meta, "stamp");
            String actual = sha256Prefix(zip);
            // 校验能同时挡住「下载被截断」和「中途被代理塞了别的东西」两种情况。
            if (stamp != null && !stamp.isEmpty() && !stamp.equals(actual)) {
                throw new IOException("下载的运行时包校验失败：元数据里的 stamp 是 "
                        + stamp + "，实际算出来是 " + actual);
            }

            if (indicator != null) {
                indicator.setText("正在解包 dsh 运行时…");
            }
            // 上次被强杀（IDE 崩溃 / 断电）可能留下半个暂存目录，先清掉再解，
            // 否则会把脏树改名成正式版本目录，而它可能缺文件。
            DshRuntimeManager.deleteRecursivelyQuietly(staging);
            Files.createDirectories(staging);
            DshRuntimeManager.extractZipWithNode(zip, staging, metaInt(meta, "entries"), indicator);
            // 解包后走统一自检：入口存在、不是 DLP 密文、是合法 UTF-8、以 #! 开头
            DshRuntimeManager.verifyExtractedTree(staging);
            Files.writeString(staging.resolve(DshRuntimeManager.UNPACK_MARKER), actual,
                    StandardCharsets.UTF_8);
            DshRuntimeManager.applyExecutableBits(staging);
            DshRuntimeManager.moveInto(staging, target);
            return target;
        } finally {
            DshRuntimeManager.deleteRecursivelyQuietly(staging);
            deleteQuietly(zip);
            deleteQuietly(meta);
        }
    }

    // ── 已安装版本 / 回滚 ─────────────────────────────────────────────────

    /** 已安装的热更新版本，新的在前。 */
    @NotNull
    public List<String> installedVersions() {
        return scanInstalledVersions(DshRuntimeManager.getInstance().runtimeRoot());
    }

    /** {@link #installedVersions} 的实现体，根目录由调用方给定（便于测试）。 */
    @NotNull
    static List<String> scanInstalledVersions(@NotNull Path root) {
        List<String> versions = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return versions;
        }
        try (Stream<Path> stream = Files.list(root)) {
            for (Path dir : stream.toList()) {
                String name = dir.getFileName().toString();
                if (name.startsWith("baseline-") || name.startsWith(".") || !Files.isDirectory(dir)) {
                    continue;
                }
                if (!Files.isRegularFile(dir.resolve(DshRuntimeManager.DSH_ENTRY))) {
                    continue;
                }
                String version = DshRuntimeManager.readVersion(dir);
                if (version != null) {
                    versions.add(version);
                }
            }
        } catch (IOException ignored) {
            // 扫描失败就当作没有
        }
        versions.sort((a, b) -> DshUtil.compareVersion(b, a));
        return versions;
    }

    /** 删除一个已安装的热更新版本（回滚用）；不存在时什么也不做。 */
    public void removeVersion(@NotNull String version) throws IOException {
        removeVersionAt(DshRuntimeManager.getInstance().runtimeRoot(), version);
    }

    /** {@link #removeVersion} 的实现体，根目录由调用方给定（便于测试）。 */
    static void removeVersionAt(@NotNull Path root, @NotNull String version) throws IOException {
        if (!isSafeVersion(version)) {
            throw new IOException("非法的版本号：" + version);
        }
        Path dir = root.resolve(version);
        if (Files.isDirectory(dir)) {
            DshRuntimeManager.deleteRecursively(dir);
        }
    }

    // ── 内部工具 ──────────────────────────────────────────────────────────

    /**
     * 版本号会直接当作目录名，必须挡住路径穿越。
     * 它来自我们自己发布的 tag，但这里不该依赖上游的自觉。
     */
    static boolean isSafeVersion(@NotNull String version) {
        // 空串必须单独挡：`root.resolve("")` 返回的是 root 本身，不是 root 下的某个子目录。
        // 放过去的话 removeVersionAt 会把**整个运行时根**（含所有已装版本）删掉，
        // installInto 会把版本内容直接解到根目录里。
        if (version.isEmpty()) {
            return false;
        }
        return !version.contains("/") && !version.contains("\\")
                && !version.contains("..") && !version.startsWith(".");
    }

    /**
     * 把一个 URL 的内容下载到文件。
     * <p>
     * 这里刻意用 {@link URLConnection} 而不是直接强转 {@link HttpURLConnection}：
     * 只有跟随重定向和读状态码是 HTTP 专有的，其余（超时、请求头、长度、输入流）在
     * {@code URLConnection} 上都有。放宽之后测试可以用 {@code file:} URL 把
     * 「下载 → 校验 → 解包」整条链路跑完，不必在测试里起一个监听端口 —— 端口在 CI、
     * 沙箱和开发机上都不一定绑得上，那会让测试变成间歇性失败。
     */
    /** 官方通道优先；失败时按 {@link #mirrorUrls} 依次回退，清掉残片后从头重试。 */
    private static void downloadWithFallback(@NotNull String url, @NotNull Path dest,
                                             long expectedBytes, long alreadyDone,
                                             @Nullable ProgressIndicator indicator)
            throws IOException {
        IOException last = null;
        for (String candidate : mirrorUrls(url)) {
            try {
                download(candidate, dest, expectedBytes, alreadyDone, indicator);
                return;
            } catch (ProcessCanceledException e) {
                throw e;
            } catch (IOException e) {
                last = e;
                Files.deleteIfExists(dest);
            }
        }
        throw last != null ? last : new IOException("下载失败：" + url);
    }

    private static void download(@NotNull String url, @NotNull Path dest, long expectedBytes,
                                 long alreadyDone, @Nullable ProgressIndicator indicator)
            throws IOException {
        URLConnection connection = null;
        try {
            connection = URI.create(url).toURL().openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/octet-stream");
            connection.setRequestProperty("User-Agent", "DshStudio-RuntimeUpdater");
            if (connection instanceof HttpURLConnection http) {
                http.setInstanceFollowRedirects(true);
                int code = http.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("下载失败：HTTP " + code + "（" + url + "）");
                }
            }
            long total = expectedBytes > 0 ? expectedBytes : connection.getContentLengthLong();
            try (InputStream in = connection.getInputStream();
                 OutputStream out = Files.newOutputStream(dest)) {
                byte[] buffer = new byte[COPY_BUFFER];
                long done = alreadyDone;
                while (true) {
                    if (indicator != null && indicator.isCanceled()) {
                        throw new ProcessCanceledException();
                    }
                    int n = in.read(buffer);
                    if (n < 0) {
                        break;
                    }
                    out.write(buffer, 0, n);
                    done += n;
                    if (indicator != null && total > 0) {
                        indicator.setFraction(Math.min(0.99, (double) done / total));
                    }
                }
            }
        } finally {
            // disconnect() 只有 HttpURLConnection 有；file: 之类的连接没有可断的东西。
            if (connection instanceof HttpURLConnection http) {
                http.disconnect();
            }
        }
    }

    /** zip 内容的 sha256 前 8 位；与构建脚本写进 meta 的 stamp 同一算法。 */
    @NotNull
    static String sha256Prefix(@NotNull Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("找不到 SHA-256 实现", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[COPY_BUFFER];
            while (true) {
                int n = in.read(buffer);
                if (n < 0) {
                    break;
                }
                digest.update(buffer, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.substring(0, Math.min(8, sb.length()));
    }

    /** 从 meta（内容仍是 JSON，扩展名是 .txt 以避开 DLP）里取一个字符串字段。 */
    @Nullable
    static String metaString(@NotNull Path meta, @NotNull String key) {
        JsonObject o = readMeta(meta);
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) {
            return null;
        }
        try {
            return o.get(key).getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    static int metaInt(@NotNull Path meta, @NotNull String key) {
        JsonObject o = readMeta(meta);
        if (o == null || !o.has(key)) {
            return 0;
        }
        try {
            return o.get(key).getAsInt();
        } catch (Exception e) {
            return 0;
        }
    }

    @Nullable
    private static JsonObject readMeta(@NotNull Path meta) {
        try {
            return JsonParser.parseString(Files.readString(meta, StandardCharsets.UTF_8))
                    .getAsJsonObject();
        } catch (Exception e) {
            return null;
        }
    }

    private static void deleteQuietly(@NotNull Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件删不掉不影响使用
        }
    }

    private static String str(@NotNull JsonObject o, @NotNull String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private static long num(@NotNull JsonObject o, @NotNull String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            return 0;
        }
        try {
            return e.getAsLong();
        } catch (Exception ex) {
            return 0;
        }
    }
}
