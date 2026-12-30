# 兼容性验证矩阵（231.0+）

> CI：`.github/workflows/plugin-compatibility.yml`；构建脚本钩子：`build.gradle.kts` 的
> `pluginVerification` 块与 `dsh.verify.ides` / `dsh.ide.type` 属性。

## 1. 为什么分两层

插件声明的是 `<idea-version since-build="231"/>`（IntelliJ IDEA 2023.1 / Android Studio 2023.1 起，
不设上限），但 **Plugins Verifier CLI 自身最低只支持 build 233**（1.410 起；实测本机
Android Studio 2023.1 (AI-232) 无法作为验证目标，见 `build.gradle.kts` 原始注释）。
所以 231 / 232 没有 Verifier 可用的目标 IDE，兼容性拆成两层守：

| 层 | 手段 | 覆盖 | 能抓住什么 |
| --- | --- | --- | --- |
| **compile-floor（231 SDK 编译）** | `./gradlew compileJava -Pdsh.ide.type=<码> -Pdsh.ide.version=<版本>` | IC 2023.1.7（build 231）、Android Studio 2023.1.1.28（AI-231） | 主源码引用了晚于 231 才出现的 API → 直接编译失败（没有 `NoSuchMethodError` 到运行时才炸） |
| **plugin-verify（Plugin Verifier）** | `./gradlew buildPlugin verifyPlugin -Pdsh.verify.ides="<码>:<版本>"` | IC 233 / 242 / 253、AS 242 / 253（见下表） | 缺依赖、插件结构不合法、非动态插件、二进制不兼容的 API 用法 |

两层都跑在 `ubuntu-latest` 上，每个矩阵项一个独立 job（`fail-fast: false`，一项红不影响其它项照常出报告）。

## 2. 当前矩阵

### compile-floor

| label | 类型码 | 版本 | 说明 |
| --- | --- | --- | --- |
| IC 2023.1.7（build 231） | `IC` | `2023.1.7` | 声明的 since-build 下限（IDEA 侧） |
| Android Studio 2023.1.1.28（AI-231） | `AI` | `2023.1.1.28` | Android Studio 侧真实下限（Hedgehog 最终补丁版） |

### plugin-verify

| id | 类型码:版本 | 说明 |
| --- | --- | --- |
| `ic-233` | `IC:2023.3.8` | Verifier 可验的最老构建，紧贴 231 下限 |
| `ic-242` | `IC:2024.2.6` | 2024.2 分支最新补丁（用户真机区间常驻版本） |
| `ic-253` | `IC:2025.3.6.4` | 2025.3 分支最新补丁 |
| `as-242` | `AI:2024.2.1.12` | Android Studio 2024.2.1 分支最终稳定版（Ladybug） |
| `as-253` | `AI:2025.3.4.7` | Android Studio 2025.3 分支最新稳定版（与本机 `AI-253.32098...` 同源） |

版本号均为 2026-12-30 实测来自官方清单（见 §5），不是猜的。

## 3. 触发条件与产物

- `pull_request`：每个 PR 全量跑一遍，结果进 job summary + artifact。
- `push` 标签 `v*`：发版时再跑一遍，作为「发版前最后一关」。
- `workflow_dispatch`：手动触发。
- 同一 ref 下 PR 并发会取消旧 run（`cancel-in-progress`），tag push 不取消。

产物：

- job summary：每个 job 末尾追加一段「矩阵项 / 结果 / 命令」，verifier job 还会把
  Markdown 报告（截断 20KB）贴进 summary，PR 直接能看。
- artifact：`plugin-verifier-<id>`，内容为 `build/reports/pluginVerifier`
  （HTML 便读 / Markdown 贴评论 / PLAIN 排错），保留 30 天。

## 4. 失败阈值（只拦硬问题）

`pluginVerification.failureLevel` 显式设为 4 项：

- `INVALID_PLUGIN` —— 插件结构不合法（缺 plugin.xml、JAR 结构坏）
- `MISSING_DEPENDENCIES` —— 目标 IDE 缺声明/必需依赖（历史上的 AI-232 扫描报错就是它）
- `NOT_DYNAMIC` —— 不能作为动态插件加载
- `COMPATIBILITY_PROBLEMS` —— 二进制/API 不兼容

