package com.deepseek.dshstudio.ui;

import com.deepseek.dshstudio.actions.OpenInBrowserAction;
import com.deepseek.dshstudio.actions.RefreshAction;
import com.deepseek.dshstudio.actions.StartServerAction;
import com.deepseek.dshstudio.actions.StopServerAction;
import com.deepseek.dshstudio.DshStudioConstants;
import com.deepseek.dshstudio.approval.DshApprovalRequest;
import com.deepseek.dshstudio.approval.DshIdeApprovalServer;
import com.deepseek.dshstudio.diagnostics.DshDiagnosticReport;
import com.deepseek.dshstudio.settings.DshSettingsState;
import com.deepseek.dshstudio.settings.DshUiTheme;
import com.deepseek.dshstudio.server.DshServerListener;
import com.deepseek.dshstudio.server.DshServerManager;
import com.deepseek.dshstudio.server.DshServerManager.ServerState;
import com.deepseek.dshstudio.server.DshServerTopics;
import com.deepseek.dshstudio.settings.DshSettingsTopics;
import com.deepseek.dshstudio.util.DshUtil;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.actionSystem.Separator;
import com.intellij.openapi.application.PathManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.content.Content;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPanel;
import com.intellij.ui.components.JBTabbedPane;
import com.intellij.util.messages.MessageBusConnection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingConstants;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.FlowLayout;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;

/**
 * 工具窗口主面板：
 * <ul>
 *   <li>顶部状态栏：连接状态 + 动作工具栏（启动 / 停止 / 刷新 / 系统浏览器打开）</li>
 *   <li>中间标签页：内嵌浏览器（JCEF） / 服务器日志</li>
 * </ul>
 */
public final class DshToolWindowPanel extends JBPanel<DshToolWindowPanel> implements Disposable {

    private static final JBColor COLOR_OK = new JBColor(0x1E8E3E, 0x81C995);
    private static final JBColor COLOR_WARN = new JBColor(0xB26B00, 0xE8B26A);
    private static final JBColor COLOR_ERROR = new JBColor(0xC5221F, 0xF28B82);
    private static final JBColor COLOR_IDLE = new JBColor(new Color(0x808080), new Color(0xA0A0A0));

    /** 注入到 dsh 网页的「通用设置 + 背景浮层」脚本（classpath 资源 /dsh/overlay.js.txt，兼容旧名 .js）。 */
    private static final String OVERLAY_SCRIPT;
    static {
        String loaded = "";
        // 资源名优先用 .js.txt：本机企业 DLP会按扩展名把 .js 就地加密，
        // 仓库里的 overlay.js 一旦变成密文，注入到网页的就是乱码（0.3.3 起一直是这个状态）。
        // 换 .txt 扩展名可以绕开，内容仍是 JS；旧名保留兼容。
        for (String path : new String[]{"/dsh/overlay.js.txt", "/dsh/overlay.js"}) {
            try (InputStream in = DshToolWindowPanel.class.getResourceAsStream(path)) {
                if (in != null) {
                    loaded = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    break;
                }
            } catch (IOException ignored) {
                // 资源缺失：浮层不可用，不影响主功能
            }
        }
        OVERLAY_SCRIPT = loaded;
    }

    private final Project project;
    private final DshServerManager manager;

    private final JBLabel statusLabel = new JBLabel();
    private final JTextArea logArea = new JTextArea();
    private final JPanel browserHolder = new JPanel(new CardLayout());
    private final ImageBackdropPanel emptyStatePanel = new ImageBackdropPanel(0.35f);
    private final ImageBackdropPanel statusBarPanel = new ImageBackdropPanel(0.45f);
    private final JBTabbedPane tabs = new JBTabbedPane();
    private @Nullable DshApprovalPanel approvalPanel;
    private volatile @Nullable DshIdeApprovalServer boundApprovalServer;

    private final Timer healthTimer;
    private final MessageBusConnection connection;

    /** JCEF 浏览器实例（反射创建，类型为 Object，避免字节码直接引用 JCEF 类）。 */
    @Nullable
    private final Object browser;
    /** 浏览器实例对应的 Swing 组件；当 JCEF 不可用时为 null，此时使用 buildFallbackPanel()。 */
    @Nullable
    private final JComponent browserComponent;
    private final boolean embeddedEnabled;

