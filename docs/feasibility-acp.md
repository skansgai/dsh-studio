# 可行性验证：dsh-acp（ACP v1 stdio）接入 JetBrains AI Assistant

日期：2026-12-30 ｜ 任务：#12 ｜ 结论：**协议层可行，IDE 侧未验证；不建议做进主链路，可作为可选实验特性**

## 1. 结论摘要

- dsh 0.2.2-rc.5 自带 `dsh-acp-app` / `dsh-acp`，`dsh --profile acp` 可用，走标准 ACP v1 JSON-RPC stdio（换行分隔 JSON）。
- 实测通过：`initialize` / `authenticate` / `session/new` / `session/list` / `session/resume` / `session/close` / `session/set_config_option` / `session/prompt` / `session/cancel`（通知）与 `session/request_permission` 通道。
- **最大坑**：`acp` profile 默认路由 `deepseek-official`（要 `DEEPSEEK_API_KEY`），而本插件用户是 DeepSeek 账号登录（`deepseek-account`）→ 直接跑 prompt 报 `no API key for provider route "deepseek-official"`。必须由我们生成 `--patch` 覆盖 `acp` 配置项为 `deepseek-account` 路由，prompt 才通。
- **体验残缺**：`dsh-acp` 是「仅自动化」服务器，实测更新只有 `agent_message_chunk` / `agent_thought_chunk` / `tool_call` / `tool_call_update` / `usage_update`；**没有 diff 内容、没有 plan/todo、标题、斜杠命令、模式、终端、客户端文件系统、`session/load`**。工具调用 `kind` 恒为 `other`，`title` 只是工具名（`read` / `write`），IDE 拿不到原生变更审阅。
- JetBrains 侧文档确认：AI Assistant 支持 `~/.jetbrains/acp.json` 自定义 ACP 代理（2025.3 起，Beta；无需 JetBrains AI 订阅）。但**本机 Android Studio 2025.3.4 未安装 AI Assistant 插件**（`plugins/` 下无相关目录，`~/.jetbrains/acp.json` 不存在），因此 IDE 内真实渲染/交互未实测。
- 建议：不替换现有 webview 主链路。若要做，定位为「设置页里一个可选的『在 AI Chat 中使用』开关」，由插件写 `acp.json` 条目 + 生成 acp 路由 patch + 稳定启动器，估算 **3–5 人日 + IDE 实测风险**（详见 §6）。

## 2. 验证环境与方法

- 被测 dsh：`0.2.2-rc.5`（npx 缓存 `@deepseek-ai/dsh/lib/bin.js`；插件运行时 `%TEMP%/dshstudio-runtime/0.2.2-rc.5` 同样含 `dsh-acp` / `dsh-acp-app`）。
- 探针：手写 Node ACP 客户端（stdio 子进程，逐帧解析 JSON-RPC），DSH_HOME 指向 `%TEMP%` 隔离目录；凭据取自插件运行时 `.dsh/.credentials.yaml` 的副本，测后已删除。
- 源码依据：`@deepseek-ai/dsh-acp/{README.zh.md,src/index.ts,src/updates.ts}`、`@deepseek-ai/dsh-acp-app/{README.zh.md,cordis.patch.yml}`。
- JetBrains 侧依据：官方帮助文档 《Agent Client Protocol（ACP）》2026.3 版（最后修改 2026-11-24）及 2025.3 版页面。

## 3. 协议层实测记录

### 3.1 `initialize` 返回（干净、未认证 DSH_HOME）

```json
{"protocolVersion":1,"agentInfo":{"name":"deepseek-harness-acp","version":"0.0.1"},
 "agentCapabilities":{"mcpCapabilities":{"http":true},
  "promptCapabilities":{"image":false,"audio":false,"embeddedContext":false},
  "sessionCapabilities":{"close":{},"list":{},"resume":{}}},"authMethods":[]}
```

- 换 `deepseek-account` 路由后 `promptCapabilities.image` 变为 `true`（说明能力是路由相关的）。
- `authenticate` 返回 `{}`（无需认证）；`authMethods` 为空。

### 3.2 方法与结果

