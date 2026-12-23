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
    Paused,
    Completed,
    Cancelled,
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
    string? Message = null,
    string? TransferId = null,
    string? LocalPath = null,
    string? PartPath = null);

public sealed record TransferResult(bool Success, string? ErrorReason = null, bool ViaBluetooth = false);

public sealed class SyncCoordinator : IDisposable
{
    private static readonly TimeSpan DedupWindow = TimeSpan.FromSeconds(5);

    private readonly AppConfig _config;
    private readonly SynchronizationContext _uiContext;
    private readonly WinClipboardMonitor _clipboard;
    private readonly UsbAdbReverseManager _usb;
    private readonly LanWebSocketServer _lan;
    private readonly CloudRelayClient _cloud;
    private readonly BluetoothSppServer _bt;
    private readonly TransferManager _transferManager = new();
    private readonly object _dedupLock = new();
    private readonly Dictionary<string, DateTime> _recentRemoteHashes = new(StringComparer.Ordinal);

    public bool IsPaused { get; set; }
    public string Token => _config.Token;
    public string UsbStatusText => _usb.StatusText;
    public TransferManager Transfers => _transferManager;

    public event Action<string>? StatusChanged;
    public event Action<string>? UsbStatusChanged;
    public event Action<string>? ChannelNotice;
    public event Action<IReadOnlyList<string>>? FilesReceived;
    public event Action<TransferProgressInfo>? TransferProgress;

    public SyncCoordinator(AppConfig config)
    {
        _config = config;
        _uiContext = SynchronizationContext.Current ?? new SynchronizationContext();
        _clipboard = new WinClipboardMonitor();
        _usb = new UsbAdbReverseManager(() => _config.AdbPath);
        _lan = new LanWebSocketServer(_config.Token, () => _config.SaveDirectory);
        _cloud = new CloudRelayClient(_config.RelayUrl, _config.Token, _config.RelayPassphrase);
        _bt = new BluetoothSppServer(_config.Token, () => _config.SaveDirectory);

        _clipboard.LocalClipboardChanged += OnLocalClipboardChanged;

        _lan.FrameReceived += OnRemoteFrameReceived;
        _lan.FilesReceived += OnRemoteFilesReceived;
        _lan.TransferProgress += OnTransferProgress;
        _lan.ConnectionStateChanged += _ =>
        {
            ReconcileCloudRelayState();
            NotifyStatus();
        };

        _cloud.FrameReceived += OnRemoteFrameReceived;
        _cloud.ConnectionStateChanged += _ => NotifyStatus();

        _bt.FrameReceived += OnRemoteFrameReceived;
        _bt.FilesReceived += OnRemoteFilesReceived;
        _bt.TransferProgress += OnTransferProgress;
        _bt.ConnectionStateChanged += _ => NotifyStatus();

        _usb.StatusChanged += text => _uiContext.Post(_ => UsbStatusChanged?.Invoke(text), null);
    }

    public void Start()
    {
        _usb.Start();
        _lan.Start();
        ReconcileCloudRelayState();
        _ = _bt.StartAsync();
        NotifyStatus();
    }

    public void RefreshUsbTunnel()
    {
        _usb.RequestRefresh();
    }

    public void UpdateRelayConfig(bool enabled, string relayUrl, string relayPassphrase)
    {
        var cleanUrl = string.IsNullOrWhiteSpace(relayUrl) ? AppConfig.DefaultRelayUrl : relayUrl.Trim();
        var cleanPass = (relayPassphrase ?? string.Empty).Trim();

        _config.RelayEnabled = enabled;
        _config.RelayUrl = cleanUrl;
        _config.RelayPassphrase = cleanPass;
        _config.Save();

        _cloud.UpdateConfig(cleanUrl, _config.Token, cleanPass);
        ReconcileCloudRelayState();
        NotifyStatus();
    }

    /// <summary>
    /// 仅在启用云端中转且无高优先级（USB/Wi-Fi/组网）直连会话时开启云端中转，高优先级连上即断开以省流。
    /// </summary>
    private void ReconcileCloudRelayState()
    {
        var shouldRunCloud = _config.RelayEnabled && !_lan.IsConnected;
        _cloud.SetActive(shouldRunCloud);
    }

