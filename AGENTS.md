# AGENTS.md

本文档为 `FrameEcho` 仓库提供本地研发与自动化代理的构建、静态检查与单元测试指引，与 `.github/workflows/ci.yml` 及 `.github/workflows/release.yml` 门禁保持完全对齐。

## 模块与分发风味

根据 `settings.gradle.kts` 与 `app/build.gradle.kts`，项目包含以下 4 个 Gradle 模块：

- `:app`：Android 应用模块，配置了 `distribution` 风味维度，包含 `github`（GitHub Releases 渠道，启用应用内更新）与 `play`（Google Play 渠道，离线、禁用应用内更新、裁剪多余媒体与网络权限）两个分发风味。
- `:core:common`：通用工具与基础能力库模块。
- `:core:media`：视频抽帧、缩略图游标、HDR 色彩与导出核心模块。
- `:core:model`：跨模块共享数据模型。
- 环境要求：JDK 17+、`minSdk = 26`、`compileSdk = 36`。

## 严格 Android Lint 门禁

全部 4 个 Android 模块均已启用 `warningsAsErrors = true` 与 `abortOnError = true`，并统一引用根目录共享的 `lint.xml`（仅将外部发版触发的 `GradleDependency` 与 `AndroidGradlePluginVersion` 设为 `informational`）。

- 严禁禁用任何正确性、安全性、性能、可用性或生产力检查规则。
- 严禁在业务代码中通过 `@SuppressLint` 掩盖真实缺陷，也严禁引入 `lint-baseline.xml`。
- 修改或清理 `app/src/main/res/values/strings.xml` 时，必须同步更新 `values-es`、`values-ja`、`values-zh-rCN` 全部 4 套语言文件，避免触发 `ExtraTranslation` 或 `MissingTranslation`。

## 检查、测试与构建命令

以下任务请在仓库根目录使用 Gradle Wrapper（JDK 17）**分步顺序执行**（避免并发 Lint 与单测相互干扰或内存峰值过高）。

### 1. Android Lint 静态检查（双渠道 + 全部核心模块）

```bash
./gradlew lintGithubDebug lintPlayDebug :core:common:lintDebug :core:media:lintDebug :core:model:lintDebug --no-daemon --stacktrace
```

### 2. 双风味 Debug 单元测试（与 `ci.yml` 一致）

```bash
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest :core:common:testDebugUnitTest :core:media:testDebugUnitTest :core:model:testDebugUnitTest --no-daemon --stacktrace
```

### 3. 双风味 Release 单元测试（与 `release.yml` 前置 `verify` 作业一致）

```bash
./gradlew testGithubReleaseUnitTest testPlayReleaseUnitTest :core:common:testReleaseUnitTest :core:media:testReleaseUnitTest :core:model:testReleaseUnitTest --no-daemon --stacktrace
```

> 说明：`app/build.gradle.kts` 仅在任务图包含 `:app:assembleRelease`、`:app:assembleGithubRelease`、`:app:assemblePlayRelease`、`:app:bundleRelease`、`:app:bundleGithubRelease` 或 `:app:bundlePlayRelease` 等打包任务时才强制要求生产签名属性，因此上述 Release 单元测试命令可在无生产签名密钥的本地环境及只读 `verify` 作业中安全执行。

### 4. 双风味 Debug 构建（与 `ci.yml` 一致）

```bash
./gradlew assembleGithubDebug assemblePlayDebug --no-daemon --stacktrace
```

> 提示：在内存受限环境（默认 `-Xmx2048m`）同时打包双渠道 APK 时，若遇到打包内存峰值，可先停止守护进程并限制并发度：
> ```bash
> ./gradlew --stop && ./gradlew assembleGithubDebug assemblePlayDebug --max-workers=2 --no-daemon --stacktrace
> ```

## 重要约束：禁止单独调用无风味 `testReleaseUnitTest`

- **严禁**使用 `./gradlew testReleaseUnitTest`（或 `./gradlew testDebugUnitTest`）代替上述显式双风味测试命令。
- 原因：`:app` 模块定义了 `github` 与 `play` 两个产品风味，生成的单元测试任务名为 `testGithubReleaseUnitTest` 与 `testPlayReleaseUnitTest`（Debug 同理）。直接调用无风味的 `testReleaseUnitTest` 时，Gradle 仅会匹配没有风味维度的 `:core:common`、`:core:media`、`:core:model` 模块，从而**静默跳过 `:app` 模块的全部单元测试文件**（包括 `DistributionAndPermissionPolicyTest` 等双风味权限与策略校验测试）。
- 请始终显式指定 `testGithubReleaseUnitTest testPlayReleaseUnitTest`（或 `testGithubDebugUnitTest testPlayDebugUnitTest`）以及三个 `:core:*` 模块的测试任务。
