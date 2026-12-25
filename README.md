# ClipBridge（Win11 ↔ OPPO Find X8 轻量剪切板与文件同步）

专为 **Windows 11** 与 **OPPO Find X8 (ColorOS 17 / Android 17)** 打造的极简双端剪切板与文件同步工具。

---

## 核心特性

### 1. 五通道自动切换传输
- **USB 有线直连**：通过 `adb reverse tcp:45888 tcp:45888` 走本地回环极速直连，全功能支持文本、10MB 图片与无限大文件流式传输。
- **Wi-Fi 局域网优先**：自动发现或手动指定局域网 IP，WebSocket 承载剪切板同步，同端口 HTTP 流式承载双向无上限文件传输。
- **虚拟组网（Mesh）**：支持配置 Tailscale / ZeroTier 等虚拟组网 IP，跨网直连。
- **云端加密中转（E2EE Relay）**：无直连时自动切入端到端加密（AES-256-GCM）云端中转，支持默认公共节点或自定义私服。
- **经典蓝牙 SPP 兜底**：纯离线时自动切换蓝牙 SPP，支持纯文本同步与双向 32KB 流式分片文件传输。

### 2. 完整传输管理与文件预览
- 独立「传输管理」页面，支持任务概览统计、**暂停 / 继续 / 取消 / 断点续传**与清理已完成记录。
- 卡片左侧提供**图片降采样缩略图预览**与按文件类型区分的图标徽章，右下角标注发送/接收方向。
- 点击任务卡片即可调用系统应用**直接打开本地文件**。

### 3. FlClash 液态玻璃 + 微立体 M3 Expressive 界面（Android 端）
- **清澈液态玻璃悬浮导航栏**：基于 `Haze` 硬件加速实时背景模糊与挖空外圈投影，加宽自适应槽位并支持**水平拖动实时跟手切换**与触觉反馈。
- **顶部渐进式模糊标题栏**：内容全屏铺开，滚动时顺滑渐进虚化穿过标题栏。
- **曲奇步进主控卡片**：未启动时为精致小圆，启动时旋转展开为 12 瓣曲奇，运行期间**每秒顺时针步进旋转一格（`30°`）**直观指示运行态；主按钮采用半透明通透玻璃 9 瓣曲奇变形设计；状态文案支持上浮切换动画与语义色高亮（成功绿 / 警告琥珀 / 失败红）。
- **底部抽屉优先交互**：点击主页通道小块、「电脑配对 / 后台通道」及已配对蓝牙设备列表均原地弹出 `ModalBottomSheet`，无反直觉跨页跳转。
- **10 套内置主题配色**：支持 Android 12+ 系统动态取色，以及极光蓝、青碧蓝、翡翠绿、森系绿、靛青蓝、鸢尾紫、琥珀橙、珊瑚粉、石墨灰，点击即时全局生效并持久化。

### 4. ColorOS 17 流体云与后台读取
- **流体云联动**：采用 Android 16+ 原生 Live Updates 通道，实时显示当前通道与文件传输百分比进度。
- **后台剪切板读取**：支持 **Shizuku 零闪烁后台读取**，也可搭配**无障碍服务**兜底或点击「立即推送当前剪切板」手动补发。
- **Win11 集成**：自动注册当前用户级资源管理器右键菜单「发送到 OPPO Find X8 (ClipBridge)」，接收文件自动写入 `Clipboard.SetFileDropList` 支持直接 `Ctrl+V` 粘贴。
- **安全与防坑**：SHA-256 防回声死循环、跳过密码管理器敏感内容（`EXTRA_IS_SENSITIVE`）、10MB 图片流式读取防 OOM、非 PNG 图片写入 Win11 自动转码 PNG。

---

## 目录结构

```text
ClipBridge-X8-Win11/
├── win11-tray/          # Win11 原生系统托盘端 (C# / .NET 8.0-windows, 零第三方依赖)
└── android-find-x8/     # OPPO Find X8 手机端 (Kotlin / Jetpack Compose / M3 Expressive / Haze / 纯 arm64-v8a)
    ├── app/src/main/java/com/clipbridge/x8/
    │   ├── ui/flclash/  # 液态玻璃导航栏、曲奇变形动效与微立体卡片组件库
    │   ├── ui/screens/  # 仪表盘 / 传输管理 / 连接配置与主题配色页面
    │   └── ui/theme/    # 动态取色 + 10 套预设主题配色引擎
    └── ...
```

---

