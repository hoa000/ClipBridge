using ClipBridge.Win.Clipboard;
using ClipBridge.Win.Protocol;
using ClipBridge.Win.Transport;

namespace ClipBridge.Win.Core;

public sealed class SyncCoordinator : IDisposable
{
    private readonly SynchronizationContext _uiContext;
    private readonly WinClipboardMonitor _clipboard;
    private readonly LanWebSocketServer _lan;
    private readonly BluetoothSppServer _bt;

    public bool IsPaused { get; set; }
    public string Token { get; }
    public event Action<string>? StatusChanged;
    public event Action<IReadOnlyList<string>>? FilesReceived;

    public SyncCoordinator(AppConfig config)
    {
        Token = config.Token;
        _uiContext = SynchronizationContext.Current ?? new SynchronizationContext();
        _clipboard = new WinClipboardMonitor();
        _lan = new LanWebSocketServer(config.Token, () => config.SaveDirectory);
        _bt = new BluetoothSppServer(config.Token);

        _clipboard.LocalClipboardChanged += OnLocalClipboardChanged;
        _lan.FrameReceived += OnRemoteFrameReceived;
        _lan.FilesReceived += OnRemoteFilesReceived;
        _bt.FrameReceived += OnRemoteFrameReceived;
        _lan.ConnectionStateChanged += _ => NotifyStatus();
        _bt.ConnectionStateChanged += _ => NotifyStatus();
    }

    public void Start()
    {
        _lan.Start();
        _ = _bt.StartAsync();
        NotifyStatus();
    }

    private void OnLocalClipboardChanged(ClipFrame frame)
    {
        if (IsPaused) return;

        _ = Task.Run(async () =>
        {
            // Wi-Fi 局域网优先（支持文本 + 10MB 图片）
            if (_lan.IsConnected && await _lan.SendAsync(frame)) return;

            // 蓝牙兜底（仅纯文本）
            if (_bt.IsConnected && frame.Type == FrameType.Text)
            {
                await _bt.SendTextAsync(frame);
            }
        });
    }

    private void OnRemoteFrameReceived(ClipFrame frame)
    {
        if (IsPaused) return;
        _uiContext.Post(_ => _clipboard.ApplyRemoteFrame(frame), null);
    }

    private void OnRemoteFilesReceived(IReadOnlyList<string> filePaths)
    {
        if (filePaths.Count == 0) return;
        _uiContext.Post(_ =>
        {
            _clipboard.ApplyReceivedFiles(filePaths);
            FilesReceived?.Invoke(filePaths);
        }, null);
    }

    public bool IsLanConnected => _lan.IsConnected;

    public async Task<bool> SendFilesToPhoneAsync(IReadOnlyList<string> filePaths)
    {
        return await _lan.OfferFilesToPhoneAsync(filePaths);
    }

    public async Task<bool> SendTextToPhoneAsync(string text)
    {
        if (string.IsNullOrEmpty(text)) return false;
        var frame = ClipFrame.CreateText(text);
        if (_lan.IsConnected && await _lan.SendAsync(frame)) return true;
        if (_bt.IsConnected && await _bt.SendTextAsync(frame)) return true;
        return false;
    }

    public string CurrentStatusText
    {
        get
        {
            if (IsPaused) return "已暂停同步";
            if (_lan.IsConnected) return "Wi-Fi 已连接（文本 + 10MB 图片）";
            if (_bt.IsConnected) return "蓝牙兜底已连接（纯文本）";
            return "等待 Find X8 连接...";
        }
    }

    private void NotifyStatus()
    {
        _uiContext.Post(_ => StatusChanged?.Invoke(CurrentStatusText), null);
    }

    public void Dispose()
    {
        _clipboard.Dispose();
        _lan.Dispose();
        _bt.Dispose();
    }
}
