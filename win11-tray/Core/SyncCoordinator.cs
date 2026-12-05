using ClipBridge.Win.Clipboard;
using ClipBridge.Win.Protocol;
using ClipBridge.Win.Transport;

namespace ClipBridge.Win.Core;

public enum TransferDirection
{
    Send,
    Receive
}

public enum TransferStage
{
    Started,
    InProgress,
    Completed,
    Failed
}

public sealed record TransferProgressInfo(
    string TransferKey,
    TransferDirection Direction,
    bool ViaBluetooth,
    TransferStage Stage,
    string FileName,
    int FileIndex,
    int TotalFiles,
    long TransferredBytes,
    long TotalBytes,
    double BytesPerSecond = 0,
    string? Message = null);

public sealed record TransferResult(bool Success, string? ErrorReason = null, bool ViaBluetooth = false);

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
    public event Action<TransferProgressInfo>? TransferProgress;

    public SyncCoordinator(AppConfig config)
    {
        Token = config.Token;
        _uiContext = SynchronizationContext.Current ?? new SynchronizationContext();
        _clipboard = new WinClipboardMonitor();
        _lan = new LanWebSocketServer(config.Token, () => config.SaveDirectory);
        _bt = new BluetoothSppServer(config.Token, () => config.SaveDirectory);

        _clipboard.LocalClipboardChanged += OnLocalClipboardChanged;
        _lan.FrameReceived += OnRemoteFrameReceived;
        _lan.FilesReceived += OnRemoteFilesReceived;
        _lan.TransferProgress += OnTransferProgress;
        _bt.FrameReceived += OnRemoteFrameReceived;
        _bt.FilesReceived += OnRemoteFilesReceived;
        _bt.TransferProgress += OnTransferProgress;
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

    private void OnTransferProgress(TransferProgressInfo info)
    {
        _uiContext.Post(_ => TransferProgress?.Invoke(info), null);
    }

    public bool IsLanConnected => _lan.IsConnected;
    public bool IsBluetoothConnected => _bt.IsConnected;
    public bool IsAnyConnected => _lan.IsConnected || _bt.IsConnected;

    public async Task<TransferResult> SendFilesToPhoneAsync(IReadOnlyList<string> filePaths)
    {
        if (filePaths.Count == 0)
        {
            return new TransferResult(false, "未选择任何文件");
        }

        var validFiles = filePaths.Where(p => !string.IsNullOrWhiteSpace(p) && File.Exists(p)).ToList();
        if (validFiles.Count == 0)
        {
            var hasDir = filePaths.Any(Directory.Exists);
            return new TransferResult(false, hasDir ? "暂不支持直接发送文件夹，请选择具体文件" : "文件不存在或无权读取");
        }

        if (_lan.IsConnected)
        {
            var ok = await _lan.OfferFilesToPhoneAsync(validFiles);
            return ok
                ? new TransferResult(true, ViaBluetooth: false)
                : new TransferResult(false, "局域网连接已断开，未能通知手机端接收", ViaBluetooth: false);
        }

        if (_bt.IsConnected)
        {
            var ok = await _bt.SendFilesAsync(validFiles);
            return ok
                ? new TransferResult(true, ViaBluetooth: true)
                : new TransferResult(false, "蓝牙连接中断或读取文件失败，传输未完成", ViaBluetooth: true);
        }

        return new TransferResult(false, "未连接到 OPPO Find X8（局域网与蓝牙均未连接）");
    }

    public async Task<TransferResult> SendTextToPhoneAsync(string text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return new TransferResult(false, "分享的文本内容为空");
        }
        if (!_lan.IsConnected && !_bt.IsConnected)
        {
            return new TransferResult(false, "未连接到 OPPO Find X8（局域网与蓝牙均未连接）");
        }

        var frame = ClipFrame.CreateText(text);
        if (_lan.IsConnected && await _lan.SendAsync(frame))
        {
            return new TransferResult(true, ViaBluetooth: false);
        }
        if (_bt.IsConnected && await _bt.SendTextAsync(frame))
        {
            return new TransferResult(true, ViaBluetooth: true);
        }
        return new TransferResult(false, "发送通道异常，文本未能送达手机");
    }

    public string CurrentStatusText
    {
        get
        {
            if (IsPaused) return "已暂停";
            if (_lan.IsConnected) return "局域网已连接";
            if (_bt.IsConnected) return "蓝牙已连接";
            return "待连接";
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