`DEPRECATED_API_USAGES`、`INTERNAL_API_USAGES`、`EXPERIMENTAL_API_USAGES`、
`OVERRIDE_ONLY_API_USAGES`、`PLUGIN_STRUCTURE_WARNINGS` 等**只进报告、不判红**——
先让矩阵稳定跑起来看清报告，再决定要不要收紧（改 `build.gradle.kts` 那一行即可）。

## 5. 维护

### 查一个分支有哪些版本（实测可用）

- IntelliJ IDEA Community（`ideaIC`）全部版本：
  `https://www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/ideaIC/maven-metadata.xml`
  （2026-12-30 查得各分支最新：2023.1.7 / 2023.2.8 / 2023.3.8 / 2024.1.7 / 2024.2.6 / 2024.3.7.1 / 2025.1.7.2 / 2025.2.6.6 / 2025.3.6.4）
- Android Studio 全部版本（含 build 号、稳定/Patch/Canary 通道、下载链接）：
  `https://jb.gg/android-studio-releases-list.json`（约 1MB，`content.item[]` 的
  `version` / `build` / `channel`；取 `Release`/`Patch` 里版本号最大的当稳定版）

### 加一个矩阵项

1. 在 `.github/workflows/plugin-compatibility.yml` 对应 job 的 `matrix.include` 里加一行
   （`plugin-verify` 记得给唯一 `id`，artifact 名靠它区分）。
2. 本地复跑验证命令能跑通（见 §6；首次会下载 1GB 上下的 IDE）。
3. 改完矩阵后更新本文件 §2 的表格。

### 改 IDE 类型码

`build.gradle.kts` 里 `dsh.ide.type` 走 `IntelliJPlatformType.fromCode(...)`，合法码是
`IC` / `IU` / `AI`（Android Studio）/ `PC` / …；额外兼容旧写法 `android-studio`、`as`。

### 不传属性时的行为

本地不传 `dsh.verify.ides` 时，`pluginVerification.ides` 仍只校验本机 IDE
（`dsh.ide.localPath` → `C:\Program Files\Android\Android Studio` → Gradle 缓存里的 ideaIC），
和以前的零下载行为一致。

## 6. 本地复跑

```bash
# 注意：先 unset JAVA_HOME（本机默认 JDK 指向损坏的 jbr-17），且本仓构建口径见 MEMORY
unset JAVA_HOME

# ① 231 SDK 编译检查（下载 ~600MB IC / ~1.3GB AS 到 Gradle 缓存，仅首次）
./gradlew compileJava -Pdsh.ide.type=IC -Pdsh.ide.version=2023.1.7 --console=plain
./gradlew compileJava -Pdsh.ide.type=AI -Pdsh.ide.version=2023.1.1.28 --console=plain

# ② Plugin Verifier（验证 1 个或多个目标；逗号分隔）
./gradlew buildPlugin verifyPlugin -Pdsh.verify.ides="IC:2023.3.8" --console=plain
./gradlew buildPlugin verifyPlugin -Pdsh.verify.ides="IC:2024.2.6,AI:2024.2.1.12" --console=plain

# ③ 不传属性 = 只验本机 IDE（原行为）
./gradlew verifyPlugin --console=plain
```

报告在 `build/reports/pluginVerifier/`。

## 7. 背景与局限

- **为什么不把 231 塞进 Verifier**：Verifier 1.410/1.411 最低支持 233，231/232 的 IDE 它
  拒绝/无法验证。用「以 231 SDK 编译」补上 API 存在性这一层；运行时行为差异
  （231 上缺某个平台内部类、JCEF 版本差异等）仍靠真机和 JetBrains Marketplace 的
  内置扫描兜底。
- **Verifier 通过 ≠ 真机可用**：它做静态校验，不启动 IDE。JCEF 浏览器、工具窗口等
  SWING/平台 UI 行为要在真机（至少一个 231 时代 IDE + 一个 253 时代 IDE）上点一遍。
- **CI 首次下载大**：每个 verify job 要下 1GB+ IDE（AS 的 Linux 包走
  `redirector.gvt1.com`），首次全量矩阵约 5~6GB；`gradle/actions/setup-gradle@v4`
  会缓存 Gradle 与已下载的 IDE，后续 run 会明显变快（缓存上限受仓库限制）。
- **Android Studio 版本号是营销版本**（`2024.2.1.12`），不是 build；IJPGP 经官方
  releases 清单换算成 `AI-242...` 再下安装包。版本号必须与清单里的 `version` 完全一致。
