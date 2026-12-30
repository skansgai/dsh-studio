# 可行性评估：IDE 上下文持续同步 / 项目级 profile 隔离

日期：2026-12-30 ｜ 任务：#13 ｜ 结论：**上下文同步可立项（V1 约 2–3 人日）；profile 隔离不立项，只做项目级 `dshHome` 覆盖**

## 1. 结论摘要

### A. IDE 上下文持续同步（活动编辑器 / 打开标签 → dsh）

- **可行，且不动 dsh 核心**。dsh 0.2.2-rc.5 已有官方扩展点 `ctx.systemPrompt.context({ name, order, required, interpolate, text })`：每个模型步骤组装提示词时按上下文求值，渲染为**带来源的 user 角色快照**（与 working-directory / sandbox policy 等同一机制），文本函数可读任意外部状态。
- 已做**真机原型验证**（0.2.2-rc.5，`--profile acp` + `--patch` 插入第三方 cordis 插件）：插件注册 `dshstudio:ide-context`（order 130），从 `%TEMP%` 状态文件同步读取内容；一次 prompt 的 `system-prompt/assemble` 实测 contexts 列表：
  - `working-directory:current`、`sandbox:policy`、`approval:policy`、`subagent:identity`、`tool:subagent:depth`、**`dshstudio:ide-context`（text = `[IDE context] activeFile=src/Main.kt line=12 selection="val x = 1"`）**；prompt 正常 `stopReason:"end_turn"`。
- **数据通路**：IDE 插件监听编辑器状态 → 防抖写 `%TEMP%/dshstudio-runtime/ide-context/<projectHash>.json`（原子写）→ 我们在 `DshServerManager` 追加的第三个 `--patch`（新 `DshUiContextBridge` 生成 `.mjs` 插件）在 `systemPrompt.context` 里按会话 `cwd` 匹配项目后读文件渲染。无需端口/握手/轮询。
- **@ 引用**：dsh 的 `@file` mention 只是**路径文本**，模型用 `read` 工具读盘；补全候选来自 `dsh-file-reference-local`（整个工作区，最多 50000 条，排除 `.git`/`node_modules` 等）。打开标签页绝大多数就是工作区文件 → 现有 `@` 已能命中；**把「打开的标签（含工作区外/未保存）」塞进 @ 下拉列表**需要替换 `ctx.fileReferences` 服务（停用 bundle 行 + 自研 provider 继承 `LocalFileReferenceService`，`./search` 子路径已导出）——可行但中等成本、依赖内部类，**建议暂缓**。
- **未保存缓冲**：dsh 读的是磁盘，未保存内容模型看不到。V1 在上下文里标记 `unsaved:true` 并内联摘要（选区/小文件 ≤8KB）；完整未保存缓冲可放快照文件（V2，+0.5–1 人日）。

### B. 项目级 profile 隔离（每个项目独立 DSH_HOME）

- 现状实测：一个共享 `%TEMP%/dshstudio-runtime/.dsh` 里同时装着多个项目的数据——`sessions/` 下有 `--D--Develop-KMPAlbum--`、`--D--Develop-XRZInk_2026100801-XRZInk--`、`--C-Users-YangSongSong-Documents-deepseek-harness-default-workspace--` 三个项目目录；`storages/workspace.json` 注册了 3 个 workspace；`profiles/web/cordis.patch.yml` 是全局唯一的用户 patch（实测含 `agent-default-model`（provider `opencode-go` / `deepseek-v4.1-flash`）、`ui-theme dark`、`locale zh` 等，所有项目共用）。
- 锁机制实测（源码）：`withFileLock` 创建 `<file>.lock`（`wx`），默认等待 **2 秒**、指数退避；`.credentials.yaml` 写入用 **30 秒** 等待。使用锁的文件全在 DSH_HOME：
  - `.credentials.yaml`（凭据刷新，30s）
  - 凭据/profile `package.json`、`cordis.patch.yml`（config-editor / plugin-manager，2s）
  - `compatibility.json`（app-boot 插件版本豁免，2s）
  - `llm-deepseek` 的索引文件（2s）