| 场景 | 结果 |
| --- | --- |
| 全新 DSH_HOME：`session/new` + `session/list` + `session/close` | 通过；自动创建 `profiles/acp/{cordis.patch.yml,cordis.yml,package.json,pnpm-workspace.yaml}`，无登录也能建会话 |
| `session/prompt`（无凭据，默认路由） | `{"code":-32603,"message":"Internal error: turn failed: llm-deepseek: no API key for provider route \"deepseek-official\"..."}`，0 条更新 |
| `--patch` 覆盖 `acp` 为 `deepseek-account` / `deepseek-flash` 后 `session/new` | `configOptions` 出现 `model`（`["deepseek-account","deepseek-flash"]` 与 `deepseek-v4-pro` 两档）与 `reasoning_effort`（off/low/high/max，默认 high） |
| `session/prompt`（带账号凭据，改写 `hello.txt`） | `stopReason:"end_turn"`，9 条更新：`usage_update`×3、`tool_call`×2、`tool_call_update`×2、`agent_thought_chunk`×1、`agent_message_chunk`×1 |
| `session/set_config_option`（model→`deepseek-v4-pro`，reasoning_effort→`low`） | 通过，返回完整 `configOptions` |
| `session/close` → `session/resume` | 通过，恢复出 `model=["deepseek-account","deepseek-v4-pro"]`、`effort=low` |
| `session/list`（同进程/跨进程） | 列出已关闭的持久会话（新→旧），同 `cwd` 过滤有效；活动会话不列出 |
| stdout 纯净性 | 所有探测轮次 `NON_JSON_STDOUT=[]`；日志（如 `model listing ... loaded 2 model(s)`）走 stderr |
| 进程生命周期 | `stdin.end()` 后 2 秒内自行退出，exit code 0 |

### 3.3 一次真实 prompt 的更新序列（摘要）

```text
usage_update used=6620
tool_call       title=read  kind=other rawInput={file_path:"hello.txt"}
tool_call_update status=completed content=[{type:"content",content:{type:"text",text:"<path>...hello.txt</path>..."}}]
agent_thought_chunk "hello.txt contained ... Change to ..."
tool_call       title=write kind=other rawInput={file_path:"hello.txt",content:"hello acp ok\n"}
tool_call_update status=completed content=[{...,"text":"<path>...hello.txt</path>\n<type>file</type>\nUpdated file"}]
agent_message_chunk "我读取了 hello.txt 的内容，把它改成了 hello acp ok..."
PROMPT_RESULT {"stopReason":"end_turn"}
```

要点：**工具结果只是文本；没有 `diff` 类型内容、没有 `locations`、没有 plan/title/usage 之外的呈现**。同目录读写未触发 `session/request_permission`（`permissions:0`）——即 IDE 侧看不到「改前审阅」。

### 3.4 与 webview（`--profile web`）并存

- **同一 DSH_HOME 下可同时跑**：web（`--profile web --host ... --port 35386`）运行中再执行完整 ACP 流程（new/set_config/close/resume/list）全部通过，web 进程仍正常应答（HTTP 存活）。
- **持久化落点**：ACP 会话写 `DSH_HOME/sessions/<cwd 编码>/<sessionId>/session.v4.jsonl.zstd` 与 `storages/session_projcache/sessions/<id>.json`；**不写 `storages/workspace.json`** → 不会出现在 Web 的工作区会话列表里（两边会话清单互不可见，web 侧是否另有全局列举未验证）。
- 两个 profile 的 `cordis.patch.yml` 各自独立（`profiles/web` vs `profiles/acp`）；ACP 不会加载 web 的界面插件/审批桥 patch，权限走 ACP 自己的 `session/request_permission`（选项仅 `allow-once` / `reject-once`）。

## 4. 接入方式（JetBrains 侧契约，来自官方文档）

`~/.jetbrains/acp.json`（全局，所有 JetBrains IDE/项目共用）：

```json
{
  "default_mcp_settings": { "use_custom_mcp": false, "use_idea_mcp": false },
  "agent_servers": {
    "DeepSeek Harness (DSH Studio)": {
      "command": "<node.exe 绝对路径>",
      "args": [
        "<runtime>/node_modules/@deepseek-ai/dsh/lib/bin.js",
        "--profile", "acp",
        "--patch", "<生成的 acp 路由 patch.yml>"
      ],
      "env": { "DSH_HOME": "<resolveDshHome 结果>" }
    }
  }
}
```

