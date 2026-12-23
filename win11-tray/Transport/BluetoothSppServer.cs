using System.Diagnostics;
using System.Text;
using System.Text.Json;
using ClipBridge.Win.Core;
using ClipBridge.Win.Protocol;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;

namespace ClipBridge.Win.Transport;

public sealed class BluetoothSppServer : IDisposable
{
    public static readonly Guid ServiceUuid = Guid.Parse("8f3c6b20-9a14-4d2e-8b71-5c9e1a3f7d02");

    private readonly string _token;
    private readonly Func<string> _getSaveDirectory;
    private readonly CancellationTokenSource _cts = new();
    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;
    private StreamSocket? _activeSocket;
    private Stream? _writeStream;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly SemaphoreSlim _fileSendLock = new(1, 1);
    private readonly object _btControlLock = new();
    private CancellationTokenSource? _activeSendCts;
    private string? _activeSendTransferId;
    private string? _activeSendBatchId;
    private volatile bool _sendPauseRequested;
    private volatile bool _sendCancelRequested;
    private IncomingBtFile? _activeIncomingFile;
    private readonly object _resumeWaitLock = new();
    private readonly Dictionary<string, TaskCompletionSource<long>> _pendingResumeQueries = new(StringComparer.Ordinal);

    public bool IsConnected => _activeSocket != null;
    public event Action<bool>? ConnectionStateChanged;
    public event Action<ClipFrame>? FrameReceived;
    public event Action<IReadOnlyList<string>>? FilesReceived;
    public event Action<TransferProgressInfo>? TransferProgress;

    public BluetoothSppServer(string token, Func<string>? getSaveDirectory = null)
    {
        _token = token;
        _getSaveDirectory = getSaveDirectory ?? AppConfig.GetDefaultSaveDirectory;
    }

    public async Task StartAsync()
    {
        try
        {
            _provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(ServiceUuid));
            _listener = new StreamSocketListener();
            _listener.ConnectionReceived += OnConnectionReceived;
            await _listener.BindServiceNameAsync(
                _provider.ServiceId.AsString(),
                SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
            _provider.StartAdvertising(_listener, true);
        }
        catch (Exception ex)
        {
            // 若电脑未开启蓝牙适配器，记录日志并跳过蓝牙服务，不影响局域网模式
            AppLogger.LogError("BluetoothSppServer.StartAsync", ex);
        }
    }

    private async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        var socket = args.Socket;
        var authed = false;
        IncomingBtFile? activeFile = null;
        string? currentBatchId = null;
        long batchCompletedBytes = 0;
        long batchTotalBytes = -1;
        Stopwatch? batchClock = null;
        long lastProgressEmitTick = 0;
        var batchCompletedPaths = new List<string>();