- 之前踩到的 `atomic-write: timed out waiting for the writer lock` 根因是 **DSH_HOME 在项目/DLP 目录**（慢文件操作撑爆 2 秒预算），迁移到 `%TEMP%` 后已消除。`%TEMP%` 下只有「两个项目进程在同一毫秒级窗口写同一文档」才会竞争，实测门槛低。
- **全量隔离的硬伤是凭据无法共享**：`writeFileAtomic` 走「同目录临时文件 + rename 替换目标」，官方明确「rename 替换的是目标位置的符号链接本身，绝不写穿」→ **符号链接被写坏**；硬链接也会因 rename 换 inode 而失联。只能每个项目复制 `.credentials.yaml` 或各自重新登录：复制会带来 token 刷新分叉风险（设备 token 是否可多副本轮换未验证），重新登录则不可接受。
- 次要代价：每个项目首次启动要重建 `profiles/web`（实测运行时 home 下该目录 491 项/29 目录；首次引导有额外启动时间）、全局设置/patch 漂移、旧数据迁移/分裂、每个 profile 的插件安装互不共享。
- **结论**：不立项全量隔离。只提供轻量手段——把 `dshHome` 从应用级设置改为**项目级可覆盖**（`DshProjectSettings`，可选，0.5–1 人日；UI 标注「独立数据目录需自行登录/配置」），加锁超时日志提示；如需项目级模型/插件差异，用已有的 `--patch` 参数按项目追加生成 patch。

## 2. 详细证据

### 2.1 `systemPrompt.context` 契约定点（源码核对）

- `@deepseek-ai/dsh-system-prompt/src/index.ts`：
  - `CONTEXT_ORDERS = { WORKING_DIRECTORY: 100, SANDBOX_POLICY: 110, APPROVAL_POLICY: 115, SUBAGENT_DELEGATION: 120, HARNESS_SOURCE: 200, WEB_SURFACE: 210 }`；外部插件可用任意有限 order（建议 **130**，紧跟代理身份类上下文）。
  - `ctx.systemPrompt.context({ name, order, required?, interpolate?, text: (context) => string })`；`context.agent` 可取当前 agent/session（working-directory 即如此用）。
  - 动态上下文是**可选运行时事实**：`required:false` 会被 `suppressRuntimeContext()` 移除；进入模型历史是「带来源的 user 角色快照」，不替换稳定 system 前缀 → 变化只影响尾部 KV 复用；每步 `refreshContext` 在准入前重新求值。
- 原型插件（实测，仅验证，未落库）：
  ```js
  export const name = 'dshstudio-ide-context-proto'
  export const inject = ['systemPrompt']
  export function apply(ctx) {
    ctx.systemPrompt.context({
      name: 'dshstudio:ide-context', order: 130, required: false, interpolate: false,
      text: () => { try { const s = JSON.parse(readFileSync(stateFile, 'utf8'))
        return '[IDE context] activeFile=' + s.activeFile + ' line=' + s.line + ' selection=' + JSON.stringify(s.selection)
      } catch { return '' } },
    })
  }
  ```
- 实测输出（`system-prompt/assemble` 中 contexts 顺序与文本）：
  ```text
  working-directory:current → Current working directory: "C:\\...\\Temp/dsh-ctx-proto-ws".
  sandbox:policy / approval:policy / subagent:identity / tool:subagent*:depth (空) ...
  dshstudio:ide-context → [IDE context] activeFile=src/Main.kt line=12 selection="val x = 1"
  PROMPT_RESULT {"stopReason":"end_turn"}
  ```

### 2.2 `@file` 引用机制（源码核对）

