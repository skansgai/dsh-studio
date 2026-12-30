# 更新日志 / Changelog

## 0.3.10（2026-12-30）

### 改进 / Improvements
- **背景图与设置卡片改由 dsh 官方插件机制渲染 / Background layer and settings card rendered by the official dsh plugin mechanism**：新增随 dsh 启动注入的客户端插件（`--patch`），通过官方插槽 `shell.overlay` 渲染背景浮层、`settings.general.item` 在通用设置页渲染「背景图 / 透明度」卡片；不再往页面注入 DOM 脚本、不再轮询与监听 DOM 变化找设置弹窗，首次打开设置即出现、刷新与界面重绘不丢。背景图仍由插件端持久化，页面只接收数据种子，用户改动仍通过原有回传通道保存。仅对插件拉起的 dsh 实例生效；外部实例或插件生成失败时自动回退到原有页面脚本方式。
  / A client plugin injected at dsh launch via `--patch` now renders the background layer through the official `shell.overlay` slot and the Background / Opacity card through `settings.general.item` in the General settings page. No DOM-script injection or polling for the settings dialog anymore, so the card shows on first open and survives re-renders and reloads. Persistence stays on the IDE side via the existing sync channel; applies only to dsh instances launched by the plugin, with automatic fallback to the legacy page script for external instances or failed generation.

## 0.3.9（2026-12-30）

### 新增功能 / New features
- **IDE 通知与直达入口 / IDE notifications with one-click jump**：审批请求到达时弹出 IDE 通知，点「查看差异」直达工具窗口「文件审批」标签页；长任务（运行超过 15 秒的会话）在后台完成时发送完成通知，正在查看 Harness 页面时不打扰，可在设置中关闭；启动失败通知新增「打开工具窗口」动作。
  / A native IDE notification appears when an approval request arrives, with "Show diff" jumping straight to the File Approval tab. Long-running sessions that finish in the background (running for more than 15 seconds) trigger a completion notification — suppressed while you are already viewing the Harness page and toggleable in Settings. Startup failure notifications gain an "Open tool window" action.

## 0.3.8（2026-12-30）

### 新增功能 / New features
- **IDE 原生 Diff 审查文件改动 / Native IDE Diff review for file changes**：agent 执行 write / edit / apply_patch / str_replace_editor 前，在工具窗口「文件审批」标签页用 IDE 原生 Diff 展示改动，支持「允许一次」「仅应用左侧」（逐处接受部分 hunk 后阻止 dsh 覆盖）与「拒绝」；120 秒超时、通道异常或无法预览时一律 fail-closed 拒绝。仅对插件启动的 dsh 实例生效，设置页可关闭，改动需重启服务器生效。
  / Show before/after changes in a native IDE Diff tab before dsh writes, with Allow once, Apply left only (accept individual hunks and prevent dsh overwrite), and Reject. Timeouts, channel errors, and unreadable previews fail closed. Applies only to dsh processes started by the plugin; toggleable in Settings with a server restart.

## 0.3.7（2026-12-30）

### 新增功能 / New features
- **一键导出诊断报告 / One-click diagnostic report export**：工具窗口「Server Log」标签页、设置页「关于」区块与 Tools 菜单均可导出单个 UTF-8 文本文件，包含 IDE 与插件版本、Node 版本、运行时来源/生效版本/可读性自检、DSH_HOME、已下载版本、项目地址与端口占用 PID、实际启动命令及最近 Server Log；所有鉴权 token 自动脱敏，可直接发给维护者。
  / Export a single UTF-8 text report from the Server Log tab, the About section of Settings, or the Tools menu. It includes IDE/plugin/Node versions, runtime source and readability check, DSH_HOME, installed runtimes, effective URL and port owner PIDs, resolved command, and recent Server Log — with all auth tokens redacted.

### 修复 / Fixes
- **运行时解包改由 node.exe 自行完成 / Runtime extraction performed by node.exe**：企业安全软件（DLP）按进程透明加密，导致 IDE/Java 解包出的 `.js`/`.json` 被 node 读成密文、报 `ERR_INVALID_PACKAGE_CONFIG`。现在解包交给 node.exe 并做可读性与关键文件完整性自检。
  / Enterprise DLP transparently encrypted `.js`/`.json` files written by the IDE process, so node could not read the extracted runtime. Extraction now runs inside node.exe, followed by a node-side readability check.
