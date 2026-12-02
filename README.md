# FrostTvIme（白霜 TV 双模输入法 & 手机伴侣）

面向 Android TV（最低兼容 **Android 6.0 / API 23 / 32 位 `armeabi-v7a`**）与 Android 手机的双模联动输入法工程：

- **`:tv-ime`（电视端输入法 APK）**
  - 内置 `librime` 原生引擎与预编译 **白霜拼音（14 键并键 / 26 键全拼）** 离线词库，秒启动、低内存占用。
  - 纯 Canvas 极简毛玻璃暗色键盘，支持遥控器方向键边缘循环、数字键 `1~6` 快捷选词、独立英文与符号直输。
  - 内建局域网 UDP 子网+全网双通道广播（`45454`）、`NsdManager (mDNS)` 服务发现、WebSocket 实时长连接（`45455`）与免装 App 扫码网页遥控输入兜底（`45456`），支持电视待机（STR）亮屏与断网重连自动复活。
  - 可选开启 **TV 无障碍增强服务**（长效保活联动、手机触控板全局滑屏手势、主页/返回按键注入、非标输入框中文直填）与 **ADB `WRITE_SECURE_SETTINGS` 防重置守护**（防止流氓电视固件重启篡改默认输入法，支持免跳转一键自激活）。
- **`:mobile-companion`（手机端伴侣 APK）**
  - 电视唤起输入框时手机自动弹出毛玻璃底部输入条（实时同步电视下划线预览、回车直接触发电视搜索、一键展开大屏遥控器）。
  - **全新大尺寸可滑动全功能遥控面板**：超大毛玻璃手势触控板（支持丝滑方向键连发选片 / 电视真实滑屏手势切换、轻点确认、双指返回、长按菜单，亦可一键切换大十字方向盘），配备返回、主页、菜单、长按连续音量加减、静音、播放暂停与电源休眠键。
  - **内置纯 Kotlin 无线 ADB 直连引擎**：免电脑在手机上输入电视 IP 即可一键给电视授予 `WRITE_SECURE_SETTINGS` 防重置权限、自动启用并锁定默认输入法、自动开启 TV 无障碍增强，并提供全局 ADB 按键/滑屏兜底。
  - **长效防掉线与秒级寻址自愈**：内置手机端无障碍保活与省电白名单引导，UDP 监听遇后台冻结自动重绑复活；路由器 DHCP 重分配电视 IP 后支持 `/24` 全网段并发秒扫重连与手动绑定电视 IP。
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