- `dsh-file-reference`：`activeAtToken` / `formatFileMention` 只做语法；`ctx.fileReferences.list(agent, query, signal)` 返回 `FileReferenceCandidate[]`（路径+类型，**不带内容**）；官方明确「选中候选绝不读取或附带文件内容，模型必须调用文件系统工具」。
- `dsh-file-reference-local`：按 Session 当前 cwd 建索引（`maxResults 20`、`maxEntries 50000`、默认排除目录含 `.git`/`node_modules`/`build`/`target` 等）；`tool/result` 后标脏并在后台重建；`read` 可用时安装 `FILE_REFERENCE_PROMPT` 系统段。
- UI 消费链路：浏览器 → Session Controller `fileReferences/list` Remote → 当前 provider。替换 provider 需承受 bundle 行变更 + 内部类继承，升级 dsh 可能破。

### 2.3 共享 DSH_HOME 的现状数据（插件运行时 `%TEMP%/dshstudio-runtime/.dsh`）

| 路径 | 内容 | 说明 |
| --- | --- | --- |
| `sessions/` | 3 个项目目录（KMPAlbum / XRZInk / default-workspace），4 个会话文件 | 所有项目会话混在一个 home |
| `storages/workspace.json` | 3 个 workspace，`defaultWorkspaceId` 等 | Web 工作区列表跨项目共享 |
| `storages/session_projcache` | 5 个文件 | 会话投影缓存 |
| `profiles/web/` | `cordis.patch.yml`（全局用户 patch）、`cordis.yml`、`package.json`、`pnpm-workspace.yaml`、`node_modules`（共 491 项/29 目录） | 主题/语言/默认模型/插件配置全项目共用 |
| `attachments/` | 1 文件 | 附件 |
| `.credentials.yaml` | 账号设备 token 等 | 登录态唯一来源 |
| `profiles/acp/`（ACP 测试时生成） | 4 个文件 | ACP profile 独立但同一 home |

### 2.4 锁与原子写（源码核对）

- `dsh-atomic-write`：`writeFileAtomic`（`wx` 临时兄弟文件 + rename，Windows 瞬态 `EACCES/EBUSY/EPERM` 有界重试）；`withFileLock`（`<file>.lock`，记录 `<pid>\n`，`finally` 删除；PID 已退出允许 takeover；**空/残缺记录或 PID 被复用则无法自动接管，需人工删锁**；默认 `waitMs=2000`）。
- `dsh-credentials-local`：`DOCUMENT_LOCK_WAIT_MS = 30000`。
- 其他写点：`dsh-config-editor`（profile `package.json` 持锁）、`dsh-app-boot`（`compatibility.json` 持锁）、`dsh-fs-local` 与 `dsh-llm-deepseek`（纯 `writeFileAtomic` 大多不持锁，`dsh-llm-deepseek` 索引部分持锁）、`dsh-plugin-manager`（安装/卸载持锁）。`dsh-fs-local` 改工作区文件走 `writeFileAtomic` 无跨进程锁（同一文件的并发编辑由上层串行）。

## 3. 方案取舍

### 3.1 上下文同步

| 方案 | 做法 | 优点 | 代价/风险 | 估时 |
| --- | --- | --- | --- | --- |
| **S1 状态文件 + `systemPrompt.context`（推荐）** | IDE 写 `%TEMP%/.../ide-context/<projectHash>.json`；dsh 侧 patch 插件每次组装时读 | 无端口/无轮询/无协议；自动每步刷新；按 cwd 过滤；已验证 | 动态文本变化影响尾部 KV；需处理多窗口状态文件隔离（按 projectHash）；未保存内容需快照 | V1 2–3 人日；V2 +0.5–1 |
| S2 loopback HTTP 推送 | IDE 推给 dsh 内插件本地端口（类似审批桥） | 实时、可做复杂交互 | 需插件起端口+鉴权+生命周期；多实例端口协调；不比 S1 多收益 | 3–4 人日 |
| S3 MCP 工具按需查询 | IDE 暴露 MCP 工具（活动文件/打开文件），模型主动调用 | 无上下文污染 | 非持续同步、模型要多一轮工具调用；本机 IDE 侧 MCP 未验证 | 2–3 人日（不含 IDE MCP 风险） |
| S4 注入网页输入框 | 通过 JCEF executeJavaScript 往输入框塞 `@path` | 复用前端 | 依赖 SPA 内部 DOM/状态、脆弱；只解决 @ 不建议 | 1–2 人日且不稳 |

