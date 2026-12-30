package com.deepseek.dshstudio.approval;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 插件拉起的 dsh 进程与 IDE 之间的回环审批服务（JDK 内置 HttpServer，无第三方依赖）。
 * <p>
 * 安全：只监听 {@code 127.0.0.1} 随机端口，鉴权 token 由 {@link SecureRandom} 生成并经环境变量
 * 只注入本次 dsh 子进程；不落盘、不进日志、不进诊断报告。请求体上限 2 MiB。
 * <p>
 * 失败策略：token 不匹配 401；预览解析失败、无 UI 接管、超时、异常一律回 {@code deny}（fail-closed），
 * 保证「没看清改动就不放行」。
 */
public final class DshIdeApprovalServer implements Disposable {

    private static final Logger LOG = Logger.getInstance(DshIdeApprovalServer.class);

    /** 审批等待超时（秒）；与桥接插件内 130s fetch 超时配合，确保 IDE 的 deny 总能先到。 */
    public static final int APPROVAL_TIMEOUT_SECONDS = 120;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    /** 工具窗口实现的审批展示回调。 */
    public interface UiHandler {
        /** 展示原生 diff，用户点击后调用 {@code onDecide.accept("allow" | "deny")}。 */
        void show(@NotNull DshApprovalRequest request, @NotNull Consumer<String> onDecide);
        /** 超时或进程停止时关闭当前待审批面板。 */
        void closeIfPending();
    }

    private final @NotNull Project project;
    private final @NotNull HttpServer server;
    private final @NotNull String token;
    private final Object approvalLock = new Object();
    private volatile @Nullable UiHandler uiHandler;
    private volatile boolean disposed;

    private DshIdeApprovalServer(@NotNull Project project, @NotNull HttpServer server, @NotNull String token) {
        this.project = project;
        this.server = server;
        this.token = token;
    }

    public static @NotNull DshIdeApprovalServer start(@NotNull Project project) throws IOException {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        String token = HexFormat.of().formatHex(raw);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        DshIdeApprovalServer instance = new DshIdeApprovalServer(project, server, token);
        server.createContext("/approve", instance::handle);
        server.setExecutor(null); // JDK 默认线程池
        server.start();
        return instance;
    }

    public @NotNull String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public @NotNull String token() {
        return token;
    }

    public void setUiHandler(@Nullable UiHandler handler) {
        this.uiHandler = handler;
    }

    public @Nullable UiHandler getUiHandler() {
        return uiHandler;
    }

    /** 静态生成审批响应 JSON，便于纯逻辑单测。 */
    public static @NotNull String responseJson(@NotNull String decision, @NotNull String reason) {
        return "{\"decision\":" + quote(decision) + ",\"reason\":" + quote(reason) + "}";
    }

    private void handle(@NotNull HttpExchange ex) {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())
                    || !"/approve".equals(ex.getRequestURI().getPath())) {
                send(ex, 404, responseJson("deny", "Unknown approval endpoint"));
                return;
            }
            String supplied = ex.getRequestHeaders().getFirst("X-Dsh-Approval-Token");
            if (supplied == null || !MessageDigest.isEqual(
                    supplied.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
                send(ex, 401, responseJson("deny", "Invalid approval token"));
                return;
            }
            byte[] body = readLimited(ex.getRequestBody(), MAX_BODY_BYTES);
            if (body == null) {
                try {
                    ex.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                } catch (IOException ignored) {
                    // 客户端可能已中断发送
                }
                send(ex, 413, responseJson("deny", "Approval body too large"));
                return;
            }
            String result = decide(DshApprovalRequest.fromJson(new String(body, StandardCharsets.UTF_8)));
            send(ex, 200, result);
        } catch (Exception e) {
            LOG.warn("IDE approval request failed", e);
            try {
                send(ex, 200, responseJson("deny", "IDE approval error: " + e.getMessage()));
            } catch (IOException ignored) {
                ex.close();
            }
        }
    }

    /** 串行执行审批，避免 agent 并发提交多个写调用时弹出多个 diff 互相覆盖。 */
    private @NotNull String decide(@NotNull DshApprovalRequest request) {
        synchronized (approvalLock) {
            if (disposed) return responseJson("deny", "IDE approval server stopped");
            DshApprovalPreview.Preview preview = request.preview;
            if (preview == null) {
                appendLog("[审批] 拒绝 " + request.toolName + "：无法解析改动内容（fail-closed）\n");
                return responseJson("deny", "Cannot preview file change from " + request.toolName);
            }
            CountDownLatch latch = new CountDownLatch(1);
            AtomicBoolean settled = new AtomicBoolean(false);
            String[] decision = {"deny"};
            String[] reason = {"Rejected in JetBrains IDE"};

            Consumer<String> onDecide = value -> {
                if (!settled.compareAndSet(false, true)) return;
                decision[0] = "allow".equals(value) ? "allow" : "deny";
                reason[0] = "allow".equals(value) ? "" : "Rejected by user in JetBrains IDE";
                latch.countDown();
            };

            UiHandler handler = uiHandler;
            if (handler == null || project.isDisposed()) {
                appendLog("[审批] 拒绝 " + preview.path + "：IDE 审批界面未就绪（请打开工具窗口）\n");
                return responseJson("deny", "IDE approval UI not available");
            }
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    handler.show(request, onDecide);
                } catch (Exception e) {
                    LOG.warn("Failed to show IDE approval diff", e);
                    appendLog("[审批] 显示原生 diff 失败: " + e.getMessage() + "（已自动拒绝）\n");
                    onDecide.accept("deny");
                }
            });

            try {
                boolean done = latch.await(APPROVAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (!done && settled.compareAndSet(false, true)) {
                    ApplicationManager.getApplication().invokeLater(handler::closeIfPending);
                    appendLog("[审批] 超时 " + APPROVAL_TIMEOUT_SECONDS + "s，自动拒绝 " + preview.path + "\n");
                    return responseJson("deny", "Approval timed out and was denied");
                }
                appendLog("[审批] " + preview.path + " → " + decision[0] + "\n");
                return responseJson(decision[0], reason[0]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (settled.compareAndSet(false, true)) {
                    ApplicationManager.getApplication().invokeLater(handler::closeIfPending);
                }
                return responseJson("deny", "Approval interrupted");
            }
        }
    }

    private void appendLog(@NotNull String text) {
        if (!project.isDisposed()) {
            com.deepseek.dshstudio.server.DshServerManager.getInstance(project).appendExternalLog(text);
        }
    }

    private static byte[] readLimited(@NotNull InputStream is, int max) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) >= 0) {
            total += n;
            if (total > max) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void send(@NotNull HttpExchange ex, int code, @NotNull String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static @NotNull String quote(@NotNull String raw) {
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

    @Override
    public void dispose() {
        disposed = true;
        UiHandler handler = uiHandler;
        if (handler != null) {
            ApplicationManager.getApplication().invokeLater(handler::closeIfPending);
        }
        server.stop(0);
    }
}