- **系统 dsh（npx）回退按本机 Node 选版 / Node-aware system dsh selection**：自动从 npm 元数据挑出兼容本机 Node 的预发布版；若启动非零退出，自动退回已验证的 `0.2.1-rc.5` 重试一次，避免上游依赖漂移导致插件树加载失败。
  / Select the highest Node-compatible prerelease from npm metadata; on non-zero startup exit, automatically retry once with the verified `0.2.1-rc.5`.
- **修复运行时 zip 裁剪误删代码目录 / Runtime zip pruning removed a code directory**：打包规则不再误删 `node_modules/yaml/dist/doc/`；已发布的旧运行时包仍缺该目录，解包自检会明确提示并回退系统 dsh。
  / The pruning rule no longer removes `node_modules/yaml/dist/doc/`. Previously published runtime zips still miss it; the extract check now reports this clearly and falls back to system dsh.
- **首次启动超时放宽**：系统 dsh 首次经 npx 冷下载 dsh 与依赖实测约 140 秒，原 90 秒看门狗会把仍在下载的进程误判为失败。启动就绪等待与「发送代码」等待统一放宽到 240 秒，超时时进程不会被结束，端口就绪后自动恢复连接。
  / The 90s startup watchdog wrongly failed while npx was still cold-downloading dsh (~140s measured). Startup and send-code readiness waits are now 240s; the process is never killed on timeout and the UI reconnects once the port is ready.
- **文档口径对齐**：README 与设置页统一为 Node.js 22.19.0+（较新 dsh 需 Node 24+）、真实运行时体积与多项目独立实例说明。
  / README and settings now consistently state Node.js 22.19.0+ (newer dsh needs Node 24+), actual runtime sizes, and per-project instance behavior.

## 0.3.6（2026-12-30）

### 修复 / Fixes
- **修复系统 dsh（npx）回退时报 ETARGET 无法启动 / Fix system dsh (npx) fallback ETARGET**：npm 上 `@deepseek-ai/dsh` 全部为预发布版本，裸包名会让 npx 请求 `@deepseek-ai/dsh@*` 并被 npm 拒绝（No matching version found），在「已下载运行时无法被 node 读取」回退系统 dsh 时必然失败。现在显式钉死兼容 Node 22 且依赖未漂移的 `0.2.1-rc.5`。
  / All published `@deepseek-ai/dsh` versions are prereleases, so an unpinned `npx @deepseek-ai/dsh` asks npm for `@deepseek-ai/dsh@*` and fails with `ETARGET`. The system fallback now pins `0.2.1-rc.5`, the newest rc that runs on Node 22 without broken transitive dependency drift.

## 0.3.5（2026-12-29）

### 修复 / Fixes
- **国内外下载通道与超时修复 / Download timeout and domestic mirror fallback**：运行时下载连接超时从 15 秒放宽到 45 秒；官方 GitHub Release 始终优先，仅当官方连接超时或不可达时才依次回退国内加速镜像（gh-proxy.com / cdn.gh-proxy.com / ghproxy.net），失败自动清理残片重试，国外网络体验不变。
  / Connect timeout raised from 15s to 45s. Official GitHub Releases are always tried first; domestic mirrors are used only as fallback when the official connection times out or is unreachable, so users outside China see no change.
- **按本机 Node 版本选择兼容的运行时 / Node-aware runtime selection**：新版 dsh 要求 Node 24+，现在自动跳过本机 Node 跑不了的运行时版本，避免「下载成功却启动失败」。
  / Newer dsh releases require Node 24+; the updater now skips runtimes incompatible with the local Node version instead of downloading a package that cannot start.
- **下载体积提示与实际一致**：进度提示不再写死「约 41MB」，改为直接显示当前版本的真实包体积（当前约 40~270 MB，随 dsh 版本变化）。
  / The download prompt no longer hardcodes "≈41 MB"; it now shows the actual package size of the selected runtime (about 40–270 MB depending on the dsh version).

本文件记录 DeepSeek Harness Studio 的版本变更。英文条目对应中文说明，保持双语一致。

## 0.3.4（2026-10-29）

