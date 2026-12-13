# AGENTS.md

本文件定义了 `FrameEcho` 主仓库中 `scripts/` 资源生成脚本的独立依赖清单与本地验证规范。

## `scripts/` 独立 Node.js 清单约定

- **隔离前端依赖**：横幅生成脚本 `scripts/make_banner.js` 所需的 `sharp` 依赖仅声明并锁定在 `scripts/package.json` 与 `scripts/package-lock.json` 中，请勿在仓库根目录新增 `package.json` 或 `package-lock.json`，以免干扰 Android Gradle 构建流水线（`.github/workflows/ci.yml`）。
- **忽略规则复用**：根目录 `.gitignore` 已包含 `node_modules/` 规则，自动覆盖 `scripts/node_modules/`，请勿将 `scripts/node_modules/` 纳入版本控制。
- **失败显式返回非零退出码**：`scripts/make_banner.js` 在依赖缺失、源截图缺失、`icon.svg` 缺少 `<defs>` 块或文件写入失败时必须以退出码 `1` 终止，且通过临时文件原子重命名覆盖 `assets/banner.svg`，防止异常中断留下损坏文件。

## 横幅脚本本地验证流程

当修改 `scripts/make_banner.js`、`icon.svg`、`assets/screenshot_*.jpg` 或 `scripts/package.json` / `scripts/package-lock.json` 后，请在仓库根目录按顺序执行以下命令进行验证：

```bash
npm --prefix scripts ci && npm --prefix scripts run banner && npm --prefix scripts test
```
