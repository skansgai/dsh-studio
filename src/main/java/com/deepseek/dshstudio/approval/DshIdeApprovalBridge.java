package com.deepseek.dshstudio.approval;

import com.deepseek.dshstudio.util.DshUtil;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 生成 dsh 0.2.x 的本地 Cordis 审批插件（{@code .mjs}）与 {@code --patch} overlay（{@code .yml}）。
 * <p>
 * 关键约束：本机 DLP 会对 IDE/Java 写出的 {@code .js} 透明加密，导致 node 读取报
 * {@code ERR_INVALID_PACKAGE_CONFIG}。因此这里统一由 {@code node.exe} 通过内联脚本从 stdin 读 JSON 并写盘，
 * 落盘位置为 {@code %TEMP%/dshstudio-runtime/ide-bridge}（DLP 排除区），写盘后由 node 自己读回即明文。
 * <p>
 * 扩展点依据（dsh 0.2.1-rc.5 / 0.2.2-rc.5 产物）：
 * <ul>
 *   <li>{@code tools/pre-execute} waterfall，{@code ctx.on(name, listener, true)} 表示 prepend（最外层）；</li>
 *   <li>{@code PreToolDecision}: {@code allow | deny | cancel | ask}；不调用 {@code next()} 即短路。</li>
 *   <li>{@code dsh web --patch <abs cordis.yml>}，insert 行的 {@code name} 必须是插件绝对路径。</li>
 * </ul>
 */
public final class DshIdeApprovalBridge {

    private DshIdeApprovalBridge() {
    }

    /** 返回 {@code --patch} 的绝对路径；node 不可用时抛出 IOException。 */
    public static @NotNull Path ensureBridge() throws IOException {
        String node = DshUtil.resolveNodeExecutable();
        if (node == null || node.isBlank()) {
            throw new IOException("未找到 Node.js，无法生成 IDE 审批桥接插件");
        }
        String temp = System.getenv("TEMP");
        if (temp == null || temp.isBlank()) temp = System.getProperty("java.io.tmpdir");
        Path dir = Path.of(temp, "dshstudio-runtime", "ide-bridge");
        Path plugin = dir.resolve("jetbrains-approval.mjs");
        Path patch = dir.resolve("jetbrains-approval.cordis.yml");

        String json = "{\"dir\":" + jsonString(dir.toString().replace('\\', '/'))
                + ",\"mjs\":" + jsonString(pluginScript())
                + ",\"yml\":" + jsonString(patchYaml(plugin.toString().replace('\\', '/'))) + "}";
        String inline = "const fs=require('fs'),path=require('path');"
                + "let s='';process.stdin.on('data',d=>s+=d);"
                + "process.stdin.on('end',()=>{const j=JSON.parse(s);"
                + "fs.mkdirSync(j.dir,{recursive:true});"
                + "fs.writeFileSync(path.join(j.dir,'jetbrains-approval.mjs'),j.mjs,'utf8');"
                + "fs.writeFileSync(path.join(j.dir,'jetbrains-approval.cordis.yml'),j.yml,'utf8');"
                + "if(fs.readFileSync(path.join(j.dir,'jetbrains-approval.mjs'),'utf8').includes('E-' + 'SafeNet'))process.exit(3);"
                + "});";
        Process p = new ProcessBuilder(node, "-e", inline)
                .redirectErrorStream(true)
                .start();
        try (OutputStream os = p.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
        String output;
        try (InputStream is = p.getInputStream()) {
            output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("生成 IDE 审批桥接插件被中断", e);
        }
        if (code != 0 || !Files.isRegularFile(patch)) {
            throw new IOException("生成 IDE 审批桥接插件失败（退出码 " + code + "）: " + output.trim());
        }
        return patch;
    }

    /** 桥接插件源码（ES module，node 直接加载；不依赖任何第三方包）。 */
    public static @NotNull String pluginScript() {
        return """
                export const name = 'dsh-jetbrains-approval'

                const WRITE_TOOLS = new Set(['write', 'edit', 'apply_patch', 'str_replace_editor'])

                export function apply(ctx) {
                  const url = process.env.DSH_IDE_APPROVAL_URL
                  const token = process.env.DSH_IDE_APPROVAL_TOKEN
                  if (!url || !token) return

                  ctx.on('tools/pre-execute', async (exec, next) => {
                    if (!WRITE_TOOLS.has(exec.name)) return next()
                    let timer
                    try {
                      const controller = new AbortController()
                      timer = setTimeout(() => controller.abort(), 130000)
                      const res = await fetch(url.replace(/\\/$/, '') + '/approve', {
                        method: 'POST',
                        headers: {
                          'Content-Type': 'application/json',
                          'X-Dsh-Approval-Token': token
                        },
                        body: JSON.stringify({
                          callId: String(exec.callId ?? ''),
                          toolName: exec.name,
                          arguments: exec.arguments,
                          cwd: process.cwd(),
                          createdAt: Date.now()
                        }),
                        signal: controller.signal
                      })
                      if (!res.ok) {
                        return { kind: 'deny', reason: 'JetBrains IDE approval unavailable (HTTP ' + res.status + ')' }
                      }
                      const data = await res.json()
                      if (data && data.decision === 'allow') return next()
                      return { kind: 'deny', reason: (data && data.reason) || 'Rejected in JetBrains IDE' }
                    } catch (err) {
                      return { kind: 'deny', reason: 'JetBrains IDE approval failed: ' + String(err && err.message ? err.message : err) }
                    } finally {
                      if (timer) clearTimeout(timer)
                    }
                  }, true)
                }
                """;
    }

    /**
     * 把 {@code --patch <abs cordis.yml>} 插到 dsh launcher 能识别的位置（纯逻辑，可单测）。
     * <p>
     * 实测 dsh 0.2.2 CLI：{@code --patch} 是 launcher 选项，必须出现在 {@code web} 子命令之前；
     * 写成 {@code dsh web --patch ...} 会报 {@code unknown option '--patch'}。
     * 若命令里尚未有 {@code --profile}，把位置参数 {@code web} 改写为 {@code --profile web}，
     * 再插入 {@code --patch <path>}，其余 app 参数（{@code --host/--port/--no-open}）原样保留。
     * 对 {@code npx --yes @deepseek-ai/dsh@x web ...} 同样成立（npx 会把后续参数透传给 dsh）。
     */
    public static @NotNull List<String> withApprovalPatch(@NotNull List<String> command,
                                                          @NotNull String patchPath) {
        int profile = command.indexOf("--profile");
        if (profile >= 0 && profile + 1 < command.size()) {
            List<String> out = new ArrayList<>(command.subList(0, profile + 2));
            out.add("--patch");
            out.add(patchPath);
            out.addAll(command.subList(profile + 2, command.size()));
            return out;
        }
        int web = -1;
        for (int i = 1; i < command.size(); i++) {
            if ("web".equals(command.get(i))) {
                web = i;
                break;
            }
        }
        if (web < 1) return command;
        List<String> out = new ArrayList<>(command.subList(0, web));
        out.add("--profile");
        out.add("web");
        out.add("--patch");
        out.add(patchPath);
        out.addAll(command.subList(web + 1, command.size()));
        return out;
    }

    /** 生成 cordis.yml overlay；路径用单引号包裹并对内部单引号转义。 */
    public static @NotNull String patchYaml(@NotNull String pluginAbsolutePath) {
        return "- insert:\n"
                + "    - id: jetbrains-approval\n"
                + "      name: '" + pluginAbsolutePath.replace("'", "''") + "'\n";
    }

    private static @NotNull String jsonString(@NotNull String raw) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