### 修复 / Fixes
- **0.3.3 装上后「点 ▶ 毫无反应」/ "Clicking start does nothing" after installing 0.3.3**：项目级设置类 `DshProjectSettings` 把自己当作持久化 state 类型，却只有 `(Project)` 一个构造函数，没有无参构造。平台的 state 反序列化（`DefaultStateSerializer.deserializeState`，即 `ComponentStoreImpl` 加载 `workspace.xml` 时走的入口）会直接抛 `XmlSerializationException: Cannot deserialize class DshProjectSettings`，组件初始化失败 —— 点启动时第一步取项目设置就中断了，界面上表现为完全没反应。现已补上无参构造。
  / `DshProjectSettings` used itself as the persistent state type but only had a `(Project)` constructor. The platform's state deserializer (the exact entry point `ComponentStoreImpl` uses when loading `workspace.xml`) threw `XmlSerializationException: Cannot deserialize class DshProjectSettings`, so the component never initialized and the very first step of "start server" died silently. A no-arg constructor is now provided.
- **启动失败不再静默 / Startup failures are no longer silent**：`startServer()` 兜住所有未预期异常，写进 Server Log 并弹一次通知，不再是「点了没反应」。
  / `startServer()` now catches every unexpected throwable, writes it to the Server Log and shows one notification instead of failing silently.

## 0.3.3（2026-09-15）

### 新增功能 / New features
- **每个项目一个 dsh 实例 / One dsh instance per project**：把「服务器地址 / 期望端口 / 工作目录 / 鉴权 token」从全局设置下沉到**项目级**（存在项目自己的 workspace 里，不进版本库）。同一个 IDE 里同时打开 A、B 两个项目时，各自跑各自的 dsh 进程、各自监听各自的端口、各自以自己的项目根目录作为 workspace —— 配置互不覆盖，会话互不可见（dsh 的会话按 workspace 隔离）。
- **端口被占用时自动改用空闲端口**：启动前挑一个真正空闲的端口，顺序为「本项目上次分配到的端口 → 设置里的期望端口 → 系统分配的空闲端口」，并把结果写回项目设置，让地址在 IDE 重启后保持稳定。以前两个项目都用默认 3080，第二个要么启动失败，要么误连到第一个项目的服务器上。dsh 的 `webServer.listen` 失败会直接让初始化失败（不会自己换端口），所以这一步必须由插件做。
- **项目关闭自动结束 dsh 进程**：`DshServerManager` 实现 `Disposable`，项目关闭 / IDE 退出时结束本插件为该项目拉起的进程，避免留下孤儿进程继续占端口、继续写共享的 DSH_HOME。新增设置项「项目关闭后保留 dsh 服务器进程」（默认关闭）可按需保留。手动模式连的外部实例不归插件管，不会被误杀。
- 设置页改为**项目级**，并新增「本项目当前地址」实时预览：改地址 / 端口时立刻能看到实际会连的地址，端口被自动换掉时也会说明。
- 启动命令模板里的 `{host}` / `{port}` / `{workdir}` 现在取自**项目级**设置，所以 A、B 两个项目各自的启动命令会带上各自的端口与工作目录。

### 变更 / Changes
- 工作目录默认取**本项目**根目录（`project.basePath`），项目 B 是项目 A 的子目录时各自解析到各自的路径；手动修改只影响当前项目。
- 升级时自动把 0.3.2 及更早存在应用级的服务器配置（地址 / 端口 / 工作目录 / token）迁移到升级后第一个打开的项目，只迁移被用户改过的非默认值。
- 自动模式不再「复用端口上已有的服务」：多项目并行时那多半是另一个项目的 dsh，复用会让两个项目的会话串在一起。需要连已有实例时请在设置里填「服务器地址」（手动模式）。

### 兼容性 / Compatibility
- 其余设置（运行时来源 / 解包位置 / 启动命令模板 / DSH_HOME / 自动启动 / 内嵌浏览器 / 主题 / 背景图）仍是全局的，行为不变。

---

## 0.3.2（2026-09-15）

