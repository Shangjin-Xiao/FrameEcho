# FrameEcho 开发与验证指南

本文档记录 `FrameEcho` 仓库在本地开发与持续集成（`.github/workflows/ci.yml`、`.github/workflows/release.yml`）中使用的标准双风味检查、测试与构建命令。

## 模块与分发风味

根据 `settings.gradle.kts` 与 `app/build.gradle.kts`，项目包含以下 4 个 Gradle 模块：

- `:app`：Android 应用模块，配置了 `distribution` 风味维度，包含 `github`（启用应用内更新）与 `play`（禁用应用内更新、裁剪权限）两个分发风味。
- `:core:common`
- `:core:media`
- `:core:model`

## 标准验证命令

请在仓库根目录使用 Gradle Wrapper（JDK 17）分步顺序执行以下命令，避免并行工作线程争用。

### 1. 双风味 Android Lint（覆盖全部 4 个模块）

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

## 重要约束：禁止单独调用无风味 `testReleaseUnitTest`

- **严禁**使用 `./gradlew testReleaseUnitTest`（或 `./gradlew testDebugUnitTest`）代替上述显式双风味测试命令。
- 原因：`:app` 模块定义了 `github` 与 `play` 两个产品风味，生成的单元测试任务名为 `testGithubReleaseUnitTest` 与 `testPlayReleaseUnitTest`（Debug 同理）。直接调用无风味的 `testReleaseUnitTest` 时，Gradle 仅会匹配没有风味维度的 `:core:common`、`:core:media`、`:core:model` 模块，从而**静默跳过 `:app` 模块的全部单元测试文件**（包括 `DistributionAndPermissionPolicyTest` 等双风味权限与策略校验测试）。
- 请始终显式指定 `testGithubReleaseUnitTest testPlayReleaseUnitTest`（或 `testGithubDebugUnitTest testPlayDebugUnitTest`）以及三个 `:core:*` 模块的测试任务。