### 3.2 @ 候选增强

| 方案 | 说明 | 取舍 |
| --- | --- | --- |
| 不做（推荐 V1） | 工作区文件已被本地索引覆盖；未保存内容由上下文快照承担 | 0 成本；工作区外/被排除目录的打开标签只能手动绝对路径 @ |
| 替换 `fileReferences` provider | 停用 `file-reference-local` bundle 行，插入自研 provider（继承 `LocalFileReferenceService`，合并 IDE 打开标签作为高优候选） | 约 1.5–2 人日；依赖 dsh 内部类与导出，升级维护有风险 |

### 3.3 项目级 profile 隔离

| 方案 | 说明 | 估时 | 风险 |
| --- | --- | --- | --- |
| O0 维持共享 DSH_HOME（现状，推荐） | 继续共享登录/设置；锁风险已被 `%TEMP%` 消除大部分；配合日志提示 | 0 | 多项目同时改设置/装插件时偶发 2s 锁超时 |
| **O1 项目级 `dshHome` 可覆盖（建议做）** | `DshProjectSettings` 加可选 `dshHome`；应用级设置为默认；UI 说明代价 | 0.5–1 人日 | 用户自选独立 home 时需自行登录；不与全局共享数据 |
| O2 全量项目级 DSH_HOME（不立项） | 自动每项目一个 home + 凭据同步/seed | 4–6 人日（凭据同步再 +1–2） | 凭据无法安全共享（symlink 被 rename 替换、硬链接失联）；刷新分叉风险；profile 引导成本；设置漂移；旧数据迁移 |
| O3 项目级 patch 层（已有机制） | 按项目生成额外 `--patch` 覆盖模型/插件配置，不改 home | 0.5 人日 | 只改模型/配置，不解决存储混放 |

## 4. 上下文同步 V1 建议设计（若立项）

**IDE 侧（新增 `DshIdeContextTracker`）**
- 监听（项目级）：`FileEditorManagerListener{selectionChanged, fileOpened, fileClosed}`、`EditorFactory` 的 caret/selection 事件、`FileDocumentManagerListener`（dirty/保存）、`VirtualFileManager.VFS_CHANGES` 可选；全部合并到 300–500ms 防抖，只在内容变化时写盘。
- 状态 JSON（`%TEMP%/dshstudio-runtime/ide-context/<sha1(canonicalProjectPath)[:16]>.json`，先写 `.tmp` 再 rename）：
  ```json
  { "schema": 1, "projectRoot": "D:/Develop/KMPAlbum", "activeFile": "src/Main.kt",
    "caret": { "line": 12, "col": 5 },
    "selection": { "startLine": 10, "endLine": 14, "text": "…（≤4KB，截断标记）" },
    "dirty": true, "unsavedPreview": "…（≤8KB 或省略）",
    "openTabs": [{ "path": "src/Main.kt", "dirty": true }, { "path": "README.md", "dirty": false }],
    "updatedAt": 1798612345678 }
  ```
- 路径优先相对项目根；越出项目根写绝对路径并标注。隐私：设置页开关（默认开仅路径/选区；全量 tab/未保存内容二级开关）；不写日志；`updatedAt` 过期（如 >5 分钟无活动）可不注入。
- 多窗口：每个 IDE 项目独立文件（hash 不同），互不覆盖；同一项目多窗口取最近 `updatedAt`。

