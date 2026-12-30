# IDE 原生 Diff 与审批通道调研（dsh 0.2.x）

> 结论先行：**没有面向 `dsh web` 的官方 IDE diff/审批桥接**；但 0.2.1-rc.5 / 0.2.2-rc.5 提供了稳定的进程内拦截 seam `tools/pre-execute` 与官方 `--patch` 本地插件加载机制。
> 推荐方案：**插件启动 `dsh web` 时附加 `--patch <本地 cordis.yml>`，注入一个用 `node` 写出的 `.mjs` Cordis 插件，在最外层 `tools/pre-execute` 拦截 `write`/`edit`/`apply_patch`，通过 loopback HTTP 请 IDE 弹出原生 diff 并等待 allow/deny**。
> 旧的 `PreToolUse` / `hooks.json` 外部进程钩子路线已废弃（0.2.1 起相关包不再随发行版提供）。

## 1. 证据来源

本机 npx 缓存（`python` 读明文）：
- `0.2.1-rc.5`：`%LOCALAPPDATA%/npm-cache/_npx/b5e10b118beccd0f/node_modules/@deepseek-ai/`（306 个包）
- `0.2.2-rc.5`：`%LOCALAPPDATA%/npm-cache/_npx/63d4cff42d507497/node_modules/@deepseek-ai/`（339 个包，内置 `dsh/docs/` 中文文档）
- `0.1.2-rc.1` 对照：`%LOCALAPPDATA%/npm-cache/_npx/2f3a729d991ac520/node_modules/@deepseek-ai/`（223 个包）

## 2. 官方通道盘点

| 通道 | 版本 | 形态 | 能做 IDE diff 审批吗 | 结论 |
|---|---|---|---|---|
| `tools/pre-execute` + `--patch` 本地插件 | 0.2.1+ | 进程内 Cordis 插件，官方扩展点 | **能**（阻塞调用、返回 `allow`/`deny`/`ask`） | **推荐** |
| SDK `approvalRequests` | 0.2.2+ | stdio JSON-RPC 2.0，`server→client approval/request` | 能，但要求切换到 `sdk` profile（无 Web UI） | 备选，属 #12 |
| ACP `session/request_permission` | 0.2.1+ | stdio ACP v1，标准权限提示 | 能，但要求切换到 `acp` profile，且「刻意只提供标准 ACP v1 界面」，无 DSH 卡片 | 备选，属 #12 |
| `dsh-experimental-auto-review` | 0.2.1+ | LLM 风险自审（low 放行 / medium 需授权 / high 拒绝） | 不是 IDE diff；且为实验包、额外一次 LLM 调用 | 不单独采用 |
| `hooks.json` / `PreToolUse` 外部进程钩子 | ≤0.1.2 | `dsh-hook-protocol` + `dsh-hooks-claude-code`/`-codex` | 已不可行 | **排除** |

排除依据：0.2.1 相对 0.1.2 消失的 14 个包中包含 `dsh-hook-protocol`、`dsh-hooks-claude-code`、`dsh-hooks-codex`、`dsh-webhook`、`dsh-webhook-github`；0.2.2 产物中 `hooks-claude-code`/`hooks-codex` 仅在文档目录与 `dsh-session-format-v3-to-v4` 兼容字符串里出现，运行时无实现。`dsh/docs/cookbook/extension-cookbook.zh.md:15` 明确：「『原生钩子』是在拦截点上运行的普通 Cordis 插件，不需要外部协议」。

其它相关 seam 的边界：
- `fs/write-intent` / `fs/edit-intent` / `fs/delete-intent`（`dsh/docs/subsystems/filesystem.zh.md:291`）：单槽版本守卫 waterfall，决策值是 `FsWriteIntent`（`createIfAbsent` / `replaceIfVersion`），**不是用户确认**，不能用来弹出审批。
- `dsh-api-workspace-files` 的变更流（`README.zh.md:66,98`）：基于 `ctx.fs` 的**事后观察**，用于预览/刷新，不是事前门禁。
- `FileDiff`（`dsh-tool-fs`、`dsh-workspace-changes`、`dsh-client-ui-deliverables`）：工具执行**之后**从 hunk 回填结果卡片，result-time 而非事前。

## 3. 推荐方案的协议契约（已逐项核实）

### 3.1 插件注入
官方 `dsh/docs/user/develop/basic/index.zh.md:46-64`：

```yaml
# <abs>/jetbrains-approval.cordis.yml
- insert:
    - id: jetbrains-approval
      name: '<绝对路径>/jetbrains-approval.mjs'
```

启动命令追加：`--patch <abs>/jetbrains-approval.cordis.yml`。
- `name` **必须是绝对路径**；`--patch` 层在 profile 与 home patch 之后应用（`publish.zh.md:120-128`）。
- 插件文件用 `.mjs`（或 `.cjs`）由 `node.exe` 直接写出到 `%TEMP%`，绕开本机 DLP 对 Java/IDE 写出的 `.js` 透明加密。
- 插件内 `export const name = '...'` + `export function apply(ctx)`；`ctx` 注册的资源随 fiber 卸载自动清理（`index.zh.md:66-68`）。