### 修复 / Fixes
- **背景图设置第一次打开就显示 / Background setting now shows on first open**：注入到 dsh 网页「通用设置」面板里的背景图卡片，此前靠「页面上同时出现『外观』和『语言』两行」来判断是否停在通用设置页。这两行由两个独立懒加载的客户端插件提供（dsh-client-ui-theme 提供「外观」、dsh-client-locale 提供「语言」），首次打开设置时它们还没注册，判定因此为假、卡片不注入 —— 切一次语言触发整页重渲染后才出现。现在改为判断设置导航里高亮的是不是「通用设置」（导航由设置外壳自己渲染，不依赖插件加载），并新增 MutationObserver，设置面板一渲染出来就注入卡片，不再等最多 2 秒一次的轮询。
- 功能行尚未加载时，卡片退到设置内容区末尾显示，而不是完全不出现；并避免 React 重绘后产生重复卡片。
- 设置弹窗识别改为「可见 + 带设置内容标记」，不再盲取页面上第一个 `role="dialog"`，避免被其它浮层 / 提示节点干扰。
- 卡片注入失败时会在工具窗口日志里给出原因（`no-settings-dialog` / `settings-page-mismatch` / `no-anchor` 等），便于反馈定位。

### 变更 / Changes
- **运行时改为首次启动下载（插件包回到轻量体积）**：不再把 dsh 运行时打进插件包，首次使用复用热更新链路——从本仓库 GitHub Release 拉取当前平台的运行时包（体积随 dsh 版本变化），sha256 校验通过后再原子解包安装并启动。插件包体积、分发与每次小版本发布的下载成本都不受影响；访问不了 GitHub Release 的环境可在 Release 页手动下载「全平台离线包」导入。
- **「运行时来源」去掉「仅内置运行时」选项**：保留「自动（优先已下载运行时，回退系统 dsh）」与「仅系统 dsh（npx）」。

### 新增功能 / New features
- **运行时热更新**：设置页可检查 dsh 新版本，发现后先问再下（只含本机平台，体积随 dsh 版本变化），sha256 校验通过后才原子安装，下次启动生效；安装中途断网或被打断不会留下半个版本目录。
- **Node.js 探测与引导**：启动前检测 Node.js，低于依赖包 engines 声明的最低版本时给出提示与安装指引（只提示、不拦截）。

### 说明 / Notes
- 0.4.x 系列为实验性版本，未上架 Marketplace；本次上架版本沿用 0.3.x 序列，编号为 0.3.2。

---

## 0.3.1（2026-09-10）

### 修复 / Fixes
- **适配 dsh 0.1.2-rc.1 的启动令牌鉴权**：新版 dsh 的首页必须带 `?token=` 才能打开，直接访问会被拒绝
  （401 `dsh web authentication required`）。插件现在会从自己拉起的 dsh 进程输出里自动捕获 token 并拼到访问地址上；
  若复用的是外部已在运行的实例（拿不到 token），会明确提示，并引导你从启动它的终端复制带 token 的地址
  填进「设置 → 服务器地址」。
- **市场/IDE 中插件图标不显示**：将 `pluginIcon.svg` 从 JAR 根目录移到规范的 `META-INF/` 位置，并改为 40×40、
  无渐变（纯色）的扁平写法，规避市场 SVG 清洗器对 `<defs>`/渐变与 `width/height=240` 的丢弃。
- **残留的旧 dsh 实例导致页面报错**：`npx --yes @deepseek-ai/dsh` 会静默升级，升级前启动的进程却仍在跑，
  它继续按旧结构产出 boot manifest、却从已升级的包里读新 bundle，页面报
  `client-modules: boot manifest batches must be an array`。现在启动若发现端口被非本插件的实例占用，
  会给出提示并提供「结束占用进程并重启」。

### 新增功能 / New features
- **设置页新增「关于」区块**：显示插件版本与 DeepSeek Harness (dsh) 的 npm 最新版本，并提供「检查更新」按钮，
  一键比对插件（JetBrains Marketplace）与 dsh（npm）是否有新版本并给出升级指引。
  （注：版本信息仅在 IDE 设置页 Settings → Tools → DeepSeek Harness 中提供。）

### 说明 / Notes
- 0.3.2 即本次发布版本（2026-09-15）；0.4.x 实验性版本未上架 Marketplace。

---

## 0.3.0（2026-08-31）