        try
        {
            using var readStream = socket.InputStream.AsStreamForRead();
            using var writeStream = socket.OutputStream.AsStreamForWrite();

            while (!_cts.IsCancellationRequested)
            {
                var frame = await ClipFrame.ReadFromStreamAsync(readStream, _cts.Token);
                if (frame == null) break;

                if (!authed)
                {
                    if (frame.Type == FrameType.Auth &&
                        Encoding.UTF8.GetString(frame.Payload) == _token)
                    {
                        authed = true;
                        _activeSocket = socket;
                        _writeStream = writeStream;
                        ConnectionStateChanged?.Invoke(true);
                    }
                    else
                    {
                        break;
                    }
                    continue;
                }

                switch (frame.Type)
                {
                    case FrameType.Text:
                        FrameReceived?.Invoke(frame);
                        break;

                    case FrameType.FileResumeQuery:
                        try
                        {
                            using var doc = JsonDocument.Parse(frame.Payload);
                            var qTid = doc.RootElement.TryGetProperty("transferId", out var qtEl) ? qtEl.GetString() ?? "" : "";
                            var saveDir = _getSaveDirectory();
                            if (string.IsNullOrWhiteSpace(saveDir)) saveDir = AppConfig.GetDefaultSaveDirectory();
                            long existingOffset = 0;
                            if (!string.IsNullOrWhiteSpace(qTid))
                            {
                                var partPath = TransferManager.GetPartFilePath(saveDir, qTid);
                                if (File.Exists(partPath))
                                {
                                    existingOffset = new FileInfo(partPath).Length;
                                }
                            }
                            var respJson = JsonSerializer.Serialize(new { transferId = qTid, offset = existingOffset });
                            await SendFrameAsync(ClipFrame.CreateFileResumeOffset(respJson), _cts.Token);
                        }
                        catch (Exception ex)
                        {
                            AppLogger.LogError("BluetoothSppServer.FileResumeQuery", ex);
                        }
                        break;

                    case FrameType.FileResumeOffset:
                        try
                        {
                            using var doc = JsonDocument.Parse(frame.Payload);
                            var rTid = doc.RootElement.TryGetProperty("transferId", out var rtEl) ? rtEl.GetString() ?? "" : "";
                            var rOff = doc.RootElement.TryGetProperty("offset", out var roEl) && roEl.TryGetInt64(out var parsedOff) ? parsedOff : 0L;
                            TaskCompletionSource<long>? tcs = null;
                            lock (_resumeWaitLock)
                            {
                                if (_pendingResumeQueries.TryGetValue(rTid, out tcs))
                                {
                                    _pendingResumeQueries.Remove(rTid);
                                }
                            }
                            tcs?.TrySetResult(Math.Max(0L, rOff));
                        }
                        catch (Exception ex)
                        {
                            AppLogger.LogError("BluetoothSppServer.FileResumeOffset", ex);
                        }
                        break;

                    case FrameType.FileStart:
                        CleanupIncomingFile(ref activeFile, deletePart: false);
                        try
                        {
                            var meta = ParseFileStartMeta(frame.Payload);
                            if (meta == null) break;

                            var saveDir = _getSaveDirectory();
                            if (string.IsNullOrWhiteSpace(saveDir))
                            {
                                saveDir = AppConfig.GetDefaultSaveDirectory();
                            }
                            Directory.CreateDirectory(saveDir);

                            var sanitizedName = SanitizeFileName(meta.Name);
                            var effectiveTransferId = string.IsNullOrWhiteSpace(meta.TransferId)
                                ? $"{meta.BatchId}_{meta.BatchIndex}"
                                : TransferManager.SanitizeId(meta.TransferId);
                            var partPath = TransferManager.GetPartFilePath(saveDir, effectiveTransferId);
                            var canAppend = meta.ResumeOffset > 0 &&
                                            File.Exists(partPath) &&
                                            new FileInfo(partPath).Length == meta.ResumeOffset;
                            var startOffset = canAppend ? meta.ResumeOffset : 0L;
                            var fs = new FileStream(
                                partPath,
                                canAppend ? FileMode.Append : FileMode.Create,
                                FileAccess.Write,
                                FileShare.None,
                                ClipFrame.FileChunkBytes,
                                FileOptions.Asynchronous);

                            activeFile = new IncomingBtFile(
                                effectiveTransferId,
                                meta.BatchId,
                                meta.BatchIndex,
                                meta.BatchTotal,
                                sanitizedName,
                                meta.Size,
                                partPath,
                                saveDir,
                                fs,
                                startOffset);
                            _activeIncomingFile = activeFile;

                            var isNewBatch = !string.Equals(currentBatchId, meta.BatchId, StringComparison.Ordinal) || meta.BatchIndex == 0;
                            if (isNewBatch)
                            {
                                currentBatchId = meta.BatchId;
                                batchCompletedPaths.Clear();
                                batchCompletedBytes = 0;
                                batchTotalBytes = meta.BatchTotalBytes > 0
                                    ? meta.BatchTotalBytes
                                    : (meta.BatchTotal == 1 ? meta.Size : -1);
                                batchClock = Stopwatch.StartNew();
                                lastProgressEmitTick = 0;

                                TransferProgress?.Invoke(new TransferProgressInfo(
                                    TransferKey: meta.BatchId,
                                    Direction: TransferDirection.Receive,
                                    ViaBluetooth: true,
                                    Stage: TransferStage.Started,
                                    FileName: sanitizedName,
                                    FileIndex: meta.BatchIndex,
                                    TotalFiles: meta.BatchTotal,
                                    TransferredBytes: startOffset,
                                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : meta.Size,
                                    TransferId: effectiveTransferId,
                                    PartPath: partPath));
                            }
                            else if (meta.BatchTotalBytes > 0 && batchTotalBytes <= 0)
                            {
                                batchTotalBytes = meta.BatchTotalBytes;
                            }
                        }
                        catch (Exception ex)
                        {
                            AppLogger.LogError("BluetoothSppServer.FileStart", ex);
                            CleanupIncomingFile(ref activeFile, deletePart: false);
                        }
                        break;

                    case FrameType.FileChunk:
                        if (activeFile != null && frame.Payload.Length > 0)
                        {
                            try
                            {
                                await activeFile.Stream.WriteAsync(frame.Payload, _cts.Token);
                                activeFile.ReceivedBytes += frame.Payload.Length;

                                var nowTick = Environment.TickCount64;
                                if (nowTick - lastProgressEmitTick >= 150)
                                {
                                    lastProgressEmitTick = nowTick;
                                    var totalExpected = batchTotalBytes > 0 ? batchTotalBytes : activeFile.FileSize;
                                    var transferred = batchTotalBytes > 0
                                        ? batchCompletedBytes + activeFile.ReceivedBytes
                                        : activeFile.ReceivedBytes;
                                    var elapsed = batchClock?.Elapsed.TotalSeconds ?? 0;
                                    var speed = elapsed >= 0.2 ? (batchCompletedBytes + activeFile.ReceivedBytes) / elapsed : 0;

                                    TransferProgress?.Invoke(new TransferProgressInfo(
                                        TransferKey: activeFile.BatchId,
                                        Direction: TransferDirection.Receive,
                                        ViaBluetooth: true,
                                        Stage: TransferStage.InProgress,
                                        FileName: activeFile.FileName,
                                        FileIndex: activeFile.BatchIndex,
                                        TotalFiles: activeFile.BatchTotal,
                                        TransferredBytes: transferred,
                                        TotalBytes: totalExpected,
                                        BytesPerSecond: speed,
                                        TransferId: activeFile.TransferId,
                                        PartPath: activeFile.PartPath));
                                }
                            }
                            catch (Exception ex)
                            {
                                AppLogger.LogError("BluetoothSppServer.FileChunk", ex);
                                var failed = activeFile;
                                CleanupIncomingFile(ref activeFile, deletePart: false);
                                TransferProgress?.Invoke(new TransferProgressInfo(
                                    TransferKey: failed.BatchId,
                                    Direction: TransferDirection.Receive,
                                    ViaBluetooth: true,
                                    Stage: TransferStage.Paused,
                                    FileName: failed.FileName,
                                    FileIndex: failed.BatchIndex,
                                    TotalFiles: failed.BatchTotal,
                                    TransferredBytes: batchCompletedBytes + failed.ReceivedBytes,
                                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : failed.FileSize,
                                    Message: $"蓝牙写入中断，已保留断点：{ex.Message}",
                                    TransferId: failed.TransferId,
                                    PartPath: failed.PartPath));
                            }
                        }
                        break;

                    case FrameType.FileEnd:
                        if (activeFile != null)
                        {
                            try
                            {
                                await activeFile.Stream.FlushAsync(_cts.Token);
                                await activeFile.Stream.DisposeAsync();
                                var finalPath = AllocateUniqueFilePath(activeFile.SaveDir, activeFile.FileName);
                                File.Move(activeFile.PartPath, finalPath, overwrite: false);
                                var doneItem = activeFile;
                                activeFile = null;
                                _activeIncomingFile = null;

                                var completedSize = doneItem.FileSize > 0 ? doneItem.FileSize : doneItem.ReceivedBytes;
                                batchCompletedBytes += completedSize;
                                batchCompletedPaths.Add(finalPath);

                                TransferProgress?.Invoke(new TransferProgressInfo(
                                    TransferKey: doneItem.BatchId,
                                    Direction: TransferDirection.Receive,
                                    ViaBluetooth: true,
                                    Stage: TransferStage.Completed,
                                    FileName: doneItem.FileName,
                                    FileIndex: doneItem.BatchIndex,
                                    TotalFiles: doneItem.BatchTotal,
                                    TransferredBytes: doneItem.FileSize > 0 ? doneItem.FileSize : doneItem.ReceivedBytes,
                                    TotalBytes: doneItem.FileSize > 0 ? doneItem.FileSize : doneItem.ReceivedBytes,
                                    Message: $"已接收「{doneItem.FileName}」（蓝牙）",
                                    TransferId: doneItem.TransferId,
                                    LocalPath: finalPath));

                                if (doneItem.BatchIndex + 1 >= doneItem.BatchTotal || batchCompletedPaths.Count >= doneItem.BatchTotal)
                                {
                                    var resultPaths = batchCompletedPaths.ToList();
                                    batchCompletedPaths.Clear();
                                    currentBatchId = null;
                                    batchCompletedBytes = 0;
                                    batchTotalBytes = -1;
                                    batchClock = null;
                                    FilesReceived?.Invoke(resultPaths);
                                }
                            }
                            catch (Exception ex)
                            {
                                AppLogger.LogError("BluetoothSppServer.FileEnd", ex);
                                CleanupIncomingFile(ref activeFile, deletePart: false);
                            }
                        }
                        break;

                    case FrameType.FilePause:
                        if (activeFile != null)
                        {
                            var paused = activeFile;
                            CleanupIncomingFile(ref activeFile, deletePart: false);
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: paused.BatchId,
                                Direction: TransferDirection.Receive,
                                ViaBluetooth: true,
                                Stage: TransferStage.Paused,
                                FileName: paused.FileName,
                                FileIndex: paused.BatchIndex,
                                TotalFiles: paused.BatchTotal,
                                TransferredBytes: batchCompletedBytes + paused.ReceivedBytes,
                                TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : paused.FileSize,
                                Message: "已暂停接收，断点已保留",
                                TransferId: paused.TransferId,
                                PartPath: paused.PartPath));
                        }
                        // 如果对端在请求暂停我们正在发送的文件
                        var pauseId = ExtractControlId(frame.Payload);
                        if (!string.IsNullOrEmpty(pauseId))
                        {
                            PauseTransfer(pauseId, sendRemoteControl: false);
                        }
                        break;

                    case FrameType.FileAbort:
                        if (activeFile != null)
                        {
                            var aborted = activeFile;
                            CleanupIncomingFile(ref activeFile, deletePart: true);
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: aborted.BatchId,
                                Direction: TransferDirection.Receive,
                                ViaBluetooth: true,
                                Stage: TransferStage.Cancelled,
                                FileName: aborted.FileName,
                                FileIndex: aborted.BatchIndex,
                                TotalFiles: aborted.BatchTotal,
                                TransferredBytes: batchCompletedBytes + aborted.ReceivedBytes,
                                TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : aborted.FileSize,
                                Message: "手机端已取消蓝牙文件传输",
                                TransferId: aborted.TransferId));
                        }
                        var abortId = ExtractControlId(frame.Payload);
                        if (!string.IsNullOrEmpty(abortId))
                        {
                            CancelTransfer(abortId, sendRemoteControl: false);
                        }
                        batchCompletedPaths.Clear();
                        currentBatchId = null;
                        batchCompletedBytes = 0;
                        batchTotalBytes = -1;
                        batchClock = null;
                        break;
                }
            }
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            AppLogger.LogError("BluetoothSppServer.OnConnectionReceived", ex);
        }
        finally
        {
            if (activeFile != null)
            {
                var interrupted = activeFile;
                CleanupIncomingFile(ref activeFile, deletePart: false);
                TransferProgress?.Invoke(new TransferProgressInfo(
                    TransferKey: interrupted.BatchId,
                    Direction: TransferDirection.Receive,
                    ViaBluetooth: true,
                    Stage: TransferStage.Paused,
                    FileName: interrupted.FileName,
                    FileIndex: interrupted.BatchIndex,
                    TotalFiles: interrupted.BatchTotal,
                    TransferredBytes: batchCompletedBytes + interrupted.ReceivedBytes,
                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : interrupted.FileSize,
                    Message: "蓝牙连接中断，已保留断点可继续",
                    TransferId: interrupted.TransferId,
                    PartPath: interrupted.PartPath));
            }
            lock (_resumeWaitLock)
            {
                foreach (var tcs in _pendingResumeQueries.Values) tcs.TrySetResult(0);
                _pendingResumeQueries.Clear();
            }
            if (_activeSocket == socket)
            {
                _activeSocket = null;
                _writeStream = null;
                ConnectionStateChanged?.Invoke(false);
            }
            socket.Dispose();
        }
    }

    public async Task<bool> SendFrameAsync(ClipFrame frame, CancellationToken ct = default)
    {
        var stream = _writeStream;
        if (stream == null) return false;

        using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token, ct);
        await _sendLock.WaitAsync(linkedCts.Token);
        try
        {
            var data = frame.Serialize();
            await stream.WriteAsync(data, linkedCts.Token);
            await stream.FlushAsync(linkedCts.Token);
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            _sendLock.Release();
        }
    }

    public Task<bool> SendTextAsync(ClipFrame frame)
    {
        if (frame.Type != FrameType.Text) return Task.FromResult(false);
        return SendFrameAsync(frame);
    }

    public bool PauseTransfer(string id, bool sendRemoteControl = true)
    {
        var matched = false;
        lock (_btControlLock)
        {
            if (_activeSendCts != null &&
                (string.Equals(_activeSendTransferId, id, StringComparison.Ordinal) ||
                 string.Equals(_activeSendBatchId, id, StringComparison.Ordinal)))
            {
                _sendPauseRequested = true;
                try { _activeSendCts.Cancel(); } catch { }
                matched = true;
            }
        }
        var incoming = _activeIncomingFile;
        if (incoming != null &&
            (string.Equals(incoming.TransferId, id, StringComparison.Ordinal) ||
             string.Equals(incoming.BatchId, id, StringComparison.Ordinal)))
        {
            matched = true;
        }
        if (sendRemoteControl && IsConnected)
        {
            var json = JsonSerializer.Serialize(new { transferId = id, batchId = id });
            _ = SendFrameAsync(ClipFrame.CreateFilePause(json));
        }
        return matched;
    }

    public bool CancelTransfer(string id, bool sendRemoteControl = true)
    {
        var matched = false;
        lock (_btControlLock)
        {
            if (_activeSendCts != null &&
                (string.Equals(_activeSendTransferId, id, StringComparison.Ordinal) ||
                 string.Equals(_activeSendBatchId, id, StringComparison.Ordinal)))
            {
                _sendCancelRequested = true;
                try { _activeSendCts.Cancel(); } catch { }
                matched = true;
            }
        }
        var incoming = _activeIncomingFile;
        if (incoming != null &&
            (string.Equals(incoming.TransferId, id, StringComparison.Ordinal) ||
             string.Equals(incoming.BatchId, id, StringComparison.Ordinal)))
        {
            CleanupIncomingFile(ref _activeIncomingFile, deletePart: true);
            matched = true;
        }
        if (sendRemoteControl && IsConnected)
        {
            _ = SendFrameAsync(ClipFrame.CreateFileAbort(id));
        }
        return matched;
    }

    private async Task<long> QueryRemoteOffsetAsync(string transferId, string fileName, long fileSize)
    {
        var tcs = new TaskCompletionSource<long>(TaskCreationOptions.RunContinuationsAsynchronously);
        lock (_resumeWaitLock)
        {
            _pendingResumeQueries[transferId] = tcs;
        }
        try
        {
            var json = JsonSerializer.Serialize(new { transferId, name = fileName, size = fileSize });
            if (!await SendFrameAsync(ClipFrame.CreateFileResumeQuery(json)))
            {
                return 0;
            }
            var completed = await Task.WhenAny(tcs.Task, Task.Delay(2000));
            return completed == tcs.Task ? Math.Clamp(await tcs.Task, 0, Math.Max(0, fileSize)) : 0;
        }
        finally
        {
            lock (_resumeWaitLock)
            {
                _pendingResumeQueries.Remove(transferId);
            }
        }
    }

    public async Task<bool> SendFilesAsync(
        IReadOnlyList<string> filePaths,
        string? existingBatchId = null,
        IReadOnlyList<string>? existingTransferIds = null)
    {
        var validFiles = filePaths
            .Where(p => !string.IsNullOrWhiteSpace(p) && File.Exists(p))
            .ToList();
        if (validFiles.Count == 0 || !IsConnected) return false;

        await _fileSendLock.WaitAsync(_cts.Token);
        try
        {
            var fileInfos = validFiles.Select(p => new FileInfo(p)).ToList();
            var batchId = string.IsNullOrWhiteSpace(existingBatchId) ? Guid.NewGuid().ToString("N") : existingBatchId;
            var totalCount = fileInfos.Count;
            var totalBatchBytes = fileInfos.Sum(f => f.Length);
            long completedBytes = 0;
            var clock = Stopwatch.StartNew();
            long lastEmitTick = 0;

            var firstTransferId = existingTransferIds != null && existingTransferIds.Count > 0 && !string.IsNullOrWhiteSpace(existingTransferIds[0])
                ? existingTransferIds[0]
                : $"{batchId}_0";

            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: true,
                Stage: TransferStage.Started,
                FileName: fileInfos[0].Name,
                FileIndex: 0,
                TotalFiles: totalCount,
                TransferredBytes: 0,
                TotalBytes: totalBatchBytes,
                TransferId: firstTransferId,
                LocalPath: fileInfos[0].FullName));

            for (int index = 0; index < totalCount; index++)
            {
                var info = fileInfos[index];
                var path = info.FullName;
                var transferId = existingTransferIds != null && index < existingTransferIds.Count && !string.IsNullOrWhiteSpace(existingTransferIds[index])
                    ? existingTransferIds[index]
                    : $"{batchId}_{index}";

                var resumeOffset = await QueryRemoteOffsetAsync(transferId, info.Name, info.Length);
                if (resumeOffset >= info.Length && info.Length > 0)
                {
                    completedBytes += info.Length;
                    TransferProgress?.Invoke(new TransferProgressInfo(
                        TransferKey: batchId,
                        Direction: TransferDirection.Send,
                        ViaBluetooth: true,
                        Stage: TransferStage.Completed,
                        FileName: info.Name,
                        FileIndex: index,
                        TotalFiles: totalCount,
                        TransferredBytes: completedBytes,
                        TotalBytes: totalBatchBytes,
                        Message: $"已发送「{info.Name}」（断点已完成）",
                        TransferId: transferId,
                        LocalPath: path));
                    continue;
                }

                var sendCts = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token);
                lock (_btControlLock)
                {
                    _activeSendCts = sendCts;
                    _activeSendTransferId = transferId;
                    _activeSendBatchId = batchId;
                    _sendPauseRequested = false;
                    _sendCancelRequested = false;
                }

                var metaJson = JsonSerializer.Serialize(new
                {
                    transferId,
                    batchId,
                    batchIndex = index,
                    batchTotal = totalCount,
                    batchTotalBytes = totalBatchBytes,
                    name = info.Name,
                    size = info.Length,
                    resumeOffset,
                    mime = GuessMimeType(info.Extension)
                });

                long sentForFile = resumeOffset;
                try
                {
                    if (!await SendFrameAsync(ClipFrame.CreateFileStart(metaJson), sendCts.Token))
                    {
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: true,
                            Stage: TransferStage.Paused,
                            FileName: info.Name,
                            FileIndex: index,
                            TotalFiles: totalCount,
                            TransferredBytes: completedBytes + sentForFile,
                            TotalBytes: totalBatchBytes,
                            Message: "蓝牙发送文件头失败，可重试继续",
                            TransferId: transferId,
                            LocalPath: path));
                        return false;
                    }

                    await using var fs = new FileStream(
                        path,
                        FileMode.Open,
                        FileAccess.Read,
                        FileShare.ReadWrite,
                        ClipFrame.FileChunkBytes,
                        FileOptions.Asynchronous | FileOptions.SequentialScan);

                    if (resumeOffset > 0)
                    {
                        fs.Seek(resumeOffset, SeekOrigin.Begin);
                    }

                    var buffer = new byte[ClipFrame.FileChunkBytes];
                    while (true)
                    {
                        sendCts.Token.ThrowIfCancellationRequested();
                        int read = await fs.ReadAsync(buffer, sendCts.Token);
                        if (read <= 0) break;
                        var chunk = read == buffer.Length ? buffer : buffer[..read];
                        if (!await SendFrameAsync(ClipFrame.CreateFileChunk(chunk), sendCts.Token))
                        {
                            var stage = _sendCancelRequested ? TransferStage.Cancelled : TransferStage.Paused;
                            var msg = _sendCancelRequested ? "已取消发送" : "蓝牙连接中断，已保留进度可继续";
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: batchId,
                                Direction: TransferDirection.Send,
                                ViaBluetooth: true,
                                Stage: stage,
                                FileName: info.Name,
                                FileIndex: index,
                                TotalFiles: totalCount,
                                TransferredBytes: completedBytes + sentForFile,
                                TotalBytes: totalBatchBytes,
                                Message: msg,
                                TransferId: transferId,
                                LocalPath: path));
                            return false;
                        }
                        sentForFile += read;

                        var nowTick = Environment.TickCount64;
                        if (nowTick - lastEmitTick >= 150)
                        {
                            lastEmitTick = nowTick;
                            var totalSent = completedBytes + sentForFile;
                            var elapsed = clock.Elapsed.TotalSeconds;
                            var speed = elapsed >= 0.2 ? (sentForFile - resumeOffset) / elapsed : 0;
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: batchId,
                                Direction: TransferDirection.Send,
                                ViaBluetooth: true,
                                Stage: TransferStage.InProgress,
                                FileName: info.Name,
                                FileIndex: index,
                                TotalFiles: totalCount,
                                TransferredBytes: totalSent,
                                TotalBytes: totalBatchBytes,
                                BytesPerSecond: speed,
                                TransferId: transferId,
                                LocalPath: path));
                        }
                    }

                    if (!await SendFrameAsync(ClipFrame.CreateFileEnd(transferId), sendCts.Token))
                    {
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: true,
                            Stage: TransferStage.Paused,
                            FileName: info.Name,
                            FileIndex: index,
                            TotalFiles: totalCount,
                            TransferredBytes: completedBytes + sentForFile,
                            TotalBytes: totalBatchBytes,
                            Message: "蓝牙发送完成标记失败，可继续重试",
                            TransferId: transferId,
                            LocalPath: path));
                        return false;
                    }

                    completedBytes += info.Length;
                }
                catch (OperationCanceledException)
                {
                    if (_sendCancelRequested)
                    {
                        if (IsConnected) await SendFrameAsync(ClipFrame.CreateFileAbort(transferId));
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: true,
                            Stage: TransferStage.Cancelled,
                            FileName: info.Name,
                            FileIndex: index,
                            TotalFiles: totalCount,
                            TransferredBytes: completedBytes + sentForFile,
                            TotalBytes: totalBatchBytes,
                            Message: "已取消蓝牙发送",
                            TransferId: transferId,
                            LocalPath: path));
                    }
                    else
                    {
                        if (IsConnected)
                        {
                            var pauseJson = JsonSerializer.Serialize(new { transferId, batchId });
                            await SendFrameAsync(ClipFrame.CreateFilePause(pauseJson));
                        }
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: true,
                            Stage: TransferStage.Paused,
                            FileName: info.Name,
                            FileIndex: index,
                            TotalFiles: totalCount,
                            TransferredBytes: completedBytes + sentForFile,
                            TotalBytes: totalBatchBytes,
                            Message: "已暂停发送，断点已保留",
                            TransferId: transferId,
                            LocalPath: path));
                    }
                    return false;
                }
                catch (Exception ex)
                {
                    AppLogger.LogError("BluetoothSppServer.SendFilesAsync", ex);
                    TransferProgress?.Invoke(new TransferProgressInfo(
                        TransferKey: batchId,
                        Direction: TransferDirection.Send,
                        ViaBluetooth: true,
                        Stage: TransferStage.Paused,
                        FileName: info.Name,
                        FileIndex: index,
                        TotalFiles: totalCount,
                        TransferredBytes: completedBytes + sentForFile,
                        TotalBytes: totalBatchBytes,
                        Message: $"蓝牙发送中断（已保留断点）：{ex.Message}",
                        TransferId: transferId,
                        LocalPath: path));
                    return false;
                }
                finally
                {
                    lock (_btControlLock)
                    {
                        if (ReferenceEquals(_activeSendCts, sendCts))
                        {
                            _activeSendCts = null;
                            _activeSendTransferId = null;
                            _activeSendBatchId = null;
                        }
                    }
                    sendCts.Dispose();
                }
            }

            var finalSummary = totalCount == 1
                ? $"已通过蓝牙发送「{fileInfos[0].Name}」到 OPPO Find X8"
                : $"已通过蓝牙发送 {totalCount} 个文件到 OPPO Find X8";
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: true,
                Stage: TransferStage.Completed,
                FileName: fileInfos[^1].Name,
                FileIndex: totalCount - 1,
                TotalFiles: totalCount,
                TransferredBytes: totalBatchBytes,
                TotalBytes: totalBatchBytes,
                BytesPerSecond: clock.Elapsed.TotalSeconds >= 0.2 ? totalBatchBytes / clock.Elapsed.TotalSeconds : 0,
                Message: finalSummary,
                TransferId: existingTransferIds != null && totalCount - 1 < existingTransferIds.Count ? existingTransferIds[totalCount - 1] : $"{batchId}_{totalCount - 1}",
                LocalPath: fileInfos[^1].FullName));

            return true;
        }
        finally
        {
            _fileSendLock.Release();
        }
    }

    private static string ExtractControlId(byte[] payload)
    {
        if (payload.Length == 0) return string.Empty;
        var text = Encoding.UTF8.GetString(payload).Trim();
        if (text.StartsWith('{'))
        {
            try
            {
                using var doc = JsonDocument.Parse(text);
                if (doc.RootElement.TryGetProperty("transferId", out var tid) && !string.IsNullOrWhiteSpace(tid.GetString()))
                    return tid.GetString()!;
                if (doc.RootElement.TryGetProperty("batchId", out var bid) && !string.IsNullOrWhiteSpace(bid.GetString()))
                    return bid.GetString()!;
            }
            catch { }
        }
        return text;
    }

    private void CleanupIncomingFile(ref IncomingBtFile? activeFile, bool deletePart)
    {
        if (activeFile == null) return;
        var partPath = activeFile.PartPath;
        try { activeFile.Stream.Flush(); } catch { }
        try { activeFile.Stream.Dispose(); } catch { }
        if (ReferenceEquals(_activeIncomingFile, activeFile)) _activeIncomingFile = null;
        activeFile = null;
        if (deletePart)
        {
            try
            {
                if (File.Exists(partPath)) File.Delete(partPath);
            }
            catch { }
        }
    }

    private static FileStartMeta? ParseFileStartMeta(byte[] payload)
    {
        using var doc = JsonDocument.Parse(payload);
        var root = doc.RootElement;
        var transferId = root.TryGetProperty("transferId", out var tidEl) ? tidEl.GetString() ?? "" : "";
        var batchId = root.TryGetProperty("batchId", out var bidEl) ? bidEl.GetString() ?? Guid.NewGuid().ToString("N") : Guid.NewGuid().ToString("N");
        var batchIndex = root.TryGetProperty("batchIndex", out var idxEl) ? idxEl.GetInt32() : 0;
        var batchTotal = root.TryGetProperty("batchTotal", out var totEl) ? Math.Max(1, totEl.GetInt32()) : 1;
        var name = root.TryGetProperty("name", out var nameEl) ? nameEl.GetString() ?? "bt_file.bin" : "bt_file.bin";
        var size = root.TryGetProperty("size", out var sizeEl) && sizeEl.TryGetInt64(out var parsedSize) ? parsedSize : -1L;
        var batchTotalBytes = root.TryGetProperty("batchTotalBytes", out var btbEl) && btbEl.TryGetInt64(out var parsedBtb) ? parsedBtb : -1L;
        var resumeOffset = root.TryGetProperty("resumeOffset", out var roEl) && roEl.TryGetInt64(out var parsedRo) ? Math.Max(0L, parsedRo) : 0L;
        return new FileStartMeta(transferId, batchId, batchIndex, batchTotal, name, size, batchTotalBytes, resumeOffset);
    }

    private static string SanitizeFileName(string? rawName)
    {
        var name = Path.GetFileName(rawName?.Trim() ?? string.Empty);
        if (string.IsNullOrWhiteSpace(name))
        {
            return $"file_{DateTime.Now:yyyyMMdd_HHmmss}.bin";
        }
        foreach (var c in Path.GetInvalidFileNameChars())
        {
            name = name.Replace(c, '_');
        }
        return string.IsNullOrWhiteSpace(name) ? $"file_{DateTime.Now:yyyyMMdd_HHmmss}.bin" : name;
    }

    private static string AllocateUniqueFilePath(string dir, string fileName)
    {
        var baseName = Path.GetFileNameWithoutExtension(fileName);
        var ext = Path.GetExtension(fileName);

        for (int i = 0; i < 10000; i++)
        {
            var candidateName = i == 0 ? fileName : $"{baseName} ({i}){ext}";
            var candidatePath = Path.Combine(dir, candidateName);
            if (!File.Exists(candidatePath)) return candidatePath;
        }

        return Path.Combine(dir, $"{baseName}_{Guid.NewGuid():N}{ext}");
    }

    private static string GuessMimeType(string ext) => ext.ToLowerInvariant() switch
    {
        ".jpg" or ".jpeg" => "image/jpeg",
        ".png" => "image/png",
        ".webp" => "image/webp",
        ".gif" => "image/gif",
        ".heic" or ".heif" => "image/heic",
        ".mp4" => "video/mp4",
        ".mov" => "video/quicktime",
        ".mkv" => "video/x-matroska",
        ".mp3" => "audio/mpeg",
        ".flac" => "audio/flac",
        ".wav" => "audio/wav",
        ".pdf" => "application/pdf",
        ".txt" or ".md" or ".log" => "text/plain",
        ".zip" => "application/zip",
        ".apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream"
    };

    public void Dispose()
    {
        _cts.Cancel();
        try { _provider?.StopAdvertising(); } catch { }
        _listener?.Dispose();
        _activeSocket?.Dispose();
    }

    private sealed record FileStartMeta(
        string TransferId,
        string BatchId,
        int BatchIndex,
        int BatchTotal,
        string Name,
        long Size,
        long BatchTotalBytes,
        long ResumeOffset);

    private sealed class IncomingBtFile(
        string transferId,
        string batchId,
        int batchIndex,
        int batchTotal,
        string fileName,
        long fileSize,
        string partPath,
        string saveDir,
        FileStream stream,
        long initialBytes)
    {
        public string TransferId { get; } = transferId;
        public string BatchId { get; } = batchId;
        public int BatchIndex { get; } = batchIndex;
        public int BatchTotal { get; } = batchTotal;
        public string FileName { get; } = fileName;
        public long FileSize { get; } = fileSize;
        public string PartPath { get; } = partPath;
        public string SaveDir { get; } = saveDir;
        public FileStream Stream { get; } = stream;
        public long ReceivedBytes { get; set; } = initialBytes;
    }
}