**dsh 侧（新 `DshUiContextBridge`，生成 `dsh-studio-ide-context.mjs` + yml，`DshServerManager` 追加第 3 个 `--patch`，仅 web 命令）**
- `inject=['systemPrompt']`；注册 `ctx.systemPrompt.context({ name:'dshstudio:ide-context', order:130, required:false, interpolate:false, text:(c)=>render(c.agent) })`。
- `render(agent)`：按 `agent.session.header.cwd`（或 workingDirectory 当前值）定位 projectHash 文件；不匹配返回 `''`；内容模板固定英文短句且限长（建议总预算 ≤ 1.5K tokens）：
  `IDE context (JetBrains): active file "src/Main.kt" (unsaved); caret line 12; selection lines 10-14: "..."; open files: src/Main.kt (unsaved), README.md.`
- 失败静默（读不到/JSON 坏返回 `''`），不打断提示词组装；插件内 try/catch。
- 单测：hash/路径/读取退化/渲染转义/大小截断/过期判断；沿用 node 写 `.mjs` 的方式（.mjs 不受 DLP 影响）。

**验收指标**
- 打开 A 文件、切到 B 文件、选中一段、改未保存 → 在 dsh 下一轮回复里模型能说出当前文件/选区/未保存状态；
- 两个 IDE 项目同时开 → 各自会话只看到自己的活动文件；
- 其他实例（外部 dsh、未开 IDE）→ 上下文为空、行为不变；
- 提示词日志中 `dshstudio:ide-context` 不出现重复/失控增长；KV 前缀稳定性抽查。

## 5. 工作量估算汇总

| 项 | 内容 | 估时 |
| --- | --- | --- |
| V1 | IDE 监听器 + 状态 JSON + dsh 插件 + 第 3 patch 接线 + 单测 | 2–3 人日 |
| V2 | 未保存缓冲快照（内联上限 + 快照文件） | +0.5–1 人日 |
| V3 | @ 候选合并（替换 fileReferences provider） | +1.5–2 人日（有升级维护风险） |
| O1 | 项目级 `dshHome` 覆盖 + UI 说明 + 迁移兼容 | 0.5–1 人日 |
| O2 | 全量项目级 home（**不建议**） | 4–6 人日 + 凭据同步 1–2 人日 |
| 说明 | 以上均不改变现有 webview / 原生 diff / 审批主链路，只新增第 3 个 `--patch` 与 IDE 侧监听器 | — |

## 6. 风险与未验证项

1. **KV 缓存与上下文膨胀**：动态上下文每次请求进入 user 快照；若文本随光标高频变化，每步可能重算尾部 token。建议仅当「用户发消息时」的值稳定、设置字符上限；实测 token 影响需立项后压测。
2. **未保存缓冲**：读盘与内存不一致是固有陷阱；V1 用 `unsaved` 标记 + 摘要缓解，V2 才做完整快照。
3. **@ 候选替换风险**：`LocalFileReferenceService` 属 dsh 内部实现（虽有 `./search` 导出），dsh 升级可能改签名；这是 V3 暂缓的主因。
4. **锁陈旧**：崩溃/强杀可能留下空/残缺 `.lock`（官方明示需人工删）；多项目并发写同一 profile 文档仍可能偶发 2s 超时 → 建议在日志提示里给出 `.lock` 路径与处理办法（O1/O3 不改这个现状；O2 能彻底消除但代价过大）。
5. **凭据同步（O2 专属）**：symlink/hardlink 与原子写不兼容已由源码确认；设备 token 多副本轮换行为未测试。
6. **IDE 版本差异**：`FileEditorManagerListener` / caret 事件在 2024.2 与 2025.3 均存在（插件已依赖的 API），但 IDE 内部文档监听细节需实现时验证；老 Android Studio 无 AI Assistant 不影响本方案（纯插件内监听）。
