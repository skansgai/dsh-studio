package com.deepseek.dshstudio.diagnostics;

import com.deepseek.dshstudio.DshStudioConstants;
import com.deepseek.dshstudio.runtime.DshNodeChecker;
import com.deepseek.dshstudio.runtime.DshRuntimeManager;
import com.deepseek.dshstudio.runtime.DshRuntimeMode;
import com.deepseek.dshstudio.runtime.DshRuntimeUpdater;
import com.deepseek.dshstudio.server.DshServerManager;
import com.deepseek.dshstudio.settings.DshProjectSettings;
import com.deepseek.dshstudio.settings.DshSettingsState;
import com.deepseek.dshstudio.util.DshUtil;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationInfo;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import java.awt.Component;
import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 一键导出诊断报告：把环境、设置、运行时状态与最近 Server Log 汇总成单个文本文件，
 * 便于用户直接发给维护者排查（启动失败、下载失败、DLP 加密、端口冲突等）。
 *
 * <p><b>安全底线</b>：报告里绝不出现明文鉴权 token —— 渲染完成后统一走 {@link #redact(String, List)}，
 * 覆盖 URL 的 {@code ?token=}、JSON/键值形式的 token 字段，以及明确传入的 secret 字面量。
 * 报告本身不写任何 API Key（那些存在 dsh 自己的 DSH_HOME 里，插件不读取）。
 *
 * <p>{@link #render(Context)} 与 {@link #redact(String, List)} 是纯静态方法，可直接单测；
 * {@link #collect(Project)} 只在 IDE 运行时调用，逐项做防御性 try/catch，任何一项取不到都不影响出报告。
 */
public final class DshDiagnosticReport {

    /** 报告里保留的 Server Log 尾部长度（字符）；完整日志始终留在工具窗口里。 */
    private static final int LOG_TAIL_CHARS = 20_000;

    private static final Pattern TOKEN_IN_QUERY =
            Pattern.compile("(?i)([?&]?\\btoken=)[^&\\s\"'<>\\],;]+");
    private static final Pattern TOKEN_IN_JSON =
            Pattern.compile("(?i)(\"(?:serverAuthToken|authToken|launchToken|token)\"\\s*:\\s*\")[^\"]*(\")");
    private static final Pattern TOKEN_IN_KV =
            Pattern.compile("(?i)(\\b(?:serverAuthToken|authToken|launchToken)\\s*[:=]\\s*)[^\\s,\"';&<>]+");
    private static final String REDACTED = "<REDACTED>";

    private DshDiagnosticReport() {
    }

    /** 报告所需的全部原始信息（纯数据，不含 IDE 对象，便于构造测试数据）。 */
    public static final class Context {
        public String generatedAt = "";
        public String ideName = "";
        public String ideVersion = "";
        public String pluginVersion = "";
        public String os = "";
        public String javaVersion = "";

        public String nodeStatus = "";
        public String runtimeMode = "";
        public String runtimeLocation = "";
        public String runtimeEffective = "";
        public String runtimeDir = "";
        public String runtimeNodeReadable = "";
        public String dshHome = "";
        public String installedHotVersions = "";
        public String lastResolveNote = "";

        public String serverUrlSetting = "";
        public String serverUrlEffective = "";
        public String isAutoManaged = "";
        public String expectedPort = "";
        public String allocatedPort = "";
        public String workingDirectory = "";
        public String commandTemplate = "";
        public String resolvedCommand = "";
        public String serverAuthTokenConfigured = "";
        public String launchTokenCaptured = "";
        public String serverState = "";
        public String reachable = "";
        public String managedProcessAlive = "";
        public String portOwnerPids = "";
        public String embeddedBrowser = "";
        public String autoStart = "";
        public String keepProcess = "";

        public String recentLog = "";
        /** 需要按字面量额外遮蔽的 secret（launch token、项目 serverAuthToken 等）。 */
        public final List<String> secrets = new ArrayList<>();
    }

    // ── 纯逻辑：脱敏与渲染 ────────────────────────────────────────────────

    /**
     * 遮蔽常见 token 形态（URL query、JSON、key=value）。
     */
    @NotNull
    public static String redact(@NotNull String text) {
        return redact(text, List.of());
    }

    /**
     * 先按字面量遮蔽显式传入的 secret，再按模式遮蔽 token 形态。
     * 传入 {@code null} 或过短的 secret 会被忽略，避免误伤普通文本。
     */
    @NotNull
    public static String redact(@NotNull String text, @Nullable List<String> secrets) {
        String out = text;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && secret.length() >= 4 && !REDACTED.equals(secret)) {
                    out = out.replace(secret, REDACTED);
                }
            }
        }
        out = TOKEN_IN_QUERY.matcher(out).replaceAll("$1" + REDACTED);
        out = TOKEN_IN_JSON.matcher(out).replaceAll("$1" + REDACTED + "$2");
        out = TOKEN_IN_KV.matcher(out).replaceAll("$1" + REDACTED);
        return out;
    }

    /** 把 {@link Context} 渲染成单个 UTF-8 文本文件（已脱敏）。 */
    @NotNull
    public static String render(@NotNull Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("# DeepSeek Harness Studio 诊断报告\n");
        sb.append("生成时间：").append(nz(ctx.generatedAt)).append("\n");
        sb.append("说明：本报告已自动遮蔽鉴权 token；不包含模型 API Key。\n\n");

        section(sb, "IDE 与环境");
        kv(sb, "IDE", ctx.ideName);
        kv(sb, "IDE 版本 / API", ctx.ideVersion);
        kv(sb, "已安装插件版本", ctx.pluginVersion);
        kv(sb, "操作系统", ctx.os);
        kv(sb, "Java", ctx.javaVersion);
        kv(sb, "Node.js", ctx.nodeStatus);

        section(sb, "运行时");
        kv(sb, "运行时来源设置", ctx.runtimeMode);
        kv(sb, "运行时位置设置", ctx.runtimeLocation);
        kv(sb, "当前生效", ctx.runtimeEffective);
        kv(sb, "运行时目录", ctx.runtimeDir);
        kv(sb, "node 可读性自检", ctx.runtimeNodeReadable);
        kv(sb, "DSH_HOME", ctx.dshHome);
        kv(sb, "已下载热更新版本", ctx.installedHotVersions);
        if (!nz(ctx.lastResolveNote).isEmpty()) {
            kv(sb, "最近一次降级说明", ctx.lastResolveNote);
        }

        section(sb, "服务器与项目设置");
        kv(sb, "服务器地址设置", ctx.serverUrlSetting);
        kv(sb, "服务器地址（实际）", ctx.serverUrlEffective);
        kv(sb, "实例管理方式", ctx.isAutoManaged);
        kv(sb, "期望端口", ctx.expectedPort);
        kv(sb, "已分配端口", ctx.allocatedPort);
        kv(sb, "工作目录（workspace 根）", ctx.workingDirectory);
        kv(sb, "启动命令模板", ctx.commandTemplate);
        kv(sb, "实际启动命令", ctx.resolvedCommand);
        kv(sb, "项目 Token 已配置", ctx.serverAuthTokenConfigured);
        kv(sb, "启动 Token 已捕获", ctx.launchTokenCaptured);
        kv(sb, "服务器状态", ctx.serverState);
        kv(sb, "服务器可达", ctx.reachable);
        kv(sb, "进程由本插件管理", ctx.managedProcessAlive);
        kv(sb, "端口占用 PID", ctx.portOwnerPids);
        kv(sb, "内嵌浏览器（JCEF）", ctx.embeddedBrowser);
        kv(sb, "打开工具窗口时自动启动", ctx.autoStart);
        kv(sb, "项目关闭后保留进程", ctx.keepProcess);

        section(sb, "最近 Server Log（已脱敏）");
        sb.append("```\n").append(tailLog(ctx.recentLog)).append("\n```\n");
        sb.append("\n---\n");
        sb.append("排查提示：若日志出现 E-SafeNet 乱码、ERR_INVALID_PACKAGE_CONFIG 或 "
                + "atomic-write: timed out，请把「运行时位置」设到未被企业安全软件加密的目录，"
                + "或在设置页清理运行时后重试。\n");

        return redact(sb.toString(), ctx.secrets);
    }

    private static void section(@NotNull StringBuilder sb, @NotNull String title) {
        sb.append("## ").append(title).append("\n");
    }

    private static void kv(@NotNull StringBuilder sb, @NotNull String key, @Nullable String value) {
        sb.append("- ").append(key).append("：").append(nz(value)).append("\n");
    }

    @NotNull
    private static String nz(@Nullable String value) {
        return value == null ? "" : value;
    }

    @NotNull
    private static String tailLog(@Nullable String log) {
        String s = nz(log);
        if (s.length() <= LOG_TAIL_CHARS) {
            return s;
        }
        return "...（仅保留最近 " + LOG_TAIL_CHARS + " 字符，共 " + s.length() + " 字符）\n"
                + s.substring(s.length() - LOG_TAIL_CHARS);
    }

    // ── IDE 运行时采集 ────────────────────────────────────────────────────

    /** 采集当前项目与 IDE 的诊断信息（含少量子进程探测，请勿在 EDT 调用）。 */
    @NotNull
    public static Context collect(@NotNull Project project) {
        Context ctx = new Context();
        ctx.generatedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        try {
            ApplicationInfo info = ApplicationInfo.getInstance();
            ctx.ideName = info.getFullApplicationName();
            ctx.ideVersion = info.getStrictVersion() + " / API " + info.getApiVersion();
        } catch (Exception e) {
            ctx.ideName = "未知（" + e.getClass().getSimpleName() + "）";
        }
        ctx.pluginVersion = DshUtil.getInstalledPluginVersion();
        ctx.os = System.getProperty("os.name", "") + " " + System.getProperty("os.version", "")
                + " (" + System.getProperty("os.arch", "") + ")";
        ctx.javaVersion = System.getProperty("java.version", "");
        try {
            ctx.nodeStatus = DshNodeChecker.check().describe();
        } catch (Exception e) {
            ctx.nodeStatus = "探测失败：" + e.getMessage();
        }

        DshSettingsState state = DshSettingsState.getInstance();
        DshProjectSettings ps = DshProjectSettings.getInstance(project);
        DshRuntimeManager rt = DshRuntimeManager.getInstance();
        DshServerManager manager = DshServerManager.getInstance(project);

        ctx.runtimeMode = state.runtimeMode;
        ctx.runtimeLocation = state.runtimeLocation;
        try {
            DshRuntimeManager.Launch launch = rt.resolve(DshRuntimeMode.fromId(state.runtimeMode));
            ctx.runtimeEffective = launch.source.label
                    + (launch.version == null ? "" : " · dsh " + launch.version)
                    + " · " + String.join(" ", launch.prefix);
            if (launch.warning != null) {
                ctx.lastResolveNote = launch.warning;
            }
            if (launch.dir != null) {
                ctx.runtimeDir = launch.dir.toString();
                ctx.runtimeNodeReadable = DshRuntimeManager.nodeCanReadRuntime(launch.dir)
                        ? "是（node 可读）" : "否（疑似企业 DLP 加密）";
            } else {
                ctx.runtimeDir = "（系统 dsh，无本地运行时目录）";
                ctx.runtimeNodeReadable = "不适用（系统 dsh）";
            }
        } catch (Exception e) {
            ctx.runtimeEffective = "解析失败：" + e.getMessage();
            ctx.runtimeDir = "未知";
            ctx.runtimeNodeReadable = "未知";
        }
        try {
            ctx.dshHome = rt.resolveDshHome(state);
        } catch (Exception e) {
            ctx.dshHome = "未知（" + e.getMessage() + "）";
        }
        try {
            List<String> versions = DshRuntimeUpdater.getInstance().installedVersions();
            ctx.installedHotVersions = versions.isEmpty() ? "无" : String.join("、", versions);
        } catch (Exception e) {
            ctx.installedHotVersions = "未知";
        }
        try {
            String note = rt.peekLastResolveNote();
            if (note != null && !note.isEmpty()) {
                ctx.lastResolveNote = ctx.lastResolveNote.isEmpty()
                        ? note : ctx.lastResolveNote + "；" + note;
            }
        } catch (Exception ignored) {
            // 不影响报告
        }

        ctx.serverUrlSetting = isBlank(ps.serverUrl) ? "（空＝自动管理）" : ps.serverUrl;
        ctx.serverUrlEffective = ps.effectiveServerUrl();
        ctx.isAutoManaged = ps.isAutoManaged()
                ? "自动模式（插件为本项目独立拉起 dsh 进程）"
                : "手动模式（直接连接已填写的地址）";
        ctx.expectedPort = String.valueOf(ps.startPort);
        ctx.allocatedPort = ps.allocatedPort > 0 ? String.valueOf(ps.allocatedPort) : "（尚未分配）";
        ctx.workingDirectory = ps.resolvedWorkingDirectory();
        ctx.commandTemplate = isBlank(state.serverCommand)
                ? DshStudioConstants.DEFAULT_SERVER_COMMAND : state.serverCommand;
        try {
            ctx.resolvedCommand = String.join(" ",
                    DshUtil.resolveCommandLine(state, ps, project));
        } catch (Exception e) {
            ctx.resolvedCommand = "解析失败：" + e.getMessage();
        }
        String projectToken = ps.normalizedServerAuthToken();
        ctx.serverAuthTokenConfigured = projectToken.isEmpty() ? "否" : "是（已脱敏）";
        if (!projectToken.isEmpty()) {
            ctx.secrets.add(projectToken);
        }
        String launchToken = manager.getLaunchToken();
        ctx.launchTokenCaptured = isBlank(launchToken) ? "否" : "是（已脱敏）";
        if (!isBlank(launchToken)) {
            ctx.secrets.add(launchToken);
        }
        ctx.serverState = manager.getState().name();
        ctx.reachable = String.valueOf(manager.isReachable());
        ctx.managedProcessAlive = String.valueOf(manager.isManagedProcessAlive());
        try {
            int port = URI.create(ctx.serverUrlEffective).getPort();
            ctx.portOwnerPids = port > 0
                    ? String.valueOf(DshUtil.findPortOwnerPids(port))
                    : "（无法从地址解析端口）";
        } catch (Exception e) {
            ctx.portOwnerPids = "未知（" + e.getMessage() + "）";
        }
        ctx.embeddedBrowser = state.useEmbeddedBrowser ? "启用" : "禁用";
        ctx.autoStart = state.autoStartServer ? "启用" : "禁用";
        ctx.keepProcess = state.keepDshRunningAfterProjectClose ? "启用" : "禁用";
        ctx.recentLog = manager.getLogText();

        return ctx;
    }

    private static boolean isBlank(@Nullable String s) {
        return s == null || s.trim().isEmpty();
    }

    // ── 导出入口 ──────────────────────────────────────────────────────────

    /**
     * 一键导出：后台采集 → EDT 选保存路径 → 后台写 UTF-8 文件并弹通知。
     * 全程不阻塞 EDT 超过选文件对话框的时间。
     */
    public static void export(@NotNull Project project, @Nullable Component parent) {
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "生成诊断报告", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                String content;
                try {
                    content = render(collect(project));
                } catch (Throwable t) {
                    showNotification("生成诊断报告失败",
                            t.getClass().getSimpleName() + ": " + t.getMessage(),
                            NotificationType.ERROR);
                    return;
                }
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (project.isDisposed()) {
                        return;
                    }
                    JFileChooser chooser = new JFileChooser();
                    chooser.setDialogTitle("导出 DeepSeek Harness 诊断报告");
                    chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
                    chooser.setSelectedFile(new File(defaultFileName()));
                    if (chooser.showSaveDialog(parent) != JFileChooser.APPROVE_OPTION) {
                        return;
                    }
                    File target = chooser.getSelectedFile();
                    ApplicationManager.getApplication().executeOnPooledThread(() -> {
                        try {
                            Path path = target.toPath();
                            if (path.getParent() != null) {
                                Files.createDirectories(path.getParent());
                            }
                            Files.writeString(path, content, StandardCharsets.UTF_8);
                            showNotification("诊断报告已导出",
                                    "已保存到：" + path + "<br>鉴权 token 已脱敏，可直接发给维护者。",
                                    NotificationType.INFORMATION);
                        } catch (Exception e) {
                            ApplicationManager.getApplication().invokeLater(() ->
                                    JOptionPane.showMessageDialog(parent,
                                            "写入诊断报告失败：" + e.getMessage(),
                                            "导出诊断报告", JOptionPane.ERROR_MESSAGE));
                        }
                    });
                });
            }
        });
    }

    @NotNull
    public static String defaultFileName() {
        return "dshstudio-diagnostics-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date())
                + ".txt";
    }

    private static void showNotification(@NotNull String title, @NotNull String html, @NotNull NotificationType type) {
        ApplicationManager.getApplication().invokeLater(() -> {
            try {
                NotificationGroupManager.getInstance()
                        .getNotificationGroup(DshStudioConstants.NOTIFICATION_GROUP_ID)
                        .createNotification(title, html, type)
                        .notify(null);
            } catch (Exception ignored) {
                // 通知不可用时静默（报告已生成）
            }
        });
    }
}