### 3.2 拦截点
`dsh/docs/subsystems/tools.zh.md:326,436,553,829`、`dsh-tools/lib/pipeline.js`：

```js
export function apply(ctx) {
  ctx.on('tools/pre-execute', async (exec, next) => {
    // exec: { callId, rootCallId, name, arguments, agent?, signal, token, ... }
    // 只拦文件修改工具；其它调用直接 next()
    if (!WRITE_TOOLS.has(exec.name)) return next()
    const decision = await askIde(exec)   // loopback HTTP
    return decision ? { kind: 'deny', reason: '...' } : next()
  }, true)   // prepend=true → unshift 到最外层
}
```

- `PreToolDecision = {kind:'allow'} | {kind:'deny', reason, info?} | {kind:'cancel'} | {kind:'ask', reason?, displayReason?}`。
- `ctx.on(name, listener, true)` 等价 `prepend`（`@deepseek-ai/cordis/lib/index.js:920,951-958`）；cordis `waterfall` 按注册顺序从 outermost 先执行，`next()` 交棒，**不调用 `next()` 即短路**（`index.js:893-918`）。因此 `prepend: true` 才能在默认 permission/sandbox/auto-review 之前拦截。
- 参数已冻结且不可改写（`tools.zh.md:456,572`）；`exec.arguments` 可读，足以构造 IDE 侧的 before/after diff 预览（`write` 的 `path/content`，`edit`/`apply_patch` 的补丁文本）。
- 若改走 `approval/request` seam：`dsh-tools/lib/pipeline.js:618-655` 会在 `ask` 决策时调用 `ctx.approval.request({agent, toolName, callId, reason, displayReason, signal})`，`dsh-base` 已挂 `approval`（`ask` 策略），`dsh-web-app` 已挂 `ui-approval`。但 `approval/request` 也是 waterfall 且 ui-approval 先注册，要抢占同样必须 `prepend: true`，并且要求 `exec.agent` 存在、会话有 open turn；`never` 策略会绕过所有 answerer（`subsystems/approval.zh.md:33`）。

### 3.3 插件 ↔ IDE loopback HTTP（建议）
- 地址：`http://127.0.0.1:<每项目独占端口>/dsh/approval`，仅插件拉起的 dsh 注入启动一次性 `DSH_IDE_APPROVAL_URL` 与 `DSH_IDE_APPROVAL_TOKEN`，随进程环境变量传递，不写入文件、不进日志。
- 请求（dsh → IDE）：`{callId, toolName, arguments, cwd, createdAt}`；IDE 侧用 `DiffManager` / 原生 diff 展示，用户在工具窗口点击「允许一次 / 拒绝」。
- 响应（IDE → dsh）：`{decision: 'allow' | 'deny', reason?}`；HTTP 超时或连接失败一律 **fail-closed（deny）**。
- dsh 侧用 `exec.signal` 监听取消；`ctx.effect()` 清理定时器/HRR 资源。

## 4. 阻塞式影响与范围限制

- **阻塞范围**：`await` 只挂起该工具调用的 pipeline（不阻塞 Node 事件循环与 dsh Web 服务）；对应 agent 的当前 turn 等待审批结果，模型不会继续下一步。用户长时间不响应需设超时（建议 120s，超时按 deny 处理）并在 IDE 侧可主动拒绝。
- **只对插件拉起的实例生效**：需要 `--patch` 与 loopback 环境变量；用户在终端手工执行 `dsh web`、Desktop 版 dsh、或切换到其它运行时目录的进程均不受影响。多项目各自 dsh 进程需按项目注入（插件已保证每项目独立进程与端口）。
- **与 Web UI 的关系**：采用 `tools/pre-execute` 直接返回 allow/deny 时，不产生 `approval/asked`/`approval/decided` 审计事件，dsh 网页侧不会出现审批卡片；若希望保留审计与网页可见性，改走 3.2 末尾的 `approval/request` answerer 路径。
- **PTC 边界**：PTC `run_code` 内部直接 Node 效果不经过 `tools/pre-execute`（`dsh-experimental-auto-review/README.zh.md:56`），需另行评估。

## 5. 后续任务衔接

- #9（IDE 原生 Diff 审查）：按 3.1–3.3 落地 `.mjs` 桥接插件 + IDE 端 loopback 服务与原生 diff 展示。
- #10（IDE 通知与审批呈现）：在 3.3 的 allow/deny 基础上接 IDE 通知，并决定审计走 `tools/pre-execute` 还是 `approval/request`。
- #11（背景图注入迁移）：核对官方插件/UI 贡献机制（`cookbook/adding-a-settings-card.zh.md`、`subsystems/client-modules.zh.md`），减少 overlay 注入依赖。
- #12（ACP 接入）：若后续改用 SDK/ACP profile，则无需本文的 loopback 桥接，直接用官方 `approval/request` / `session/request_permission`。
