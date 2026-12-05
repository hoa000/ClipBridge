using System.Diagnostics;
using System.Drawing;
using System.Globalization;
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
    private const string TransferToastGroup = "clipbridge-transfer";
    private const string SendToastTag = "cb-send";
    private const string ReceiveToastTag = "cb-recv";

    private readonly AppConfig _config;
    private readonly NotifyIcon _trayIcon;
    private readonly ToolStripMenuItem _statusItem;
    private readonly ToolStripMenuItem _pauseItem;
    private readonly ToolStripMenuItem _autoStartItem;
    private readonly SyncCoordinator _coordinator;
    private readonly LocalIpcServer _ipcServer;
    private readonly Dictionary<string, long> _lastProgressToastTicks = new(StringComparer.Ordinal);
    private uint _progressSeq;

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
            _lastProgressToastTicks.Remove(ReceiveToastTag);
            RestoreTrayTooltip();
            var tip = files.Count == 1
                ? $"已接收「{Path.GetFileName(files[0])}」，可直接 Ctrl+V 粘贴"
                : $"已接收 {files.Count} 个文件，可直接 Ctrl+V 粘贴";
            ShowBalloon("文件接收完成", tip, toastTag: ReceiveToastTag, toastGroup: TransferToastGroup);
        };

        _coordinator.TransferProgress += HandleTransferProgress;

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

        var result = await _coordinator.SendFilesToPhoneAsync(files);
        if (!result.Success)
        {
            _lastProgressToastTicks.Remove(SendToastTag);
            RestoreTrayTooltip();
            ShowBalloon(
                "分享失败",
                result.ErrorReason ?? "文件发送失败，请检查连接状态",
                ToolTipIcon.Warning,
                toastTag: SendToastTag,
                toastGroup: TransferToastGroup);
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

    private void HandleTransferProgress(TransferProgressInfo info)
    {
        var tag = info.Direction == TransferDirection.Send ? SendToastTag : ReceiveToastTag;
        var headerTitle = (info.Direction, info.ViaBluetooth) switch
        {
            (TransferDirection.Send, true) => "蓝牙发送文件到 OPPO Find X8",
            (TransferDirection.Send, false) => "正在发送文件到 OPPO Find X8",
            (TransferDirection.Receive, true) => "蓝牙接收来自 OPPO Find X8 的文件",
            _ => "正在接收来自 OPPO Find X8 的文件"
        };

        var fileLabel = info.TotalFiles > 1
            ? $"[{info.FileIndex + 1}/{info.TotalFiles}] {info.FileName}"
            : info.FileName;

        switch (info.Stage)
        {
            case TransferStage.Started:
            {
                _lastProgressToastTicks[tag] = Environment.TickCount64;
                var status = info.ViaBluetooth ? "蓝牙传输中（速度较慢，大文件建议连同一 Wi-Fi）" : "准备传输...";
                var (valStr, displayStr, pct) = FormatProgressValues(info);
                UpdateTrayTransferTooltip(info.Direction, pct);
                TryShowProgressToast(tag, headerTitle, fileLabel, valStr, displayStr, status);
                break;
            }
            case TransferStage.InProgress:
            {
                var now = Environment.TickCount64;
                if (_lastProgressToastTicks.TryGetValue(tag, out var lastTick) && now - lastTick < 250)
                {
                    return;
                }
                _lastProgressToastTicks[tag] = now;
                var status = info.ViaBluetooth
                    ? "蓝牙传输中（大文件建议连同一 Wi-Fi）"
                    : (info.Direction == TransferDirection.Send ? "局域网发送中..." : "局域网接收中...");
                var (valStr, displayStr, pct) = FormatProgressValues(info);
                UpdateTrayTransferTooltip(info.Direction, pct);
                TryUpdateProgressToast(tag, fileLabel, valStr, displayStr, status);
                break;
            }
            case TransferStage.Completed:
            {
                _lastProgressToastTicks.Remove(tag);
                RestoreTrayTooltip();
                var title = info.Direction == TransferDirection.Send
                    ? (info.ViaBluetooth ? "蓝牙发送完成" : "文件发送完成")
                    : "文件接收完成";
                var text = info.Message ?? (info.TotalFiles == 1
                    ? $"已完成「{info.FileName}」"
                    : $"已完成 {info.TotalFiles} 个文件");
                ShowBalloon(title, text, toastTag: tag, toastGroup: TransferToastGroup);
                break;
            }
            case TransferStage.Failed:
            {
                _lastProgressToastTicks.Remove(tag);
                RestoreTrayTooltip();
                var title = info.Direction == TransferDirection.Send ? "文件发送失败" : "文件接收失败";
                ShowBalloon(
                    title,
                    info.Message ?? "连接中断，文件传输未完成",
                    ToolTipIcon.Warning,
                    toastTag: tag,
                    toastGroup: TransferToastGroup);
                break;
            }
        }
    }

    private static (string Value, string Display, int? Percent) FormatProgressValues(TransferProgressInfo info)
    {
        var speedPart = FormatSpeed(info.BytesPerSecond);
        if (info.TotalBytes > 0)
        {
            var ratio = Math.Clamp((double)info.TransferredBytes / info.TotalBytes, 0.0, 1.0);
            var pct = (int)Math.Round(ratio * 100);
            var valueStr = ratio.ToString("0.00", CultureInfo.InvariantCulture);
            var display = string.IsNullOrEmpty(speedPart) ? $"{pct}%" : $"{pct}% · {speedPart}";
            return (valueStr, display, pct);
        }

        var sizePart = FormatBytes(info.TransferredBytes);
        var indDisplay = string.IsNullOrEmpty(speedPart) ? sizePart : $"{sizePart} · {speedPart}";
        return ("indeterminate", indDisplay, null);
    }

    private static string FormatSpeed(double bytesPerSecond)
    {
        if (bytesPerSecond <= 0) return string.Empty;
        if (bytesPerSecond >= 1024 * 1024) return $"{bytesPerSecond / (1024 * 1024):0.1} MB/s";
        if (bytesPerSecond >= 1024) return $"{bytesPerSecond / 1024:0.0} KB/s";
        return $"{bytesPerSecond:0} B/s";
    }

    private static string FormatBytes(long bytes)
    {
        if (bytes >= 1024L * 1024 * 1024) return $"{bytes / (1024.0 * 1024 * 1024):0.2} GB";
        if (bytes >= 1024L * 1024) return $"{bytes / (1024.0 * 1024):0.1} MB";
        if (bytes >= 1024L) return $"{bytes / 1024.0:0.0} KB";
        return $"{bytes} B";
    }

    private void UpdateTrayTransferTooltip(TransferDirection direction, int? percent)
    {
        var action = direction == TransferDirection.Send ? "发送中" : "接收中";
        var text = percent.HasValue ? $"ClipBridge - {action} {percent.Value}%" : $"ClipBridge - {action}";
        _trayIcon.Text = text[..Math.Min(63, text.Length)];
    }

    private void RestoreTrayTooltip()
    {
        var text = $"ClipBridge - {_coordinator.CurrentStatusText}";
        _trayIcon.Text = text[..Math.Min(63, text.Length)];
    }

    private void ShowBalloon(
        string title,
        string text,
        ToolTipIcon icon = ToolTipIcon.None,
        string? toastTag = null,
        string? toastGroup = null)
    {
        var displayTitle = icon is ToolTipIcon.Warning or ToolTipIcon.Error ? $"⚠ {title}" : title;
        if (TryShowNativeToast(displayTitle, text, toastTag, toastGroup))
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

    private static bool TryShowNativeToast(string title, string text, string? tag = null, string? group = null)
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
            if (!string.IsNullOrEmpty(tag)) toast.Tag = tag;
            if (!string.IsNullOrEmpty(group)) toast.Group = group;
            ToastNotificationManager.CreateToastNotifier(ToastAppId).Show(toast);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private void TryShowProgressToast(
        string tag,
        string headerTitle,
        string progressTitle,
        string progressValue,
        string progressValueString,
        string progressStatus)
    {
        try
        {
            var safeHeader = SecurityElement.Escape(headerTitle) ?? string.Empty;
            var xml = new XmlDocument();
            xml.LoadXml(
                $"<toast><visual><binding template=\"ToastGeneric\"><text>{safeHeader}</text>" +
                "<progress title=\"{progressTitle}\" value=\"{progressValue}\" valueStringOverride=\"{progressValueString}\" status=\"{progressStatus}\" />" +
                "</binding></visual><audio silent=\"true\" /></toast>");
            var data = new NotificationData
            {
                SequenceNumber = ++_progressSeq
            };
            data.Values["progressTitle"] = progressTitle;
            data.Values["progressValue"] = progressValue;
            data.Values["progressValueString"] = progressValueString;
            data.Values["progressStatus"] = progressStatus;

            var toast = new ToastNotification(xml)
            {
                Tag = tag,
                Group = TransferToastGroup,
                Data = data,
                SuppressPopup = false
            };
            ToastNotificationManager.CreateToastNotifier(ToastAppId).Show(toast);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.TryShowProgressToast", ex);
        }
    }

    private void TryUpdateProgressToast(
        string tag,
        string progressTitle,
        string progressValue,
        string progressValueString,
        string progressStatus)
    {
        try
        {
            var data = new NotificationData
            {
                SequenceNumber = ++_progressSeq
            };
            data.Values["progressTitle"] = progressTitle;
            data.Values["progressValue"] = progressValue;
            data.Values["progressValueString"] = progressValueString;
            data.Values["progressStatus"] = progressStatus;

            ToastNotificationManager.CreateToastNotifier(ToastAppId)
                .Update(data, tag, TransferToastGroup);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TrayApplicationContext.TryUpdateProgressToast", ex);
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