### 新增功能 / New features
- **背景图 + 透明度控制项注入进 dsh 网页「通用设置」面板**：在 dsh 网页「设置 → 通用设置」面板内自动插入
  「DeepSeek Harness Studio」卡片（背景图片选择 / 浮层透明度滑块，0–60% 默认 15%），不再是右下角悬浮齿轮按钮；
  背景以 `fixed` + `pointer-events:none` 的 CSS 半透明浮层叠在 dsh 界面之上（鼠标点击不受影响）。
- IntelliJ 设置页（Settings → Tools → DeepSeek Harness）不再包含背景图/透明度项，仅保留「通用设置 / 服务器 / 启动选项」分区与界面主题。

### 修复 / Fixes
- **刷新后背景图丢失**：根因为 `reload()` 异步而注入脚本同步打在了正在卸载的旧页面上；改为挂 `CefLoadHandler`
  在页面每次加载完成时自动重注入，并加 500/1500/3000ms 延迟兜底。背景图改由插件端持久化（落盘 `<config>/dshstudio/background.*`，
  设置只存路径），刷新或重启 IDE 后保留。
- **「移除背景」无效**：原逻辑忽略清空回传，刷新后旧图复活；改为区分「字段不存在」与「空串=清空」，空串真正清除。
- 图片经 `CefDisplayHandler` 回传桥（拦截 `DSHSTUDIO_SYNC:` 前缀的 console.log）回传插件并持久化；JCEF 不可用时静默降级。

### 内部实现 / Implementation
- 新增资源脚本 `src/main/resources/dsh/overlay.js`：注入「通用设置」浮层 + 背景浮层；`DshToolWindowPanel` 通过类加载器读取并执行。
- 新增 `DshSettingsTopics`（设置变化广播），替换原先的 `DshThemeTopics`。
- `DshSettingsState` 保留 `backgroundImagePath` / `backgroundImageOpacity` 作为首次种子（旧 IntelliJ 设置值可带过）。

### 说明 / Notes
- 相比 0.3.0 初版，本版移除了“驱动 dsh 自身主题”与“插件市场（Plugins 标签页）”两项，设置更简洁。
- dsh 网页上的浮层属于 CSS 注入，不影响 dsh 自身功能；SPA 内部整页跳转时浮层与面板会定时自动重新注入。

---

## 0.2.3（2026-08-30）

### 修复 / Fixes
- **修复 2023.1 的 IconManager 兼容性**：`IconManager.getIcon(String, ClassLoader)` 在
  IntelliJ IDEA 2023.1 (IU-231) 上不存在，导致 3 个 `Method not found` compatibility problems。
  改回 `IconManager.getIcon(String, Class<?>)`——该重载在 2023.1–2026.x 全版本存在；
  在新版平台上属于 deprecated API，仅为警告，不影响上架。
- 延续 0.2.2：JCEF 类访问全部通过 `DshJcefSupport` 反射完成，主插件字节码无
  `com.intellij.ui.jcef` 直接引用。

### 说明 / Notes
- 版本号升到 0.2.3 是因为 **0.2.2 已上传市场并被扫描出上述 Critical 问题**，
  Marketplace 拒绝重复上传相同版本号。

---

## 0.2.2（2026-08-30）

### 修复 / Fixes
- **修复 2023.1 市场的 Critical 兼容性**：把 `DshToolWindowPanel` 里对 `JBCefApp` / `JBCefBrowser`
  等 JCEF 类的**直接引用**全部抽到新类 `DshJcefSupport`，改为 `Class.forName(...)` + 反射调用。
  这样主插件 jar 内没有任何类的字节码包含 `com.intellij.ui.jcef` 引用，从而消除
  IntelliJ IDEA 2023.1.7 (IU-231.9423.9) 上因 optional 模块解析不到而产生的
  **3 个 compatibility problems**。
- 保留 optional 依赖 `<depends optional="true" config-file="dsh-jcef.xml">com.intellij.modules.jcef</depends>`：
  在 2026.x 平台该模块存在，JCEF 类可见；在 2023.1–2025.2 平台模块不存在，
  `DshJcefSupport.isSupported()` 通过反射判断后回退为说明面板。

### 说明 / Notes
- 版本号升到 0.2.2 是因为 **0.2.1 已上传市场并被扫描出 Critical 问题**，
  Marketplace 拒绝重复上传相同版本号。

---

## 0.2.1（2026-08-30）

兼容性修复版本，目标是让 JetBrains Marketplace 的自动验证全部通过。

