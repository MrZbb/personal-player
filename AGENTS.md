# 映流（Personal Player）开发与发包规则

## 发版与打包流程

每次发布新版本（或用户要求打正式包）时，按以下顺序执行：

1. **升级版本号与文档**
   - 在 `app/build.gradle` 中递增 `versionCode`（+1），并更新 `versionName` 为严格三段数字 `X.Y.Z`（不能带前导零或后缀，如 `1.3.2`）。
   - 在 `CHANGELOG.md` 顶部补充新版本记录（`## X.Y.Z · <versionCode>`）。
   - 更新 `README.md` 顶部的当前版本号、`dist/yingliu-X.Y.Z-arm64.apk` 安装说明及 `versionCode`。

2. **构建与验证**
   - 激活本机环境后运行单测、Lint 和正式包构建：
     ```sh
     . .local-tools/env.sh
     ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
     ```
   - 必须全部通过，不允许跳过单测或带着 Lint 错误出包。

3. **归档与签名校验**
   - 将 `app/build/outputs/apk/release/app-release.apk` 复制到 `dist/yingliu-<versionName>-arm64.apk`（权限 `644`）。
   - 使用 Android Build Tools 的 `aapt2 dump badging` 核对：
     - `packageName` 仍为 `app.yingliu.player`
     - `versionCode`、`versionName` 与目标版本一致
   - 使用 `apksigner verify --print-certs` 核对新包签名证书的 SHA-256 指纹与上一版 `dist/` 正式包完全一致，确保可覆盖安装保留数据。

4. **同步到本地更新目录（供平板 SMB / WebDAV 自动更新）**
   - 若本机存在 `.local-tools/apk-publish-dir`（该文件不纳入版本控制），读取其中配置的目录路径，将 `dist/yingliu-<versionName>-arm64.apk` 复制到该目录的**第一层根目录**下（权限 `644`）。
   - 必须保持文件名格式严格为 `yingliu-X.Y.Z-arm64.apk`，不要新建子目录或附加后缀，且包体不超过 200 MiB。

## 提交与推送规范

- `git commit` / `git push` 前必须核对 `git status` 和 `git diff`，确认未包含 `signing.properties`、`local.properties`、`.local-tools/`、`dist/`、密钥/证书、真实账号密码、API 令牌、本机绝对路径或真实内网地址等敏感信息。
- 仅在用户明确要求时执行 `git push`。
