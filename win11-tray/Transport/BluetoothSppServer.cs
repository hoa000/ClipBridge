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
    public event Action<string, string>? TransferNotice;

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
                                finalPath,
                                fs);

                            if (!string.Equals(currentBatchId, meta.BatchId, StringComparison.Ordinal))
                            {
                                currentBatchId = meta.BatchId;
                                batchCompletedPaths.Clear();
                                TransferNotice?.Invoke(
                                    "蓝牙接收文件",
                                    "正在通过蓝牙传输文件（速度较慢，大文件建议连同一 Wi-Fi）");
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
                            }
                            catch (Exception ex)
                            {
                                AppLogger.LogError("BluetoothSppServer.FileChunk", ex);
                                CleanupIncompleteFile(ref activeFile);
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
                                activeFile = null;

                                batchCompletedPaths.Add(completedPath);
                                if (batchIndex + 1 >= batchTotal || batchCompletedPaths.Count >= batchTotal)
                                {
                                    var resultPaths = batchCompletedPaths.ToList();
                                    batchCompletedPaths.Clear();
                                    currentBatchId = null;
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
                        CleanupIncompleteFile(ref activeFile);
                        batchCompletedPaths.Clear();
                        currentBatchId = null;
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
            CleanupIncompleteFile(ref activeFile);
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
            var batchId = Guid.NewGuid().ToString("N");
            var totalCount = validFiles.Count;

            for (int index = 0; index < totalCount; index++)
            {
                var path = validFiles[index];
                var info = new FileInfo(path);
                var transferId = Guid.NewGuid().ToString("N");
                var metaJson = JsonSerializer.Serialize(new
                {
                    transferId,
                    batchId,
                    batchIndex = index,
                    batchTotal = totalCount,
                    name = info.Name,
                    size = info.Length,
                    mime = GuessMimeType(info.Extension)
                });

                if (!await SendFrameAsync(ClipFrame.CreateFileStart(metaJson)))
                {
                    return false;
                }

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
                            return false;
                        }
                    }

                    if (!await SendFrameAsync(ClipFrame.CreateFileEnd(transferId)))
                    {
                        return false;
                    }
                }
                catch (Exception ex)
                {
                    AppLogger.LogError("BluetoothSppServer.SendFilesAsync", ex);
                    if (IsConnected)
                    {
                        await SendFrameAsync(ClipFrame.CreateFileAbort(transferId));
                    }
                    return false;
                }
            }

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
        return new FileStartMeta(transferId, batchId, batchIndex, batchTotal, name);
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

    private sealed record FileStartMeta(string TransferId, string BatchId, int BatchIndex, int BatchTotal, string Name);
    private sealed record IncomingBtFile(
        string TransferId,
        string BatchId,
        int BatchIndex,
        int BatchTotal,
        string FilePath,
        FileStream Stream);
}
