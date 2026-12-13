# FrameEcho 研发与编码代理指南

本仓库采用多模块 Android Gradle 架构，包含 `:app`（`github` 与 `play` 双渠道）及 `:core:common`、`:core:media`、`:core:model` 三个核心库模块，构建基线为 JDK 17、Gradle 8.11.1、AGP 8.9.1 与 Kotlin 2.1.10。

## 代码质量门禁与常用命令

提交代码或发起 Pull Request 前，请按顺序执行以下检查，确保与 `.github/workflows/ci.yml` 保持一致：

### 1. 一键自动格式化（Spotless + ktlint）

自动按官方 Kotlin 代码风格（`.editorconfig`）移除未使用导入、清理同包冗余导入、排序导入并统一 `.kt` / `.kts` 缩进排版：

```bash
./gradlew spotlessApply
```

### 2. 格式校验（Spotless）

```bash
./gradlew spotlessCheck
```

### 3. Kotlin AST 静态分析（Detekt）

覆盖全部四个模块，配置位于 `config/detekt/detekt.yml`：

```bash
./gradlew detekt
```

也可与格式检查合并执行（与 CI 严格门禁命令一致）：

```bash
./gradlew spotlessCheck detekt --no-daemon --stacktrace
```

### 4. Android Lint 检查

```bash
./gradlew lintGithubDebug lintPlayDebug :core:common:lintDebug :core:media:lintDebug :core:model:lintDebug --no-daemon --stacktrace
```

### 5. 单元测试

```bash
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest :core:common:testDebugUnitTest :core:media:testDebugUnitTest :core:model:testDebugUnitTest --no-daemon --stacktrace
```

### 6. 构建 Debug APK

```bash
./gradlew assembleGithubDebug assemblePlayDebug --no-daemon --stacktrace
```

> 提示：在内存受限环境（如 `-Xmx2048m`）构建双渠道 APK 时，可附加 `--max-workers=2` 降低并发峰值内存。

## 编码规范与约束

1. **严格编译告警拦截**：四个模块均已迁移至类型安全的 `kotlin { compilerOptions { ... } }`，并强制启用 `JvmTarget.JVM_17` 与 `allWarningsAsErrors.set(true)`，任何 Kotlin 编译器告警均会导致构建失败。
2. **禁止静默空 `catch` 块**：Detekt 已收紧 `EmptyCatchBlock` 与 `SwallowedException` 规则（不再放行 `catch (_: Exception) { }`）。捕获异常时应记录脱敏日志（如复用 `LogUtils.w` / `LogUtils.e`），或在确属预期降级探测时显式命名为 `ignored` / `expected` 并说明原因。
3. **禁止吞没协程取消异常**：在挂起函数或协程上下文中捕获泛化 `Exception` 时，必须先显式重新抛出 `CancellationException`。
4. **遵循仓库依赖模式**：`settings.gradle.kts` 启用了 `RepositoriesMode.FAIL_ON_PROJECT_REPOS`，禁止在子模块构建脚本中声明项目级 `repositories`。