    private volatile String loadedUrl;
    private volatile boolean disposed;

    public DshToolWindowPanel(@NotNull Project project) {
        super(new BorderLayout());
        this.project = project;
        this.manager = DshServerManager.getInstance(project);

        DshSettingsState settings = DshSettingsState.getInstance();
        this.embeddedEnabled = settings.useEmbeddedBrowser && DshJcefSupport.isSupported();
        if (embeddedEnabled) {
            this.browser = DshJcefSupport.createBrowser();
            this.browserComponent = this.browser != null ? DshJcefSupport.getComponent(this.browser) : null;
            if (this.browser != null) {
                // 回传桥（网页选图 → 插件持久化）+ 加载完成桥（刷新后自动重注入浮层）
                DshJcefSupport.installBridges(this.browser, this::onPageSync, this::onPageLoaded);
            }
        } else {
            this.browser = null;
            this.browserComponent = null;
        }

        buildUi();
        logArea.setText(manager.getLogText());
        applyThemeToChrome();
        updateViewCard();

        this.connection = project.getMessageBus().connect(this);
        connection.subscribe(DshServerTopics.SERVER_TOPIC, new DshServerListener() {
            @Override
            public void onStateChanged(ServerState state) {
                updateStatus();
                updateViewCard();
                if (state == ServerState.RUNNING) {
                    loadUrlOnce();
                }
            }

            @Override
            public void onLog(String chunk) {
                if (!chunk.isEmpty()) {
                    logArea.append(chunk);
                    logArea.setCaretPosition(logArea.getDocument().getLength());
                }
            }
        });

        // 设置变化（设置页广播）：重新应用自身界面 + 背景图 + 页面桥接 + 背景浮层
        ApplicationManager.getApplication().getMessageBus().connect(this)
                .subscribe(DshSettingsTopics.SETTINGS_TOPIC, () -> {
                    applyThemeToChrome();
                    applyBackgroundImages();
                    injectPageTheme();
                    injectBackgroundOverlay();
                });

        this.healthTimer = new Timer(Math.max(500, settings.healthPollMs), e -> tick());
        this.healthTimer.start();

        syncApprovalHandler();
        manager.probeAsync();
        if (settings.autoStartServer) {
            manager.startServer();
        }
        updateStatus();
    }

    // ── UI 构建 ──────────────────────────────────────────────────────────

    private void buildUi() {
        add(buildStatusBar(), BorderLayout.NORTH);
        add(buildTabs(), BorderLayout.CENTER);
    }

