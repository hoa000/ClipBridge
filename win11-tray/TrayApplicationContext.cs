using System.Diagnostics;
using System.Drawing;
using ClipBridge.Win.Core;
using ClipBridge.Win.Transport;
using Microsoft.Win32;

namespace ClipBridge.Win;

public sealed class TrayApplicationContext : ApplicationContext
{
    private const string RunRegPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string AppRegName = "ClipBridgeWin";
    private const string ContextMenuKeyPath = @"Software\Classes\*\shell\ClipBridgeSendToPhone";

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

        _statusItem = new ToolStripMenuItem("状态：初始化中...") { Enabled = false };
        var ips = string.Join(", ", LanWebSocketServer.GetLocalIPv4Addresses());
        var infoItem = new ToolStripMenuItem($"配对码：{_config.Token}（点击复制）", null, (_, _) =>
        {
            System.Windows.Forms.Clipboard.SetText(_config.Token);
            ShowBalloon("配对码已复制", $"本机 IP：{ips}\n端口：{LanWebSocketServer.WsPort}");
        });

        var sendFilesItem = new ToolStripMenuItem("发送文件到 OPPO Find X8...", null, ChooseAndSendFiles);
        var openFolderItem = new ToolStripMenuItem("打开文件保存目录", null, OpenSaveDirectory);
        var setFolderItem = new ToolStripMenuItem("设置文件保存目录...", null, ChooseSaveDirectory);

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

        _ipcServer.FilesRequested += files => _ = HandleOutgoingFilesAsync(files);
        _ipcServer.TextRequested += text => _ = HandleOutgoingTextAsync(text);

        EnsureExplorerContextMenu();
        _coordinator.Start();
        _ipcServer.Start();
        ShowBalloon("ClipBridge 已启动", $"配对码：{_config.Token}\n局域网 IP：{ips}");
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

        if (!_coordinator.IsLanConnected)
        {
            ShowBalloon("发送失败", "文件传输需与 OPPO Find X8 连接同一 Wi-Fi");
            return;
        }

        var ok = await _coordinator.SendFilesToPhoneAsync(files);
        if (ok)
        {
            var tip = files.Count == 1
                ? $"正在发送「{Path.GetFileName(files[0])}」到 OPPO Find X8"
                : $"正在发送 {files.Count} 个文件到 OPPO Find X8";
            ShowBalloon("已发起文件传输", tip);
        }
        else
        {
            ShowBalloon("发送失败", "未能通知手机端，请确认局域网连接正常");
        }
    }

    private async Task HandleOutgoingTextAsync(string text)
    {
        var ok = await _coordinator.SendTextToPhoneAsync(text);
        if (ok)
        {
            var preview = text.Replace("\r", "").Replace("\n", " ");
            if (preview.Length > 30) preview = preview[..30] + "...";
            ShowBalloon("已发送到 OPPO Find X8", preview);
        }
        else
        {
            ShowBalloon("发送失败", "未连接到 OPPO Find X8");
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

    private void ShowBalloon(string title, string text)
    {
        _trayIcon.BalloonTipTitle = title;
        _trayIcon.BalloonTipText = text;
        _trayIcon.ShowBalloonTip(3000);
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
