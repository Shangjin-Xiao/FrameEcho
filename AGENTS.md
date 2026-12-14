# AGENTS.md

本文档为 FrameEcho 仓库提供本地研发与自动化代理的构建、静态检查与单元测试指引，与 `.github/workflows/ci.yml` 门禁保持完全对齐。

## 模块与分发渠道

- `:app`：Android 应用模块，包含 `distribution` 维度的两个产品渠道：
  - `github`：GitHub Releases 渠道（启用应用内更新检查）。
  - `play`：Google Play 渠道（离线、移除多余媒体与网络权限）。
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

以下三组任务请**分步执行**（避免并发 Lint 与单测相互干扰或内存峰值过高）。

### 1. Android Lint 静态检查（双渠道 + 全部核心模块）

本地开发（使用 Gradle 守护进程加速）：

```bash
./gradlew lintGithubDebug lintPlayDebug :core:common:lintDebug :core:media:lintDebug :core:model:lintDebug --stacktrace
```

CI 严格复现（与 `.github/workflows/ci.yml` 一致）：

```bash
./gradlew lintGithubDebug lintPlayDebug :core:common:lintDebug :core:media:lintDebug :core:model:lintDebug --no-daemon --stacktrace
```

### 2. 单元测试（双渠道 + 全部核心模块）

本地开发（使用 Gradle 守护进程加速）：

```bash
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest :core:common:testDebugUnitTest :core:media:testDebugUnitTest :core:model:testDebugUnitTest --stacktrace
```

CI 严格复现（与 `.github/workflows/ci.yml` 一致）：

```bash
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest :core:common:testDebugUnitTest :core:media:testDebugUnitTest :core:model:testDebugUnitTest --no-daemon --stacktrace
```

### 3. Debug APK 构建（双渠道）

本地开发（使用 Gradle 守护进程加速）：

```bash
./gradlew assembleGithubDebug assemblePlayDebug --stacktrace
```

CI 严格复现（与 `.github/workflows/ci.yml` 一致）：

```bash
./gradlew assembleGithubDebug assemblePlayDebug --no-daemon --stacktrace
```

> 提示：在内存受限环境（默认 `-Xmx2048m`）同时打包双渠道 APK 时，若遇到打包内存峰值，可先停止守护进程并限制并发度：
> ```bash
> ./gradlew --stop && ./gradlew assembleGithubDebug assemblePlayDebug --max-workers=2 --no-daemon --stacktrace
> ```
