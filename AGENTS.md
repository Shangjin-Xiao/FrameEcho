# AGENTS.md

本文档为 `FrameEcho` 仓库提供本地研发与自动化代理的代码格式、静态分析、Android Lint、单元测试、构建及 `scripts/` 资源生成脚本与单元测试指引，与 `.github/workflows/ci.yml`（含 Android `test` 与并行 `scripts-test` 作业）及 `.github/workflows/release.yml` 前置 `verify` 门禁保持完全对齐。

## 模块与分发风味

根据 `settings.gradle.kts` 与 `app/build.gradle.kts`，项目包含以下 4 个 Gradle 模块（构建基线：JDK 17+、`minSdk = 26`、`compileSdk = 36`、Gradle 8.11.1、AGP 8.9.1、Kotlin 2.1.10）：

- `:app`：Android 应用模块，配置了 `distribution` 风味维度，包含 `github`（GitHub Releases 渠道，启用应用内更新）与 `play`（Google Play 渠道，离线、禁用应用内更新、裁剪多余媒体与网络权限）两个分发风味。
- `:core:common`：通用工具与基础能力库模块。
- `:core:media`：视频抽帧、缩略图游标、HDR 色彩与导出核心模块。
- `:core:model`：跨模块共享数据模型。

## 编码规范与门禁约束

1. **严格编译告警拦截**：四个模块均已迁移至类型安全的 `kotlin { compilerOptions { ... } }`，并强制启用 `JvmTarget.JVM_17` 与 `allWarningsAsErrors.set(true)`，任何 Kotlin 编译器告警均会导致构建失败。
2. **严格 Android Lint 门禁**：四个模块均启用 `warningsAsErrors = true` 与 `abortOnError = true`，并引用根目录共享的 `lint.xml`（仅将外部发版触发的 `GradleDependency` 与 `AndroidGradlePluginVersion` 设为 `informational`）。严禁以 `@SuppressLint` 或 `lint-baseline.xml` 掩盖真实缺陷；修改 `app/src/main/res/values/strings.xml` 时必须同步更新 `values-es`、`values-ja`、`values-zh-rCN`。
3. **禁止静默空 `catch` 块**：Detekt 已收紧 `EmptyCatchBlock` 与 `SwallowedException` 规则（不再放行 `catch (_: Exception) { }`）。捕获异常时应记录脱敏日志（如复用 `LogUtils.w` / `LogUtils.e`），或在确属预期降级探测时显式命名为 `ignored` / `expected` 并说明原因。
4. **禁止吞没协程取消异常**：在挂起函数或协程上下文中捕获泛化 `Exception` 时，必须先显式重新抛出 `CancellationException`。
5. **遵循仓库依赖模式**：`settings.gradle.kts` 启用了 `RepositoriesMode.FAIL_ON_PROJECT_REPOS`，禁止在子模块构建脚本中声明项目级 `repositories`。

## 标准检查、测试与构建命令

请在仓库根目录**分步顺序执行**以下命令（避免并发任务争用或内存峰值过高）：

### 1. 自动格式化与格式校验（Spotless + ktlint）

```bash
./gradlew spotlessApply
./gradlew spotlessCheck
```

### 2. Kotlin 格式与 AST 静态分析（Spotless + Detekt，与 `ci.yml` 及 `release.yml` 前置 `verify` 作业一致）

```bash
./gradlew spotlessCheck detekt --no-daemon --stacktrace
```

### 3. Android Lint 静态检查（双风味 + 全部核心模块）

```bash
./gradlew lintGithubDebug lintPlayDebug :core:common:lintDebug :core:media:lintDebug :core:model:lintDebug --no-daemon --stacktrace
```

### 4. 双风味 Debug 单元测试（与 `ci.yml` 一致）

```bash
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest :core:common:testDebugUnitTest :core:media:testDebugUnitTest :core:model:testDebugUnitTest --no-daemon --stacktrace
```

### 5. 双风味 Release 单元测试（与 `release.yml` 前置 `verify` 作业一致）

```bash
./gradlew testGithubReleaseUnitTest testPlayReleaseUnitTest :core:common:testReleaseUnitTest :core:media:testReleaseUnitTest :core:model:testReleaseUnitTest --no-daemon --stacktrace
```

> 说明：`app/build.gradle.kts` 仅在任务图包含 `:app:assembleRelease`、`:app:assembleGithubRelease`、`:app:assemblePlayRelease`、`:app:bundleRelease`、`:app:bundleGithubRelease` 或 `:app:bundlePlayRelease` 等打包任务时才强制要求生产签名属性，因此上述 Release 单元测试命令可在无生产签名密钥的本地环境及只读 `verify` 作业中安全执行。

### 6. 双风味 Debug 构建（与 `ci.yml` 一致）

```bash
./gradlew assembleGithubDebug assemblePlayDebug --no-daemon --stacktrace
```

> 提示：在内存受限环境（默认 `-Xmx2048m`）执行构建时，可附加 `--max-workers=2` 降低并发峰值内存。

## 重要约束：禁止单独调用无风味 `testReleaseUnitTest`

- **严禁**使用 `./gradlew testReleaseUnitTest`（或 `./gradlew testDebugUnitTest`）代替上述显式双风味测试命令。
- 原因：`:app` 模块定义了 `github` 与 `play` 两个产品风味，生成的单元测试任务名为 `testGithubReleaseUnitTest` 与 `testPlayReleaseUnitTest`（Debug 同理）。直接调用无风味的 `testReleaseUnitTest` 时，Gradle 仅会匹配没有风味维度的 `:core:common`、`:core:media`、`:core:model` 模块，从而**静默跳过 `:app` 模块的全部单元测试文件**（包括 `DistributionAndPermissionPolicyTest` 等双风味权限与策略校验测试）。

## `scripts/` 独立 Node.js 清单约定

- **隔离前端依赖**：横幅生成脚本 `scripts/make_banner.js` 所需的 `sharp` 依赖仅声明并锁定在 `scripts/package.json` 与 `scripts/package-lock.json` 中，请勿在仓库根目录新增 `package.json` 或 `package-lock.json`，以免干扰 Android Gradle 构建流水线（`.github/workflows/ci.yml`）。
- **忽略规则复用**：根目录 `.gitignore` 已包含 `node_modules/` 规则，自动覆盖 `scripts/node_modules/`，请勿将 `scripts/node_modules/` 纳入版本控制。
- **失败显式返回非零退出码**：`scripts/make_banner.js` 在依赖缺失、源截图缺失、`icon.svg` 缺少 `<defs>` 块或文件写入失败时必须以退出码 `1` 终止，且通过临时文件原子重命名覆盖 `assets/banner.svg`，防止异常中断留下损坏文件。

## 横幅脚本本地与 CI 验证流程

当修改 `scripts/make_banner.js`、`icon.svg`、`assets/screenshot_*.jpg` 或 `scripts/package.json` / `scripts/package-lock.json` 后，请在仓库根目录按顺序执行以下命令进行本地验证：

```bash
npm --prefix scripts ci && npm --prefix scripts run banner && npm --prefix scripts test
```

> 说明：远端 `.github/workflows/ci.yml` 已配置与 Android `test` 作业并行运行的 `scripts-test`（`Scripts Unit Tests`）作业，在每次 `push`（`main`）与 `pull_request` 上自动执行 `npm --prefix scripts ci` 与 `npm --prefix scripts test`（不执行会改写受版本控制文件 `assets/banner.svg` 的 `npm --prefix scripts run banner`，测试已在临时目录中完整覆盖原子写入与异常退出路径）。