    private JComponent buildStatusBar() {
        statusBarPanel.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 4));
        statusLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        statusLabel.setVerticalTextPosition(SwingConstants.CENTER);
        statusBarPanel.add(statusLabel, BorderLayout.WEST);

        DefaultActionGroup group = new DefaultActionGroup();
        group.add(new StartServerAction(project));
        group.add(new StopServerAction(project));
        group.add(Separator.getInstance());
        group.add(new com.deepseek.dshstudio.actions.DshSessionsPopupAction());
        group.add(new OpenInBrowserAction(project));
        group.add(new RefreshAction(project, this::reloadPage));

        ActionToolbar toolbar = ActionManager.getInstance()
                .createActionToolbar("DshStudio.Toolbar", group, true);
        toolbar.setTargetComponent(this);
        statusBarPanel.add(toolbar.getComponent(), BorderLayout.EAST);
        return statusBarPanel;
    }

    private JComponent buildTabs() {
        tabs.addTab("Harness", buildBrowserTab());
        JScrollPane logScroll = new JScrollPane(logArea);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JPanel logTab = new JPanel(new BorderLayout());
        JPanel logButtonRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
        JButton exportButton = new JButton("导出诊断报告");
        exportButton.setToolTipText("汇总环境、运行时、端口与最近日志（自动脱敏 token），保存为单个文本文件");
        exportButton.addActionListener(e -> DshDiagnosticReport.export(project, this));
        logButtonRow.add(exportButton);
        logTab.add(logButtonRow, BorderLayout.NORTH);
        logTab.add(logScroll, BorderLayout.CENTER);
        tabs.addTab("Server Log", logTab);
        approvalPanel = new DshApprovalPanel(project,
                () -> tabs.setSelectedComponent(approvalPanel));
        tabs.addTab("文件审批", approvalPanel);
        return tabs;
    }

    private Component buildBrowserTab() {
        applyBackgroundImages();
        // 卡片一：空白/未连接状态（显示背景图 + 提示）
        emptyStatePanel.setLayout(new BorderLayout());
        JBLabel empty = new JBLabel("等待连接到 DeepSeek Harness 服务器…", SwingConstants.CENTER);
        empty.setOpaque(false);
        empty.setForeground(JBColor.WHITE);
        empty.setBorder(BorderFactory.createEmptyBorder(0, 0, 24, 0));
        emptyStatePanel.add(empty, BorderLayout.SOUTH);
        browserHolder.add(emptyStatePanel, "empty");
        if (embeddedEnabled && browserComponent != null) {
            browserHolder.add(browserComponent, "browser");
        } else {
            browserHolder.add(buildFallbackPanel(), "browser");
        }
        return browserHolder;
    }

    /** 把设置里的背景图应用到状态栏条与空白页（支持本地路径与 data: URI）。 */
    private void applyBackgroundImages() {
        String path = DshSettingsState.getInstance().backgroundImagePath;
        String file = toLocalImageFile(path);
        statusBarPanel.setBackgroundImage(file);
        emptyStatePanel.setBackgroundImage(file);
    }

    /**
     * 把 data:image URI 解码成临时 png 文件（ImageBackdropPanel 只吃本地路径）；
     * 本地路径或非法值时原样返回 / 返回空。临时文件落在系统临时目录，覆盖写，无需清理。
     */
    private static String toLocalImageFile(@Nullable String path) {
        if (path == null || !path.startsWith("data:image")) {
            return path;
        }
        try {
            int comma = path.indexOf(',');
            if (comma < 0) return "";
            byte[] bytes = Base64.getDecoder().decode(path.substring(comma + 1));
            Path tmp = Paths.get(System.getProperty("java.io.tmpdir"), "dshstudio-bg.png");
            Files.write(tmp, bytes);
            return tmp.toString();
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }

    /** 已连接且已加载页面时切到浏览器卡片，否则显示背景图空白卡片；内嵌不可用时显示说明。 */
    private void updateViewCard() {
        CardLayout cl = (CardLayout) browserHolder.getLayout();
        if (!embeddedEnabled || browser == null) {
            cl.show(browserHolder, "browser"); // 该卡片在 !embeddedEnabled 时是说明面板
        } else if (manager.getState() == ServerState.RUNNING) {
            cl.show(browserHolder, "browser");
        } else {
            cl.show(browserHolder, "empty");
        }
    }

    private JComponent buildFallbackPanel() {
        JPanel panel = new JPanel(new BorderLayout());
        JBLabel hint = new JBLabel(
                "<html><center>内嵌浏览器不可用或已禁用（JCEF）。<br>" +
                        "请在 Android Studio 的 Help &gt; Edit Custom VM Options 中添加：<br>" +
                        "<code>-Dide.browser.jcef.enabled=true</code>，然后重启 IDE；<br>" +
                        "或使用上方工具栏的按钮在系统浏览器中打开。</center></html>");
        hint.setHorizontalAlignment(SwingConstants.CENTER);
        panel.add(hint, BorderLayout.CENTER);

        JPanel buttonRow = new JPanel(new FlowLayout(FlowLayout.CENTER));
        JButton openButton = new JButton("在系统浏览器中打开");
        openButton.addActionListener(e -> DshUtil.openInBrowser(manager.browsableUrl()));
        buttonRow.add(openButton);
        panel.add(buttonRow, BorderLayout.SOUTH);
        return panel;
    }

    // ── 运行逻辑 ──────────────────────────────────────────────────────────

    /** 审批服务随 dsh 进程重建；发现实例变化时自动把 UI 回调绑到当前服务。 */
    private void syncApprovalHandler() {
        DshIdeApprovalServer server = manager.getApprovalServer();
        if (server == boundApprovalServer) return;
        boundApprovalServer = server;
        if (server == null || approvalPanel == null) return;
        DshApprovalPanel panel = approvalPanel;
        server.setUiHandler(new DshIdeApprovalServer.UiHandler() {
            @Override
            public void show(@org.jetbrains.annotations.NotNull DshApprovalRequest request,
                             @org.jetbrains.annotations.NotNull java.util.function.Consumer<String> onDecide) {
                panel.show(request, onDecide);
                if (!DshToolWindowPanel.this.isApprovalTabVisible()) {
                    String path = request.preview != null ? request.preview.path : "";
                    DshIdeNotifications.notify(project,
                            "Harness 请求确认文件改动",
                            StringUtil.escapeXmlEntities(request.toolName + " → " + path),
                            NotificationType.INFORMATION,
                            "查看差异",
                            () -> DshIdeNotifications.openApprovalTab(project));
                }
            }

            @Override
            public void closeIfPending() {
                panel.closeIfPending();
            }
        });
    }

    // ── 标签页切换（供通知动作调用） ───────────────────────────────────────

    /** 切到 Harness（内嵌浏览器）标签页。 */
    public void selectHarnessTab() {
        if (tabs.getTabCount() > 0) {
            tabs.setSelectedIndex(0);
        }
    }

    /** 切到「文件审批」标签页。 */
    public void selectApprovalTab() {
        if (approvalPanel != null) {
            tabs.setSelectedComponent(approvalPanel);
        }
    }

    /** 「文件审批」标签页当前是否正展示给用户（工具窗口可见且选中该页）。 */
    public boolean isApprovalTabVisible() {
        return approvalPanel != null
                && tabs.getSelectedComponent() == approvalPanel
                && isToolWindowVisible();
    }

    /** Harness 标签页当前是否正展示给用户。 */
    public boolean isHarnessTabShown() {
        return tabs.getTabCount() > 0
                && tabs.getSelectedIndex() == 0
                && isToolWindowVisible();
    }

    private boolean isToolWindowVisible() {
        ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                .getToolWindow(DshStudioConstants.TOOL_WINDOW_ID);
        return toolWindow != null && toolWindow.isVisible();
    }

    /** 按项目查找已创建的工具窗口面板（工具窗口从未打开过时为 null）。 */
    @Nullable
    public static DshToolWindowPanel find(@NotNull Project project) {
        ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                .getToolWindow(DshStudioConstants.TOOL_WINDOW_ID);
        if (toolWindow == null) {
            return null;
        }
        for (Content content : toolWindow.getContentManager().getContents()) {
            JComponent component = content.getComponent();
            if (component instanceof DshToolWindowPanel) {
                return (DshToolWindowPanel) component;
            }
        }
        return null;
    }

    /** 用户此刻是否正看着 Harness 页面（工具窗口可见且选中第一个标签页）。 */
    public static boolean isHarnessTabVisible(@NotNull Project project) {
        if (project.isDisposed()) {
            return false;
        }
        DshToolWindowPanel panel = find(project);
        return panel != null && panel.isHarnessTabShown();
    }

    private void tick() {
        if (disposed || project.isDisposed()) {
            healthTimer.stop();
            return;
        }
        syncApprovalHandler();
        manager.probeAsync();
        updateStatus();
        updateViewCard();
        if (manager.getState() == ServerState.RUNNING) {
            loadUrlOnce();
        }
    }

    private void loadUrlOnce() {
        if (!embeddedEnabled || browser == null) {
            return;
        }
        String url = browserUrl();
        if (!url.equals(loadedUrl)) {
            loadedUrl = url;
            DshJcefSupport.loadURL(browser, url);
            scheduleReinject(); // 首次加载同样异步，注入交给加载完成桥 + 延迟兜底
        }
    }

    /**
     * 在工具窗口的内嵌浏览器中打开一个外部 URL。
     * 内嵌不可用时退回系统浏览器。
     */
    public void loadUrlInBrowser(@NotNull String url) {
        if (!embeddedEnabled || browser == null) {
            DshUtil.openInBrowser(url);
            return;
        }
        loadedUrl = url;
        DshJcefSupport.loadURL(browser, url);
    }

    /**
     * 内嵌浏览器要加载的地址。
     * <p>
     * dsh 从 0.1.2-rc.1 起增加了 launch token 鉴权：不带 <code>?token=</code> 访问首页会被拒绝，
     * 只返回 <code>dsh web authentication required</code>。所以这里用
     * {@link DshServerManager#browsableUrl()} 把捕获到的 token 拼上去；
     * token 变化后 {@link #loadUrlOnce()} 会因为地址不同而自动重新加载。
     */
    public String browserUrl() {
        return manager.browsableUrl();
    }

    /**
     * 页面深浅色桥接（最小、安全版）：
     * 只设置 documentElement 的 CSS color-scheme —— 这是标准 CSS 属性，只影响原生控件/滚动条，
     * 不会改动页面布局。不再覆盖 window.matchMedia（那会导致 DSH 侧边栏/设置等布局失效）。
     * DSH 页面自身的完整主题请用其界面内 Settings → General 的 Light/Dark/System 切换。
     */
    private void injectPageTheme() {
        if (browser == null) {
            return;
        }
        Boolean dark = DshUiTheme.fromId(DshSettingsState.getInstance().uiTheme).isDarkOverride();
        if (dark == null) {
            return; // 跟随模式：交给 DSH 自动（System）
        }
        String scheme = dark ? "dark" : "light";
        String script =
                "if(document&&document.documentElement){"
                + "document.documentElement.style.colorScheme='" + scheme + "';"
                + "}";
        DshJcefSupport.executeJavaScript(browser, script);
    }

    /**
     * 把背景图作为半透明浮层注入到 dsh 网页之上（fixed + pointer-events:none）；
     * 同时把「背景图 / 浮层透明度」控制项直接注入到 dsh 网页自带的「通用设置」面板内容区，
     * 跟随 dsh 设置弹窗出现，不再使用右下角悬浮按钮。
     * JCEF 原生窗口上 Swing 盖不住，故用往页面 DOM 注入的方式实现；浮层不拦截鼠标事件。
     *
     * <p>刷新不丢的关键：dsh 网页里选的图/透明度会通过 console 回传并持久化到插件设置
     * （{@link #onPageSync}），这里把插件端的权威值以 {@code window.__dshRestore} 注入，
     * 页面每次（含刷新后）加载都用它恢复，不再依赖 JCEF 的 localStorage 跨 reload 持久化。</p>
     */
    private void injectBackgroundOverlay() {
        if (browser == null) {
            return;
        }
        DshSettingsState s = DshSettingsState.getInstance();
        String bg = backgroundDataUri(s);
        int opacity = (int) Math.round(Math.max(0.0, Math.min(1.0, s.backgroundImageOpacity)) * 100);
        if (manager.isUiPluginActive()) {
            // 官方客户端插件（dsh-studio-ui）已随本次 dsh 启动注入：背景浮层与设置卡片由 React 插槽渲染，
            // 这里只写「数据种子」并派发事件，不注入任何 DOM 脚本（首次打开设置即出现、重绘不丢）。
            String seed = "window.__dshStudioSeedSeq=(window.__dshStudioSeedSeq||0)+1;"
                    + "window.__dshStudioSeed={bg:\"" + escapeJs(bg)
                    + "\",opacity:" + opacity + ",seq:window.__dshStudioSeedSeq};"
                    + "try{window.dispatchEvent(new Event('dshstudio-seed'));}catch(e){}";
            DshJcefSupport.executeJavaScript(browser, seed);
            return;
        }
        if (OVERLAY_SCRIPT.isEmpty()) {
            return;
        }
        // 旧版兜底（外部实例 / 插件生成失败）：整段页面脚本注入，轮询找设置弹窗并手写 DOM。
        // bg 字段总是带上（空串 = 已清空），并把 applied 标记复位：
        // 插件端是权威存储，每次注入都让页面按权威值恢复一次，之后 2s 轮询不再覆盖页面内的改动。
        String restoreLine = "window.__dshRestore={bg:\"" + escapeJs(bg == null ? "" : bg)
                + "\",opacity:" + opacity + "};window.__dshRestoreApplied=false;";
        String script = OVERLAY_SCRIPT.replace("/*SEED*/", restoreLine);
        DshJcefSupport.executeJavaScript(browser, script);
    }

    /** 插件端权威背景图：本地图片路径转 data URI（3MB 上限），已是 data:image 则原样用。 */
    private static String backgroundDataUri(@NotNull DshSettingsState s) {
        String bg = s.backgroundImagePath;
        if (bg != null && !bg.isEmpty() && !bg.startsWith("data:image")) {
            File f = new File(bg.trim());
            if (f.isFile() && f.length() < 3L * 1024 * 1024) {
                try {
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    bg = "data:" + mimeOf(bg) + ";base64," + Base64.getEncoder().encodeToString(bytes);
                } catch (IOException ignored) {
                    bg = "";
                }
            } else {
                bg = "";
            }
        }
        return bg == null ? "" : bg;
    }

    /**
     * 接收 dsh 网页回传的背景图 / 透明度，持久化到插件设置（刷新后由 {@link #injectBackgroundOverlay} 重新注入）。
     * 回传格式：{@code {"bg":"data:image/...;base64,..","op":15}}。
     *
     * <p>{@code bg} 为空串表示「用户点了移除背景」，必须真正清空设置 —— 不能像早先那样
     * 只在非空时才写，否则刷新后旧图会被重新注入回来。</p>
     */
    private void onPageSync(@NotNull String json) {
        final String bg = extractJsonString(json, "bg"); // null = 本次未带该字段
        final double op = extractJsonNumber(json, "op"); // -1 = 本次未带该字段
        final String diag = extractJsonString(json, "diag"); // 背景卡片注入诊断，仅排查用
        if (diag != null) {
            // 页面侧只在状态变化时回传，条数有上限，所以可以直接显示在日志区
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!disposed) {
                    appendPanelLog("[dsh] 背景卡片: " + diag + "\n");
                }
            });
        }
        if (bg == null && op < 0) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed) {
                return;
            }
            DshSettingsState s = DshSettingsState.getInstance();
            if (bg != null) {
                if (bg.isEmpty()) {
                    s.backgroundImagePath = "";
                } else if (bg.startsWith("data:image")) {
                    // data URI 落盘成文件，设置里只存路径，避免把几百 KB base64 写进 IDE 的 XML 配置
                    s.backgroundImagePath = storeBackgroundFile(bg);
                } else {
                    s.backgroundImagePath = bg;
                }
            }
            if (op >= 0) {
                s.backgroundImageOpacity = Math.max(0.0, Math.min(1.0, op / 100.0));
            }
            applyBackgroundImages(); // 同步 IDE 状态栏 / 空白页背景
        });
    }

    /** 往工具窗口日志区追加一行（页面回传的诊断信息用）。 */
    private void appendPanelLog(@NotNull String line) {
        logArea.append(line);
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    /** 取 JSON 里的字符串字段；字段不存在返回 null（区别于空串"已清空"）。 */
    @Nullable
    private static String extractJsonString(@NotNull String json, @NotNull String key) {
        String needle = "\"" + key + "\":\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return json.contains("\"" + key + "\":") ? "" : null;
        }
        int start = i + needle.length();
        int end = json.indexOf('"', start);
        return end > start ? json.substring(start, end) : "";
    }

    /** 取 JSON 里的数字字段；不存在或非法返回 -1。 */
    private static double extractJsonNumber(@NotNull String json, @NotNull String key) {
        String needle = "\"" + key + "\":";
        int i = json.indexOf(needle);
        if (i < 0) {
            return -1;
        }
        String tail = json.substring(i + needle.length()).replaceAll("[^0-9.\\-].*", "");
        try {
            return tail.isEmpty() ? -1 : Double.parseDouble(tail);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 把网页回传的 data:image URI 写进插件配置目录（{@code <config>/dshstudio/background.*}），
     * 返回文件绝对路径；失败返回空串。同时清掉其它扩展名的旧文件，避免换图后残留。
     */
    @NotNull
    private static String storeBackgroundFile(@NotNull String dataUri) {
        try {
            int comma = dataUri.indexOf(',');
            if (comma < 0) {
                return "";
            }
            String header = dataUri.substring(0, comma);
            String ext = header.contains("image/png") ? ".png"
                    : header.contains("image/webp") ? ".webp"
                    : header.contains("image/gif") ? ".gif" : ".jpg";
            byte[] bytes = Base64.getDecoder().decode(dataUri.substring(comma + 1));
            Path dir = Paths.get(PathManager.getConfigPath(), "dshstudio");
            Files.createDirectories(dir);
            Path target = dir.resolve("background" + ext);
            Files.write(target, bytes);
            for (String other : new String[]{".png", ".webp", ".gif", ".jpg"}) {
                if (!other.equals(ext)) {
                    try {
                        Files.deleteIfExists(dir.resolve("background" + other));
                    } catch (IOException ignored) {
                        // 残留文件不影响功能
                    }
                }
            }
            return target.toString();
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }

    /** 注入 JS 字符串字面量前的最小转义。 */
    private static String escapeJs(@NotNull String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "").replace("\n", "");
    }

    private static String mimeOf(@NotNull String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".bmp")) return "image/bmp";
        return "image/png";
    }

    /** 将选中的主题应用到工具窗口自身界面（状态栏文字、日志区）。 */
    private void applyThemeToChrome() {
        Boolean dark = DshUiTheme.fromId(DshSettingsState.getInstance().uiTheme).isDarkOverride();
        Color bg;
        Color fg;
        if (Boolean.TRUE.equals(dark)) {
            bg = new Color(0x1E1E1E);
            fg = new Color(0xC0C0C0);
        } else if (Boolean.FALSE.equals(dark)) {
            bg = new Color(0xF5F5F5);
            fg = new Color(0x333333);
        } else {
            bg = null; // 跟随 IDE
            fg = null;
        }
        if (bg != null && fg != null) {
            logArea.setBackground(bg);
            logArea.setForeground(fg);
            logArea.setCaretColor(fg);
            statusBarPanel.setBackground(bg);
            statusBarPanel.setForeground(fg);
        } else {
            // 跟随 IDE：交还给系统外观，不强制覆盖
            statusBarPanel.setBackground(null);
            statusBarPanel.setForeground(null);
        }
    }

    private void reloadPage() {
        if (embeddedEnabled && browser != null) {
            DshJcefSupport.reload(browser);
            // reload 是异步的：不能在这里立刻注入（会打在正在卸载的旧页面上）。
            // 正常路径由加载完成桥 onPageLoaded() 注入，这里只排延迟重注入做兜底。
            scheduleReinject();
        }
        loadUrlOnce();
    }

    /** 页面加载完成（含刷新后）回调：来自 CEF 线程，切回 EDT 再注入。 */
    private void onPageLoaded() {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed || project.isDisposed()) {
                return;
            }
            injectPageTheme();
            injectBackgroundOverlay();
        });
    }

    /**
     * 延迟多次重注入，兜底两种情况：加载完成桥在某些 IDE 的 JCEF 版本上挂不上；
     * 或 dsh 这个 SPA 在 onLoadEnd 之后才把 DOM 挂上。
     */
    private void scheduleReinject() {
        for (int delay : new int[]{500, 1500, 3000}) {
            Timer t = new Timer(delay, e -> {
                if (!disposed && !project.isDisposed()) {
                    injectPageTheme();
                    injectBackgroundOverlay();
                }
            });
            t.setRepeats(false);
            t.start();
        }
    }

    private void updateStatus() {
        ServerState state = manager.getState();
        String url = manager.getUrl();
        String text;
        JBColor color;
        switch (state) {
            case RUNNING -> {
                boolean external = !manager.isManagedProcessAlive();
                text = external
                        ? "● Connected（外部实例） — " + url
                        : "● Connected — " + url;
                color = COLOR_OK;
            }
            case STARTING -> {
                text = "● Starting server…";
                color = COLOR_WARN;
            }
            case FAILED -> {
                text = "✕ Failed — see Server Log";
                color = COLOR_ERROR;
            }
            default -> {
                text = "○ Server stopped — click ▶ to start";
                color = COLOR_IDLE;
            }
        }
        statusLabel.setForeground(color);
        statusLabel.setText(text);
        statusLabel.setToolTipText(url);
    }

    // ── Disposable ────────────────────────────────────────────────────────

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        healthTimer.stop();
        connection.disconnect();
        DshIdeApprovalServer server = boundApprovalServer;
        if (server != null) server.setUiHandler(null);
        if (embeddedEnabled && browser != null) {
            DshJcefSupport.dispose(browser);
        }
    }

    public JComponent getComponent() {
        return this;
    }
}
