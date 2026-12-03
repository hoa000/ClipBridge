# ClipBridge（Win11 ↔ OPPO Find X8 轻量剪切板同步）

专为 **Windows 11** 与 **OPPO Find X8 (ColorOS 17 / Android 17)** 打造的极简双端剪切板同步工具：
- **双模自动切换**：同 Wi-Fi 下走局域网 WebSocket（支持**纯文本 + 10MB 以内图片**）；断开 Wi-Fi 或不同网时自动切到**经典蓝牙 SPP 兜底**（支持**纯文本**，免服务器）。
- **ColorOS 17 流体云联动**：采用 Android 16+ 原生 Live Updates 通道，状态栏胶囊实时显示 `Wi-Fi` / `蓝牙` / `待连接`。
- **安全与防坑**：内置 SHA-256 防死循环、自动跳过密码管理器敏感内容（`EXTRA_IS_SENSITIVE`）、10MB 图片走 `FileProvider` 避开 Android Binder 1MB 限制。

---

## 目录结构

```text
ClipBridge-X8-Win11/
├── win11-tray/          # Win11 原生系统托盘端 (C# / .NET 8.0-windows, 零第三方依赖)
└── android-find-x8/     # OPPO Find X8 手机端 (Kotlin / Jetpack Compose / Material 3 / 纯 arm64-v8a)
```

---

## 一、Win11 端编译与运行

### 环境要求
- 安装 [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)（Windows x64）。
- 电脑已开启蓝牙，并在 Windows「设置 > 蓝牙和其他设备」中与你的 **OPPO Find X8 完成配对**。

### 编译为单文件绿色版（PowerShell）
```powershell
cd win11-tray
dotnet publish -c Release -r win-x64 --self-contained false -p:PublishSingleFile=true
```
生成的 `ClipBridge.Win.exe` 位于 `win11-tray\bin\Release\net8.0-windows10.0.19041.0\win-x64\publish\`。

### 运行与配置
1. 双击运行后常驻右下角系统托盘，首次运行会自动生成 6 位配对码（右键托盘图标可查看或复制）。
2. 首次启动若弹出 Windows 防火墙提示，请勾选**专用网络**放行（用于局域网 45888/45889 端口）。
3. 右键托盘图标可开启**开机自启**、暂停同步或查看当前连接模式。

---

## 二、OPPO Find X8 端编译与真机配置

### 1. 编译安装
用 Android Studio 打开 `android-find-x8/` 目录，直接编译 Debug/Release APK（已锁定纯 `arm64-v8a`，`compileSdk = 37`，`targetSdk = 36`）。

### 2. 真机必开设置（ColorOS 17）
1. **开启禁止权限监控**：进入 `设置 > 系统与更新 > 开发者选项`，拉到底部开启「**禁止权限监控**」。
2. **开启实况通知（流体云）**：进入 `应用信息 > 通知管理`，允许通知并开启「**实况通知 / 流体云**」。
3. **防杀后台（个人自用）**：长按应用图标 > `应用信息 > 耗电管理` > 开启「**允许后台活动**」与「**允许自启动**」，关闭「后台冻结」，并在最近任务列表锁定该应用。

### 3. PowerShell 侧载安装与后台剪切板授权
```powershell
# 查看已连接设备序列号
adb devices -l
$dev = "你的FindX8序列号"
$pkg = "com.clipbridge.x8"

# 1. 侧载安装并自动授予常规运行时权限
adb -s $dev install -r -t -g app\build\outputs\apk\debug\app-debug.apk

# 2. 解锁侧载应用的受限制设置
adb -s $dev shell appops set $pkg ACCESS_RESTRICTED_SETTINGS allow

# 3. 放行后台读取剪切板权限（需已开启“禁止权限监控”）
adb -s $dev shell appops set $pkg READ_CLIPBOARD_IN_BACKGROUND allow
```
> 提示：手机重启后如果后台读剪切板失效，重新执行第 3 条命令（或用 Shizuku/无线调试执行）即可恢复。

---

## 三、统一二进制协议说明（方便后续二次扩展）

Wi-Fi WebSocket（Binary 帧）与蓝牙 SPP 流共用同一套帧格式：
```text
+------------+----------------------+--------------------+------------------+
| Type (1B)  | SHA-256 Hash (32B)   | Payload Len (4B BE)| Payload (N bytes)|
+------------+----------------------+--------------------+------------------+
```
- `0x01`：UTF-8 纯文本
- `0x02`：PNG/JPEG 图片原始字节（上限 10MB，蓝牙模式自动跳过）
- `0x03`：心跳包
- `0x04`：配对码鉴权帧（连接建立后首帧发送）
