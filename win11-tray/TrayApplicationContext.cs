using System.Diagnostics;
using System.Drawing;
using System.Security;
using ClipBridge.Win.Core;
using ClipBridge.Win.Transport;
using Microsoft.Win32;
using Windows.Data.Xml.Dom;
using Windows.UI.Notifications;

namespace ClipBridge.Win;

public sealed class TrayApplicationContext : ApplicationContext
{
    private const string RunRegPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string AppRegName = "ClipBridgeWin";
    private const string ContextMenuKeyPath = @"Software\Classes\*\shell\ClipBridgeSendToPhone";
    private const string ToastAppId = "ClipBridge.Win";

    private readonly AppConfig _config;
    private readonly NotifyIcon _trayIcon;
    private readonly ToolStripMenuItem _statusItem;
    private readonly ToolStripMenuItem _pauseItem;
    private readonly ToolStripMenuItem _autoStartItem;
    private readonly SyncCoordinator _coordinator;
    private readonly LocalIpcServer _ipcServer;

    public TrayApplicationContext()
    {
        _config = AppConfig.LoadOrCreate();
        _coordinator = new SyncCoordinator(_config);
        _ipcServer = new LocalIpcServer();

        _statusItem = new ToolStripMenuItem("状态：待连接") { Enabled = false };
        var ips = string.Join(", ", LanWebSocketServer.GetLocalIPv4Addresses());
        var infoItem = new ToolStripMenuItem($"配对码：{_config.Token}", null, (_, _) =>
        {
            System.Windows.Forms.Clipboard.SetText(_config.Token);
            ShowBalloon("配对码已复制", $"本机 IP：{ips}\n端口：{LanWebSocketServer.WsPort}");
        });

        var sendFilesItem = new ToolStripMenuItem("发送文件...", null, ChooseAndSendFiles);
        var openFolderItem = new ToolStripMenuItem("打开保存目录", null, OpenSaveDirectory);
        var setFolderItem = new ToolStripMenuItem("更改保存目录...", null, ChooseSaveDirectory);

        _pauseItem = new ToolStripMenuItem("暂停同步", null, TogglePause);
        _autoStartItem = new ToolStripMenuItem("开机自启", null, ToggleAutoStart)
        {
            Checked = IsAutoStartEnabled()
        };
        var exitItem = new ToolStripMenuItem("退出", null, ExitApp);

        var menu = new ContextMenuStrip();
        menu.Items.Add(_statusItem);
        menu.Items.Add(infoItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(sendFilesItem);
        menu.Items.Add(openFolderItem);
        menu.Items.Add(setFolderItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(_pauseItem);
        menu.Items.Add(_autoStartItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(exitItem);

        _trayIcon = new NotifyIcon
        {
            Icon = LoadTrayIcon(),
            Text = "ClipBridge",
            ContextMenuStrip = menu,
            Visible = true
        };
        _trayIcon.DoubleClick += OpenSaveDirectory;

        _coordinator.StatusChanged += status =>
        {
            _statusItem.Text = $"状态：{status}";
            _trayIcon.Text = $"ClipBridge - {status}"[..Math.Min(63, $"ClipBridge - {status}".Length)];
        };

        _coordinator.FilesReceived += files =>
        {
            var tip = files.Count == 1
                ? $"已接收「{Path.GetFileName(files[0])}」，可直接 Ctrl+V 粘贴"
                : $"已接收 {files.Count} 个文件，可直接 Ctrl+V 粘贴";
            ShowBalloon("文件接收完成", tip);
        };

        _coordinator.TransferNotice += (title, text) => ShowBalloon(title, text);

        _ipcServer.FilesRequested += files => _ = HandleOutgoingFilesAsync(files);
        _ipcServer.TextRequested += text => _ = HandleOutgoingTextAsync(text);

        EnsureExplorerContextMenu();
        EnsureToastAumidRegistration();
        _coordinator.Start();
        _ipcServer.Start();
        ShowBalloon("ClipBridge 已启动", "右键托盘图标查看状态与设置");
    }

    private void ChooseAndSendFiles(object? sender, EventArgs e)
    {
        using var dialog = new OpenFileDialog
        {
            Title = "选择要发送到 OPPO Find X8 的文件",
            Multiselect = true,
            CheckFileExists = true
        };
        if (dialog.ShowDialog() == DialogResult.OK && dialog.FileNames.Length > 0)
        {
            _ = HandleOutgoingFilesAsync(dialog.FileNames);
        }
    }

    private async Task HandleOutgoingFilesAsync(IReadOnlyList<string> files)
    {
        if (files.Count == 0) return;

        if (!_coordinator.IsAnyConnected)
        {
            ShowBalloon("分享失败", "未连接到 OPPO Find X8（局域网与蓝牙均未连接）", ToolTipIcon.Warning);
            return;
        }

        var viaBluetooth = !_coordinator.IsLanConnected && _coordinator.IsBluetoothConnected;
        if (viaBluetooth)
        {
            ShowBalloon("蓝牙发送文件", "正在通过蓝牙传输文件（速度较慢，大文件建议连同一 Wi-Fi）");
        }

        var result = await _coordinator.SendFilesToPhoneAsync(files);
        if (result.Success)
        {
            if (result.ViaBluetooth)
            {
                var tip = files.Count == 1
                    ? $"已通过蓝牙发送「{Path.GetFileName(files[0])}」到 OPPO Find X8"
                    : $"已通过蓝牙发送 {files.Count} 个文件到 OPPO Find X8";
                ShowBalloon("蓝牙发送完成", tip);
            }
            else
            {
                var tip = files.Count == 1
                    ? $"正在发送「{Path.GetFileName(files[0])}」到 OPPO Find X8"
                    : $"正在发送 {files.Count} 个文件到 OPPO Find X8";
                ShowBalloon("已发起文件传输", tip);
            }
        }
        else
        {
            ShowBalloon("分享失败", result.ErrorReason ?? "文件发送失败，请检查连接状态", ToolTipIcon.Warning);
        }
    }

    private async Task HandleOutgoingTextAsync(string text)
    {
        var result = await _coordinator.SendTextToPhoneAsync(text);
        if (result.Success)
        {
            var preview = text.Replace("\r", "").Replace("\n", " ");
            if (preview.Length > 30) preview = preview[..30] + "...";
            ShowBalloon("已发送到 OPPO Find X8", preview);
        }
        else
        {
            ShowBalloon("分享失败", result.ErrorReason ?? "文本发送失败，请检查连接状态", ToolTipIcon.Warning);
        }
    }

    /// <summary>
    /// 自动写入当前用户级资源管理器右键菜单「发送到 OPPO Find X8」（无需管理员权限）。
    /// </summary>
    private static void EnsureExplorerContextMenu()
    {
        try
        {
            var exePath = Environment.ProcessPath ?? Application.ExecutablePath;
            using var shellKey = Registry.CurrentUser.CreateSubKey(ContextMenuKeyPath);
            if (shellKey == null) return;
            shellKey.SetValue(null, "发送到 OPPO Find X8 (ClipBridge)");
            shellKey.SetValue("Icon", $"\"{exePath}\",0");
            using var cmdKey = shellKey.CreateSubKey("command");
            cmdKey?.SetValue(null, $"\"{exePath}\" --send \"%1\"");
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.EnsureExplorerContextMenu", ex);
        }
    }

    private void OpenSaveDirectory(object? sender, EventArgs e)
    {
        try
        {
            Directory.CreateDirectory(_config.SaveDirectory);
            Process.Start(new ProcessStartInfo("explorer.exe", $"\"{_config.SaveDirectory}\"")
            {
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.OpenSaveDirectory", ex);
            ShowBalloon("打开目录失败", ex.Message);
        }
    }

    private void ChooseSaveDirectory(object? sender, EventArgs e)
    {
        using var dialog = new FolderBrowserDialog
        {
            Description = "选择手机分享文件的保存目录",
            UseDescriptionForTitle = true,
            SelectedPath = _config.SaveDirectory,
            ShowNewFolderButton = true
        };

        if (dialog.ShowDialog() == DialogResult.OK && !string.IsNullOrWhiteSpace(dialog.SelectedPath))
        {
            try
            {
                Directory.CreateDirectory(dialog.SelectedPath);
                _config.SaveDirectory = dialog.SelectedPath;
                _config.Save();
                ShowBalloon("保存目录已更新", _config.SaveDirectory);
            }
            catch (Exception ex)
            {
                AppLogger.LogError("TrayApplicationContext.ChooseSaveDirectory", ex);
                ShowBalloon("设置保存目录失败", ex.Message);
            }
        }
    }

    private void TogglePause(object? sender, EventArgs e)
    {
        _coordinator.IsPaused = !_coordinator.IsPaused;
        _pauseItem.Checked = _coordinator.IsPaused;
        _statusItem.Text = $"状态：{_coordinator.CurrentStatusText}";
    }

    private void ToggleAutoStart(object? sender, EventArgs e)
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, writable: true);
        if (key == null) return;
        if (IsAutoStartEnabled())
        {
            key.DeleteValue(AppRegName, false);
            _autoStartItem.Checked = false;
        }
        else
        {
            var exePath = Environment.ProcessPath ?? Application.ExecutablePath;
            key.SetValue(AppRegName, $"\"{exePath}\"");
            _autoStartItem.Checked = true;
        }
    }

    private static bool IsAutoStartEnabled()
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, writable: false);
        return key?.GetValue(AppRegName) != null;
    }

    private void ShowBalloon(string title, string text, ToolTipIcon icon = ToolTipIcon.None)
    {
        var displayTitle = icon is ToolTipIcon.Warning or ToolTipIcon.Error ? $"⚠ {title}" : title;
        if (TryShowNativeToast(displayTitle, text))
        {
            return;
        }

        _trayIcon.BalloonTipTitle = title;
        _trayIcon.BalloonTipText = text;
        _trayIcon.BalloonTipIcon = icon;
        _trayIcon.ShowBalloonTip(icon == ToolTipIcon.None ? 3000 : 5000);
    }

    private static void EnsureToastAumidRegistration()
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey($@"Software\Classes\AppUserModelId\{ToastAppId}");
            key?.SetValue("DisplayName", "ClipBridge");
            key?.SetValue("ShowInSettings", 1, RegistryValueKind.DWord);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.EnsureToastAumidRegistration", ex);
        }
    }

    private static bool TryShowNativeToast(string title, string text)
    {
        try
        {
            var safeTitle = SecurityElement.Escape(title) ?? string.Empty;
            var safeText = SecurityElement.Escape(text) ?? string.Empty;
            var xml = new XmlDocument();
            xml.LoadXml(
                $"<toast><visual><binding template=\"ToastGeneric\"><text>{safeTitle}</text><text>{safeText}</text></binding></visual></toast>");
            var toast = new ToastNotification(xml)
            {
                SuppressPopup = false
            };
            ToastNotificationManager.CreateToastNotifier(ToastAppId).Show(toast);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static Icon LoadTrayIcon()
    {
        try
        {
            var asm = typeof(TrayApplicationContext).Assembly;
            using var stream = asm.GetManifestResourceStream("ClipBridge.Win.Resources.tray_copy_icon.ico");
            if (stream != null)
            {
                return new Icon(stream);
            }
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.LoadTrayIcon", ex);
        }
        return SystemIcons.Application;
    }

    private void ExitApp(object? sender, EventArgs e)
    {
        _ipcServer.Dispose();
        _trayIcon.Visible = false;
        _trayIcon.Dispose();
        _coordinator.Dispose();
        Application.Exit();
    }
}