    private void OnLocalClipboardChanged(ClipFrame frame)
    {
        if (IsPaused) return;

        _ = Task.Run(async () =>
        {
            // 严格单主通道发送：仅向当前最高优先级已连接通道发送一次，绝不广播
            switch (ActiveChannel)
            {
                case ChannelKind.Usb:
                case ChannelKind.Lan:
                case ChannelKind.Mesh:
                    await _lan.SendAsync(frame);
                    break;

                case ChannelKind.CloudRelay:
                    if (frame.Payload.Length > _cloud.MaxPayloadBytes)
                    {
                        NotifyChannelNotice(_cloud.LimitNoticeText);
                        return;
                    }
                    await _cloud.SendFrameAsync(frame);
                    break;

                case ChannelKind.Bluetooth:
                    if (frame.Type == FrameType.Text)
                    {
                        await _bt.SendTextAsync(frame);
                    }
                    break;
            }
        });
    }

    private void OnRemoteFrameReceived(ClipFrame frame)
    {
        if (frame.Type == FrameType.FilePause)
        {
            var id = ExtractTransferControlId(frame.Payload);
            if (!string.IsNullOrEmpty(id))
            {
                _lan.PauseTransfer(id, sendRemoteControl: false);
                var existing = _transferManager.GetById(id);
                if (existing != null && existing.Status == TransferTaskStatus.Active)
                {
                    _transferManager.UpdateProgress(existing.TransferId, existing.TransferredBytes, existing.TotalBytes, 0, TransferTaskStatus.Paused, "对端已暂停传输", forcePersist: true);
                }
            }
            return;
        }
        if (frame.Type == FrameType.FileAbort)
        {
            var id = ExtractTransferControlId(frame.Payload);
            if (!string.IsNullOrEmpty(id))
            {
                _lan.CancelTransfer(id, sendRemoteControl: false);
                var existing = _transferManager.GetById(id);
                if (existing != null)
                {
                    DeletePartIfPresent(existing.PartPath);
                    _transferManager.UpdateProgress(existing.TransferId, existing.TransferredBytes, existing.TotalBytes, 0, TransferTaskStatus.Cancelled, "对端已取消传输", forcePersist: true);
                }
            }
            return;
        }

        if (IsPaused) return;
        if (frame.Type is FrameType.Text or FrameType.Image && IsDuplicateRemoteFrame(frame.HashHex))
        {
            return;
        }
        _uiContext.Post(_ => _clipboard.ApplyRemoteFrame(frame), null);
    }

    private static string ExtractTransferControlId(byte[] payload)
    {
        if (payload.Length == 0) return string.Empty;
        var text = System.Text.Encoding.UTF8.GetString(payload).Trim();
        if (text.StartsWith('{'))
        {
            try
            {
                using var doc = System.Text.Json.JsonDocument.Parse(text);
                if (doc.RootElement.TryGetProperty("transferId", out var tid) && !string.IsNullOrWhiteSpace(tid.GetString()))
                    return tid.GetString()!;
                if (doc.RootElement.TryGetProperty("batchId", out var bid) && !string.IsNullOrWhiteSpace(bid.GetString()))
                    return bid.GetString()!;
            }
            catch { }
        }
        return text;
    }

    private static void DeletePartIfPresent(string? partPath)
    {
        if (string.IsNullOrWhiteSpace(partPath)) return;
        try { if (File.Exists(partPath)) File.Delete(partPath); } catch { }
    }