## 一、Win11 端编译与运行

### 环境要求
- 安装 [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)（Windows x64）。
- 电脑已开启蓝牙，并在 Windows「设置 > 蓝牙和其他设备」中与 **OPPO Find X8 完成配对**。

### 编译为单文件绿色版（PowerShell）
```powershell
cd win11-tray
dotnet publish -c Release -r win-x64 --self-contained false -p:PublishSingleFile=true
```
生成的 `ClipBridge.Win.exe` 位于 `win11-tray\bin\Release\net8.0-windows10.0.19041.0\win-x64\publish\`。

### 运行与配置
1. 双击运行后常驻右下角系统托盘，首次运行会自动生成 6 位配对码（右键托盘图标可查看或复制）。
2. 首次启动若弹出 Windows 防火墙提示，请勾选**专用网络**放行（用于局域网 45888/45889 端口）。
3. 可通过资源管理器右键菜单「**发送到 OPPO Find X8 (ClipBridge)**」或托盘菜单发送文件，并支持自定义文件保存目录、开机自启与传输管理。

---

## 二、OPPO Find X8 端编译与安装

### 1. 编译 APK
- 工程已锁定纯 `arm64-v8a`，`compileSdk = 37`，`targetSdk = 36`，`minSdk = 35`。
- **`release` 签名与 `debug` 签名独立分开**：将 `keystore.properties` 与 `clipbridge-release.jks` 置于 `android-find-x8/` 目录后，执行：
  ```powershell
  cd android-find-x8
  .\gradlew.bat assembleRelease
  ```
- 仅本地调试可执行 `.\gradlew.bat assembleDebug`（默认调试签名）。

> 注意：`release` 与 `debug` 包名相同（`com.clipbridge.x8`），互相切换安装需先卸载旧包。

### 2. 真机必开设置（ColorOS 17）
1. **开启禁止权限监控**：`设置 > 系统与更新 > 开发者选项` > 开启「**禁止权限监控**」。
2. **开启实况通知（流体云）**：`应用信息 > 通知管理` > 允许通知并开启「**实况通知 / 流体云**」。
3. **后台剪切板读取（推荐 Shizuku）**：
   - 激活 **Shizuku** 并在应用内授权，即可零闪烁后台读取与推送；
   - 或开启**无障碍服务**兜底（覆盖安装更新或被系统回收后如提示无法运行，重新开关一次即可）。
4. **防杀后台**：`应用信息 > 耗电管理` 开启「允许后台活动」与「允许自启动」，关闭「后台冻结」。

### 3. PowerShell 侧载安装与授权
```powershell
adb devices -l
$dev = "你的FindX8序列号"
$pkg = "com.clipbridge.x8"

# 1. 安装 Release APK（或替换为 debug 包路径）
adb -s $dev install -r android-find-x8\app\build\outputs\apk\release\app-release.apk

# 2. 解锁侧载应用的受限制设置并放行后台读剪切板
adb -s $dev shell appops set $pkg ACCESS_RESTRICTED_SETTINGS allow
adb -s $dev shell appops set $pkg READ_CLIPBOARD_IN_BACKGROUND allow
```

---

## 三、统一二进制协议说明

USB / 局域网 / 虚拟组网 WebSocket（Binary 帧）与蓝牙 SPP 流共用同一套帧格式：
```text
+------------+----------------------+--------------------+------------------+
| Type (1B)  | SHA-256 Hash (32B)   | Payload Len (4B BE)| Payload (N bytes)|
+------------+----------------------+--------------------+------------------+
```
- `0x01`（`TEXT`）：UTF-8 纯文本
- `0x02`（`IMAGE`）：PNG/JPEG 图片原始字节（上限 10MB，云中转公共节点建议 ≤ 2MB）
- `0x03`（`HEARTBEAT`）：心跳包
- `0x04`（`AUTH`）：配对码鉴权帧（连接建立后首帧发送）
- `0x05`（`FILE_OFFER`）：电脑 → 手机文件下载清单（UTF-8 JSON）
- `0x06`（`FILE_START`）：蓝牙 SPP 文件传输开始元数据
- `0x07`（`FILE_CHUNK`）：蓝牙 SPP 文件分片原始字节（32KB/片，流式读写）
- `0x08`（`FILE_END`）：蓝牙 SPP 单文件传输完成标记
- `0x09`（`FILE_ABORT`）：蓝牙 SPP 传输中断/取消通知（接收端自动清理残缺文件）