- 必须用完整路径；`stdout` 只能走协议，不能再套会打印 stdout 的包装脚本。
- `default_mcp_settings` 建议两个都 `false`：避免 JetBrains 把本地 MCP / IDEA 自带 MCP 传进 `session/new`（dsh-acp 只支持 stdio 与 Streamable HTTP，不支持 SSE/ACP 传输 MCP；配置不合会回滚会话并报错）。
- 官方说明：ACP 代理无需 JetBrains AI 订阅；但需要 IDE 已安装 AI Assistant 插件（2025.3+，自定义代理标注 Beta）。国内 2026-07-13 起 JetBrains AI 服务停止提供，但官方称 ACP 代理仍可用（本机无法验证登录/面板是否完全免登录可用）。

## 5. 边界与风险

1. **IDE 侧未实测**：本机 AS 2025.3.4 无 AI Assistant 插件。以下都只能等装了插件后才能确认：AI Chat 对 `tool_call`/`agent_thought_chunk`/`usage_update` 的渲染、`configOptions` 是否出模型选择器、`session/resume` 是否被用、权限对话框样式、是否传 `additionalDirectories`。
2. **`additionalDirectories` 被拒**：dsh-acp 对非空 `additionalDirectories` 直接 `invalidParams`（多模块/多根项目的 IDE 可能带这个字段 → `session/new` 失败风险）。
3. **`session/load` 不支持**：若 JetBrains 依赖 `session/load` 恢复历史聊天（而非 `session/resume`），历史会话在 IDE 里打不开（只能 resume 后不回放旧更新）。
4. **无 diff / 无审阅**：In-workspace 写改由 dsh 自己落盘直接生效，IDE 不获得 diff，插件 #9 的原生 diff 审查在 ACP 路径完全不存在。
5. **默认路由不匹配**：不生成 patch 就必然失败（账号用户 `no API key`）；patch 里模型名/可用档位要跟随账号可用模型，且 `acp` profile 禁用 HMR——改模型只能重启进程或靠 `set_config_option`。
6. **路径易变**：`acp.json` 里是绝对路径 + `%TEMP%` 下运行时目录；运行时升级/清理后条目失效 → 需要稳定启动器（如固定路径的 `.cmd`/launcher `.mjs` 读取当前版本目录）并在升级时重写条目。
7. **Windows 上 `command` 用 `node.exe` 而非 `dsh.cmd`**（我们直接指向 bin.js，绕开 npm shim 解析问题）。
8. **进程模型**：IDE 每次会话拉起一个 stdio 进程，冷启动数秒；ACP profile 不支持 HMR；多窗口并发共用 DSH_HOME 未压测（实测单 web + 单 ACP 并发无异常）。

## 6. 工作量估算（若决定做，不改现有主链路）

| 项 | 内容 | 估算 |
| --- | --- | --- |
| A | 生成/维护 `acp` 路由 patch（按当前登录方式选 `deepseek-account` 或 API Key 路由 + 模型） | 1 人日 |
| B | 读写 `~/.jetbrains/acp.json`（合并、备份、幂等、路径转义/正斜杠、探测 AI Assistant 是否安装） | 0.5–1 人日 |
| C | 稳定启动器（固定路径 launcher，屏蔽运行时版本目录变化；`DSH_HOME` 注入；`stdout` 纯净性校验） | 0.5 人日 |
| D | 插件设置页开关 + 状态展示（未装 AI Assistant 时禁用并说明；可一键移除条目） | 0.5 人日 |
| E | 单测（patch/JSON 合并/路径/幂等；不依赖真 IDE） | 0.5 人日 |
| F | 装 AI Assistant 插件的真机验证（渲染、权限、无 diff 的 UX 取舍、多根项目、`session/load`、并发） | 1–2 人日（环境前置：有可用 AI Assistant 插件） |
| 合计 | | **4–5.5 人日**，其中 F 有环境不确定性 |

## 7. 建议

- **主链路保持 webview**：现有界面卡片、原生 diff、审批、通知都建立在自研桥上，能力远高于 dsh-acp 的标准自动化界面。
- 若用户确实想在 JetBrains AI Chat 里用，可做**可选开关**（上表 A–E，约 3 人日；先按「无 diff、无计划」口径告知用户），并在 F 通过前不默认开启。
- 不走第三方 `@dsh-enhanced/acp` / `@dsh-ray/acp`：非官方闭包、版本绑定紧（要求旧 dsh 基线），且同样没有 IDE 原生 diff。
