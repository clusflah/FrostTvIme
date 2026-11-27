# FrostTvIme（白霜 TV 双模输入法 & 手机伴侣）

面向 Android TV（最低兼容 **Android 6.0 / API 23 / 32 位 `armeabi-v7a`**）与 Android 手机的双模联动输入法工程：

- **`:tv-ime`（电视端输入法 APK）**
  - 内置 `librime` 原生引擎与预编译 **白霜拼音（14 键并键 / 26 键全拼）** 离线词库，秒启动、低内存占用。
  - 纯 Canvas 极简毛玻璃暗色键盘，支持遥控器方向键边缘循环、数字键 `1~6` 快捷选词、独立英文与符号直输。
  - 内建局域网 UDP 自动发现（`45454`）、WebSocket 实时长连接（`45455`）与免装 App 扫码网页输入兜底（`45456`），右上角高清矢量二维码支持一键放大，自动过滤 `tun/ppp` 等代理虚拟网卡。
  - 智能兼容电视第三方影视 App 自绘假搜索框（`TYPE_NULL` 自动回退 `SOURCE_DPAD` 硬件级按键注入），内置 Leanback 设置与状态激活引导页。
- **`:mobile-companion`（手机端伴侣 APK）**
  - 电视唤起输入框时手机自动弹出毛玻璃底部输入条（实时同步电视下划线预览、回车直接触发电视搜索）。
  - 未授悬浮窗权限、锁屏状态或开启游戏/观影免打扰时，自动降级为高优先级横幅通知 `RemoteInput` 内联回复。
  - 悬浮窗、通知栏与快捷面板均支持 **一键读取剪贴板**（自动识别提取 4~8 位登录验证码，或原样推送长密码/URL/Cookie）。
  - 支持下拉控制中心快捷磁贴（`TileService`）主动唤起输入面板，内附可折叠极简方向键栏（`← ↑ ↓ → 确认 返回`，支持长按连发），输完首字母即可顺手点选海报。
  - 基于系统 `NetworkCallback` 识别家庭路由器网关/SSID，离家或移动数据下彻底关闭 Socket 零耗电休眠；连上家庭 Wi-Fi 时直绑物理 `TRANSPORT_WIFI` 网卡绕过手机端 VPN/TUN 代理拦截。

---

## 一键云端构建与发布（GitHub Actions）

本仓库已内置完整 `.github/workflows/build.yml`，**无需本地安装 Android SDK/NDK，也无需提交 `gradle-wrapper.jar` 或预编译 `.so`**：

1. 将本目录初始化为 Git 仓库并推送到 GitHub `main` 分支：
   ```bash
   cd FrostTvIme
   git init -b main
   git add .
   git commit -m "feat: initial release of FrostTvIme and mobile companion"
   git remote add origin <你的 GitHub 仓库地址>
   git push -u origin main
   ```
2. GitHub Actions 将自动交叉编译兼容 API 23 的单文件 `librime.so`（`armeabi-v7a` & `arm64-v8a`）、预编译白霜 14/26 键词库并打包签名双端 APK，构建产物位于 Actions 页面 `Artifacts` 中。
3. 推送 `v*` 标签即可自动创建 GitHub Release 并挂载双端 APK 下载链接：
   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```

### 可选：配置固定自有签名 Secrets
若未配置 Secrets，CI 会生成并缓存固定签名以支持覆盖安装；如需使用自有密钥库，可在 GitHub 仓库 **Settings -> Secrets and variables -> Actions** 添加：
- `KEYSTORE_BASE64`：`base64 -w 0 release.jks` 输出文本
- `KEYSTORE_PASSWORD`：密钥库密码
- `KEY_ALIAS`：密钥别名
- `KEY_PASSWORD`：密钥密码

---

## TV 端安装与激活说明

安装 `frost-tv-ime-release.apk` 后，可直接打开桌面上的「**白霜TV双模输入法**」按引导卡片启用；若精简版电视系统隐藏了系统输入法设置页，可通过 ADB 一键激活：

```bash
adb connect <电视局域网IP>:5555
adb shell ime enable com.frost.tvime/.TvImeService
adb shell ime set com.frost.tvime/.TvImeService
```
