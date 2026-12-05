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

                    case FrameType.FileStart:
                        CleanupIncompleteFile(ref activeFile);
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
                            var (finalPath, fs) = CreateUniqueFileStream(saveDir, sanitizedName);
                            activeFile = new IncomingBtFile(
                                meta.TransferId,
                                meta.BatchId,
                                meta.BatchIndex,
                                meta.BatchTotal,
                                sanitizedName,
                                meta.Size,
                                finalPath,
                                fs);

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
                                    TransferredBytes: 0,
                                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : meta.Size));
                            }
                            else if (meta.BatchTotalBytes > 0 && batchTotalBytes <= 0)
                            {
                                batchTotalBytes = meta.BatchTotalBytes;
                            }
                        }
                        catch (Exception ex)
                        {
                            AppLogger.LogError("BluetoothSppServer.FileStart", ex);
                            CleanupIncompleteFile(ref activeFile);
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
                                        BytesPerSecond: speed));
                                }
                            }
                            catch (Exception ex)
                            {
                                AppLogger.LogError("BluetoothSppServer.FileChunk", ex);
                                var failed = activeFile;
                                CleanupIncompleteFile(ref activeFile);
                                TransferProgress?.Invoke(new TransferProgressInfo(
                                    TransferKey: failed.BatchId,
                                    Direction: TransferDirection.Receive,
                                    ViaBluetooth: true,
                                    Stage: TransferStage.Failed,
                                    FileName: failed.FileName,
                                    FileIndex: failed.BatchIndex,
                                    TotalFiles: failed.BatchTotal,
                                    TransferredBytes: batchCompletedBytes + failed.ReceivedBytes,
                                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : failed.FileSize,
                                    Message: $"蓝牙文件写入失败：{ex.Message}"));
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
                                var completedPath = activeFile.FilePath;
                                var batchIndex = activeFile.BatchIndex;
                                var batchTotal = activeFile.BatchTotal;
                                var completedSize = activeFile.FileSize > 0 ? activeFile.FileSize : activeFile.ReceivedBytes;
                                activeFile = null;

                                batchCompletedBytes += completedSize;
                                batchCompletedPaths.Add(completedPath);
                                if (batchIndex + 1 >= batchTotal || batchCompletedPaths.Count >= batchTotal)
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
                                CleanupIncompleteFile(ref activeFile);
                            }
                        }
                        break;

                    case FrameType.FileAbort:
                        if (activeFile != null)
                        {
                            var aborted = activeFile;
                            CleanupIncompleteFile(ref activeFile);
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: aborted.BatchId,
                                Direction: TransferDirection.Receive,
                                ViaBluetooth: true,
                                Stage: TransferStage.Failed,
                                FileName: aborted.FileName,
                                FileIndex: aborted.BatchIndex,
                                TotalFiles: aborted.BatchTotal,
                                TransferredBytes: batchCompletedBytes + aborted.ReceivedBytes,
                                TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : aborted.FileSize,
                                Message: "手机端已取消蓝牙文件传输"));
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
                CleanupIncompleteFile(ref activeFile);
                TransferProgress?.Invoke(new TransferProgressInfo(
                    TransferKey: interrupted.BatchId,
                    Direction: TransferDirection.Receive,
                    ViaBluetooth: true,
                    Stage: TransferStage.Failed,
                    FileName: interrupted.FileName,
                    FileIndex: interrupted.BatchIndex,
                    TotalFiles: interrupted.BatchTotal,
                    TransferredBytes: batchCompletedBytes + interrupted.ReceivedBytes,
                    TotalBytes: batchTotalBytes > 0 ? batchTotalBytes : interrupted.FileSize,
                    Message: "蓝牙连接中断，文件接收未完成"));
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

    public async Task<bool> SendFilesAsync(IReadOnlyList<string> filePaths)
    {
        var validFiles = filePaths
            .Where(p => !string.IsNullOrWhiteSpace(p) && File.Exists(p))
            .ToList();
        if (validFiles.Count == 0 || !IsConnected) return false;

        await _fileSendLock.WaitAsync(_cts.Token);
        try
        {
            var fileInfos = validFiles.Select(p => new FileInfo(p)).ToList();
            var batchId = Guid.NewGuid().ToString("N");
            var totalCount = fileInfos.Count;
            var totalBatchBytes = fileInfos.Sum(f => f.Length);
            long completedBytes = 0;
            var clock = Stopwatch.StartNew();
            long lastEmitTick = 0;

            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: true,
                Stage: TransferStage.Started,
                FileName: fileInfos[0].Name,
                FileIndex: 0,
                TotalFiles: totalCount,
                TransferredBytes: 0,
                TotalBytes: totalBatchBytes));

            for (int index = 0; index < totalCount; index++)
            {
                var info = fileInfos[index];
                var path = info.FullName;
                var transferId = Guid.NewGuid().ToString("N");
                var metaJson = JsonSerializer.Serialize(new
                {
                    transferId,
                    batchId,
                    batchIndex = index,
                    batchTotal = totalCount,
                    batchTotalBytes = totalBatchBytes,
                    name = info.Name,
                    size = info.Length,
                    mime = GuessMimeType(info.Extension)
                });

                if (!await SendFrameAsync(ClipFrame.CreateFileStart(metaJson)))
                {
                    TransferProgress?.Invoke(new TransferProgressInfo(
                        TransferKey: batchId,
                        Direction: TransferDirection.Send,
                        ViaBluetooth: true,
                        Stage: TransferStage.Failed,
                        FileName: info.Name,
                        FileIndex: index,
                        TotalFiles: totalCount,
                        TransferredBytes: completedBytes,
                        TotalBytes: totalBatchBytes,
                        Message: "蓝牙发送文件头失败，请检查连接状态"));
                    return false;
                }

                long sentForFile = 0;
                try
                {
                    await using var fs = new FileStream(
                        path,
                        FileMode.Open,
                        FileAccess.Read,
                        FileShare.ReadWrite,
                        ClipFrame.FileChunkBytes,
                        FileOptions.Asynchronous | FileOptions.SequentialScan);

                    var buffer = new byte[ClipFrame.FileChunkBytes];
                    while (true)
                    {
                        int read = await fs.ReadAsync(buffer, _cts.Token);
                        if (read <= 0) break;
                        var chunk = read == buffer.Length ? buffer : buffer[..read];
                        if (!await SendFrameAsync(ClipFrame.CreateFileChunk(chunk)))
                        {
                            TransferProgress?.Invoke(new TransferProgressInfo(
                                TransferKey: batchId,
                                Direction: TransferDirection.Send,
                                ViaBluetooth: true,
                                Stage: TransferStage.Failed,
                                FileName: info.Name,
                                FileIndex: index,
                                TotalFiles: totalCount,
                                TransferredBytes: completedBytes + sentForFile,
                                TotalBytes: totalBatchBytes,
                                Message: "蓝牙连接中断，文件发送未完成"));
                            return false;
                        }
                        sentForFile += read;

                        var nowTick = Environment.TickCount64;
                        if (nowTick - lastEmitTick >= 150)
                        {
                            lastEmitTick = nowTick;
                            var totalSent = completedBytes + sentForFile;
                            var elapsed = clock.Elapsed.TotalSeconds;
                            var speed = elapsed >= 0.2 ? totalSent / elapsed : 0;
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
                                BytesPerSecond: speed));
                        }
                    }

                    if (!await SendFrameAsync(ClipFrame.CreateFileEnd(transferId)))
                    {
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: true,
                            Stage: TransferStage.Failed,
                            FileName: info.Name,
                            FileIndex: index,
                            TotalFiles: totalCount,
                            TransferredBytes: completedBytes + sentForFile,
                            TotalBytes: totalBatchBytes,
                            Message: "蓝牙发送完成标记失败"));
                        return false;
                    }

                    completedBytes += info.Length;
                }
                catch (Exception ex)
                {
                    AppLogger.LogError("BluetoothSppServer.SendFilesAsync", ex);
                    if (IsConnected)
                    {
                        await SendFrameAsync(ClipFrame.CreateFileAbort(transferId));
                    }
                    TransferProgress?.Invoke(new TransferProgressInfo(
                        TransferKey: batchId,
                        Direction: TransferDirection.Send,
                        ViaBluetooth: true,
                        Stage: TransferStage.Failed,
                        FileName: info.Name,
                        FileIndex: index,
                        TotalFiles: totalCount,
                        TransferredBytes: completedBytes + sentForFile,
                        TotalBytes: totalBatchBytes,
                        Message: $"蓝牙发送失败：{ex.Message}"));
                    return false;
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
                Message: finalSummary));

            return true;
        }
        finally
        {
            _fileSendLock.Release();
        }
    }

    private static void CleanupIncompleteFile(ref IncomingBtFile? activeFile)
    {
        if (activeFile == null) return;
        var path = activeFile.FilePath;
        try { activeFile.Stream.Dispose(); } catch { }
        activeFile = null;
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch { }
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
        return new FileStartMeta(transferId, batchId, batchIndex, batchTotal, name, size, batchTotalBytes);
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

    private static (string Path, FileStream Stream) CreateUniqueFileStream(string dir, string fileName)
    {
        var baseName = Path.GetFileNameWithoutExtension(fileName);
        var ext = Path.GetExtension(fileName);

        for (int i = 0; i < 10000; i++)
        {
            var candidateName = i == 0 ? fileName : $"{baseName} ({i}){ext}";
            var candidatePath = Path.Combine(dir, candidateName);
            try
            {
                var fs = new FileStream(
                    candidatePath,
                    FileMode.CreateNew,
                    FileAccess.Write,
                    FileShare.None,
                    ClipFrame.FileChunkBytes,
                    FileOptions.Asynchronous);
                return (candidatePath, fs);
            }
            catch (IOException) when (File.Exists(candidatePath))
            {
                // 重名自动递增编号
            }
        }

        var fallbackPath = Path.Combine(dir, $"{baseName}_{Guid.NewGuid():N}{ext}");
        var fallbackStream = new FileStream(
            fallbackPath,
            FileMode.CreateNew,
            FileAccess.Write,
            FileShare.None,
            ClipFrame.FileChunkBytes,
            FileOptions.Asynchronous);
        return (fallbackPath, fallbackStream);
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
        long BatchTotalBytes);

    private sealed class IncomingBtFile(
        string transferId,
        string batchId,
        int batchIndex,
        int batchTotal,
        string fileName,
        long fileSize,
        string filePath,
        FileStream stream)
    {
        public string TransferId { get; } = transferId;
        public string BatchId { get; } = batchId;
        public int BatchIndex { get; } = batchIndex;
        public int BatchTotal { get; } = batchTotal;
        public string FileName { get; } = fileName;
        public long FileSize { get; } = fileSize;
        public string FilePath { get; } = filePath;
        public FileStream Stream { get; } = stream;
        public long ReceivedBytes { get; set; }
    }
}