    private bool IsDuplicateRemoteFrame(string hashHex)
    {
        var now = DateTime.UtcNow;
        lock (_dedupLock)
        {
            var expired = _recentRemoteHashes
                .Where(kv => now - kv.Value >= DedupWindow)
                .Select(kv => kv.Key)
                .ToList();
            foreach (var key in expired)
            {
                _recentRemoteHashes.Remove(key);
            }

            if (_recentRemoteHashes.TryGetValue(hashHex, out var lastSeen) && now - lastSeen < DedupWindow)
            {
                return true;
            }

            _recentRemoteHashes[hashHex] = now;
            return false;
        }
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
        var effectiveId = !string.IsNullOrWhiteSpace(info.TransferId) ? info.TransferId : info.TransferKey;
        var status = info.Stage switch
        {
            TransferStage.Started or TransferStage.InProgress => TransferTaskStatus.Active,
            TransferStage.Paused => TransferTaskStatus.Paused,
            TransferStage.Completed => TransferTaskStatus.Completed,
            TransferStage.Cancelled => TransferTaskStatus.Cancelled,
            _ => TransferTaskStatus.Failed
        };
        var channelLabel = info.ViaBluetooth ? "蓝牙" : CurrentDirectChannelLabel;
        _transferManager.Upsert(new TransferTaskItem
        {
            TransferId = effectiveId,
            BatchId = info.TransferKey,
            Direction = info.Direction,
            ViaBluetooth = info.ViaBluetooth,
            ChannelLabel = channelLabel,
            FileName = info.FileName,
            LocalPath = info.LocalPath,
            PartPath = info.PartPath,
            FileIndex = info.FileIndex,
            TotalFiles = info.TotalFiles,
            TransferredBytes = info.TransferredBytes,
            TotalBytes = info.TotalBytes,
            BytesPerSecond = info.BytesPerSecond,
            Status = status,
            Message = info.Message
        }, forcePersist: status != TransferTaskStatus.Active);

        _uiContext.Post(_ => TransferProgress?.Invoke(info), null);
    }

    public void PauseTransfer(string transferOrBatchId)
    {
        var item = _transferManager.GetById(transferOrBatchId);
        if (item == null) return;
        _lan.PauseTransfer(item.TransferId, sendRemoteControl: !item.ViaBluetooth);
        _bt.PauseTransfer(item.TransferId, sendRemoteControl: item.ViaBluetooth);
        _transferManager.UpdateProgress(
            item.TransferId,
            item.TransferredBytes,
            item.TotalBytes,
            0,
            TransferTaskStatus.Paused,
            "已暂停，可随时点击继续",
            forcePersist: true);
    }

    public void CancelTransfer(string transferOrBatchId)
    {
        var item = _transferManager.GetById(transferOrBatchId);
        if (item == null) return;
        _lan.CancelTransfer(item.TransferId, sendRemoteControl: !item.ViaBluetooth);
        _bt.CancelTransfer(item.TransferId, sendRemoteControl: item.ViaBluetooth);
        DeletePartIfPresent(item.PartPath);
        _transferManager.UpdateProgress(
            item.TransferId,
            item.TransferredBytes,
            item.TotalBytes,
            0,
            TransferTaskStatus.Cancelled,
            "已取消传输，临时文件已清理",
            forcePersist: true);
    }

    public async Task<TransferResult> ResumeTransferAsync(string transferOrBatchId)
    {
        var item = _transferManager.GetById(transferOrBatchId);
        if (item == null) return new TransferResult(false, "未找到该传输任务");

        if (item.Direction == TransferDirection.Receive)
        {
            if (IsAnyConnected)
            {
                // 通知手机端重新发起/续传同一任务（简化：提示对端继续）
                return new TransferResult(false, "接收任务断点已保留，请在手机端点击「继续」自动续传", item.ViaBluetooth);
            }
            return new TransferResult(false, "当前未连接到手机，连接后可在手机端点击继续", item.ViaBluetooth);
        }

        if (string.IsNullOrWhiteSpace(item.LocalPath) || !File.Exists(item.LocalPath))
        {
            return new TransferResult(false, "源文件路径不存在或已被移动，无法续传");
        }

        if (_lan.IsConnected)
        {
            var resumed = await _lan.OfferFilesToPhoneAsync(new[] { item.LocalPath }, item.BatchId);
            return resumed
                ? new TransferResult(true, ViaBluetooth: false)
                : new TransferResult(false, "直连通道已断开，无法继续发送", ViaBluetooth: false);
        }

        if (_bt.IsConnected)
        {
            var resumed = await _bt.SendFilesAsync(new[] { item.LocalPath }, item.BatchId, new[] { item.TransferId });
            return resumed
                ? new TransferResult(true, ViaBluetooth: true)
                : new TransferResult(false, "蓝牙发送中断，断点已保留", ViaBluetooth: true);
        }

        return new TransferResult(false, "未连接到 OPPO Find X8（USB / Wi-Fi / 蓝牙均未连接）");
    }