### 修复 / Fixes
- **JCEF 依赖改为可选**：`<depends optional="true" config-file="dsh-jcef.xml">com.intellij.modules.jcef</depends>`。
  `com.intellij.modules.jcef` 这个模块只在 2026.x 平台存在，声明成强制依赖会让
  **2023.1–2025.2 全部报 `missing mandatory dependency` 而无法安装**。改为可选后：
  新平台正常加载 JCEF，旧平台跳过该依赖；不可用时工具窗口回退为说明面板。
- **消除 1 处 scheduled-for-removal API**：`settings` 里选背景图的 `FileTypeDescriptor`
  改为 `FileChooserDescriptorFactory.createSingleFileDescriptor().withFileFilter(Condition)`。
- **消除 3 处 deprecated API**：`StartServerAction` / `StopServerAction` / `OpenDshToolWindowAction`
  的 `IconManager.getIcon(String, Class)` 改为 `getIcon(String, ClassLoader)`。
- **消除 1 处配置缺陷**：可选依赖补 `config-file="dsh-jcef.xml"`（新增
  `src/main/resources/META-INF/dsh-jcef.xml`），否则市场扫描报
  `OptionalDependencyConfigFileNotSpecified`。

### 验证结果 / Verification
本地 pluginVerifier（IntelliJ IDEA 2026.2.1 / IU-262.9437.185）修复前报告：
`Compatible. 1 usage of scheduled for removal API and 3 usages of deprecated API. 1 plugin configuration defect`
—— 上述四类问题全部对应修复。

### 说明 / Notes
- 版本号升到 0.2.1 是因为 **JetBrains Marketplace 拒绝重复上传相同版本号**，
  0.2.0 已在审核队列中，只能以新版本号提交修复。

---

## 0.2.0（2026-08-30）

### 新增功能 / New features
- **发送代码到 Harness（Send Code to Harness）**：编辑器右键 `Send Code to Harness…`，把选中代码（或整个文件）连同可编辑指令发给 Harness 会话；服务器未运行会自动拉起，发送后自动打开工具窗口。
- **状态栏小部件（Status bar widget）**：窗口底部状态栏显示彩色 Harness 服务器状态（绿=已连接 / 橙=启动中 / 红=失败 / 灰=未启动），点击即打开工具窗口。
- **会话快速访问（Recent sessions）**：`Tools → DeepSeek Harness → Recent Harness Sessions…` 弹出搜索式会话列表，选中一项即复制 sessionId 并打开工具窗口。
- **Headless 任务（Headless task）**：`Tools → DeepSeek Harness → Run Headless Task…` 在 IDE 内直接运行一次性 `dsh --profile headless` 任务，输出进入 Server Log。

### 修复 / Fixes
- **JCEF 模块依赖缺失**：`plugin.xml` 补 `<depends>com.intellij.modules.jcef</depends>`，修复真实 IDE 中打开工具窗口时抛 `NoClassDefFoundError: com/intellij/ui/jcef/JBCefBrowser`。
- **发送代码“点了没反应”**：`DshServerManager` 启动看门狗改为定时 `probe()`，服务器就绪即置 `RUNNING`；`DshSendCodeAction` 异常捕获放宽到 `catch (Exception)` 并增加即时通知，消除静默失败。

### 构建变更 / Build changes
- 升级构建到 **IntelliJ Platform Gradle Plugin 2.18.1** + Gradle 9.7.1（原为 1.17.4 / 8.13）。
- 默认启动命令增加 `--no-open`，避免内嵌 JCEF 时又弹出系统浏览器。
- 兼容性 `since-build="231"` 不变，仍兼容 Android Studio 2023.1+ / IntelliJ IDEA 2023.1+。

### 已知限制 / Known limitations
- dsh Web 前端暂不支持会话深链，会话快速访问以“复制 ID + 打开工具窗口”方式跳转。
- 通过 API 创建的会话默认落在 dsh 的“未分组”（不绑定 workspace），功能不受影响。

---

## 0.1.x

早期版本提供：内嵌浏览器工具窗口（JCEF）、一键启停 `dsh web` 服务器、服务器状态自动检测、服务器日志面板、系统浏览器打开、基础配置项。详见 [README](README.zh.md)。