    public ChannelKind ActiveChannel
    {
        get
        {
            if (_lan.IsConnected) return _lan.ActiveChannel;
            if (_cloud.IsConnected) return ChannelKind.CloudRelay;
            if (_bt.IsConnected) return ChannelKind.Bluetooth;
            return ChannelKind.None;
        }
    }

    public bool IsLanConnected => _lan.IsConnected;
    public bool IsCloudConnected => _cloud.IsConnected;
    public bool IsBluetoothConnected => _bt.IsConnected;
    public bool IsAnyConnected => ActiveChannel != ChannelKind.None;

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
                : new TransferResult(false, "直连通道已断开，未能通知手机端接收", ViaBluetooth: false);
        }

        if (_bt.IsConnected)
        {
            var ok = await _bt.SendFilesAsync(validFiles);
            return ok
                ? new TransferResult(true, ViaBluetooth: true)
                : new TransferResult(false, "蓝牙连接中断或读取文件失败，传输未完成", ViaBluetooth: true);
        }

        if (_cloud.IsConnected)
        {
            return new TransferResult(false, _cloud.LimitNoticeText, ViaBluetooth: false);
        }

        return new TransferResult(false, "未连接到 OPPO Find X8（USB / Wi-Fi / 组网 / 蓝牙均未连接）");
    }

    public async Task<TransferResult> SendTextToPhoneAsync(string text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return new TransferResult(false, "分享的文本内容为空");
        }
        if (!IsAnyConnected)
        {
            return new TransferResult(false, "未连接到 OPPO Find X8（所有通道均未连接）");
        }

        var frame = ClipFrame.CreateText(text);
        switch (ActiveChannel)
        {
            case ChannelKind.Usb:
            case ChannelKind.Lan:
            case ChannelKind.Mesh:
                if (await _lan.SendAsync(frame))
                {
                    return new TransferResult(true, ViaBluetooth: false);
                }
                break;

            case ChannelKind.CloudRelay:
                if (frame.Payload.Length > _cloud.MaxPayloadBytes)
                {
                    return new TransferResult(false, _cloud.LimitNoticeText, ViaBluetooth: false);
                }
                if (await _cloud.SendFrameAsync(frame))
                {
                    return new TransferResult(true, ViaBluetooth: false);
                }
                break;

            case ChannelKind.Bluetooth:
                if (await _bt.SendTextAsync(frame))
                {
                    return new TransferResult(true, ViaBluetooth: true);
                }
                break;
        }
        return new TransferResult(false, "发送通道异常，文本未能送达手机");
    }

    public string CurrentStatusText
    {
        get
        {
            if (IsPaused) return "已暂停";
            return ActiveChannel switch
            {
                ChannelKind.Usb => "USB 有线已连接",
                ChannelKind.Lan => "Wi-Fi 已连接",
                ChannelKind.WifiDirect => "Wi-Fi Direct 已连接",
                ChannelKind.Mesh => "虚拟组网已连接",
                ChannelKind.CloudRelay => "云端中转已连接",
                ChannelKind.Bluetooth => "蓝牙兜底已连接",
                _ => "待连接"
            };
        }
    }

    public string CurrentDirectChannelLabel => _lan.ActiveChannel switch
    {
        ChannelKind.Usb => "USB 有线",
        ChannelKind.Mesh => "虚拟组网",
        ChannelKind.Lan => "Wi-Fi",
        _ => "直连"
    };

    private void NotifyStatus()
    {
        _uiContext.Post(_ => StatusChanged?.Invoke(CurrentStatusText), null);
    }

    private void NotifyChannelNotice(string message)
    {
        _uiContext.Post(_ => ChannelNotice?.Invoke(message), null);
    }

    public void Dispose()
    {
        _clipboard.Dispose();
        _usb.Dispose();
        _lan.Dispose();
        _cloud.Dispose();
        _bt.Dispose();
    }
}
