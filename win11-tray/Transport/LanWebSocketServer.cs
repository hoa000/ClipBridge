using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using ClipBridge.Win.Core;
using ClipBridge.Win.Protocol;

namespace ClipBridge.Win.Transport;

/// <summary>
/// 基于纯 TcpListener 的免特权服务（45888 端口同时承载 RFC 6455 WebSocket 剪切板同步与 HTTP POST /upload 流式文件接收）。
/// </summary>
public sealed class LanWebSocketServer : IDisposable
{
    public const int WsPort = 45888;
    public const int DiscoveryPort = 45889;
    public const int MaxWebSocketFrameBytes = 12 * 1024 * 1024; // 12 MB（容纳 10MB payload + 帧头与冗余）
    private const int UploadBufferSize = 64 * 1024; // 64 KB 流式缓冲
    private const string WebSocketGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private readonly string _token;
    private readonly Func<string> _getSaveDirectory;
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly object _fileLock = new();
    private readonly object _batchLock = new();
    private readonly object _outgoingLock = new();
    private readonly object _transferControlLock = new();
    private readonly Dictionary<string, UploadBatch> _batches = new(StringComparer.Ordinal);
    private readonly Dictionary<string, OutgoingFileEntry> _outgoingFiles = new(StringComparer.Ordinal);
    private readonly Dictionary<string, TransferControl> _activeTransfers = new(StringComparer.Ordinal);
    private readonly Dictionary<string, OutgoingBatch> _outgoingBatches = new(StringComparer.Ordinal);
    private TcpListener? _listener;
    private ClientSession? _activeSession;

    public bool IsConnected => _activeSession?.IsOpen == true;
    public ChannelKind ActiveChannel => _activeSession is { IsOpen: true } s ? s.Channel : ChannelKind.None;
    public event Action<ChannelKind>? ConnectionStateChanged;
    public event Action<ClipFrame>? FrameReceived;
    public event Action<IReadOnlyList<string>>? FilesReceived;
    public event Action<TransferProgressInfo>? TransferProgress;

    public LanWebSocketServer(string token, Func<string>? getSaveDirectory = null)
    {
        _token = token;
        _getSaveDirectory = getSaveDirectory ?? AppConfig.GetDefaultSaveDirectory;
    }

    public void Start()
    {
        _listener = new TcpListener(IPAddress.Any, WsPort);
        _listener.Start();

        _ = Task.Run(() => AcceptLoopAsync(_cts.Token));
        _ = Task.Run(() => BroadcastLoopAsync(_cts.Token));
    }

    private async Task BroadcastLoopAsync(CancellationToken ct)
    {
        using var udp = new UdpClient { EnableBroadcast = true };
        var payload = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new
        {
            app = "ClipBridge",
            port = WsPort,
            name = Environment.MachineName
        }));

        while (!ct.IsCancellationRequested)
        {
            try
            {
                var targets = GetBroadcastEndpoints();
                foreach (var endpoint in targets)
                {
                    try
                    {
                        await udp.SendAsync(payload, payload.Length, endpoint);
                    }
                    catch
                    {
                        // 单网卡广播失败不影响其余网卡
                    }
                }
            }
            catch
            {
                // 忽略瞬时网络异常
            }

            try
            {
                await Task.Delay(3000, ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener != null)
        {
            try
            {
                var tcpClient = await _listener.AcceptTcpClientAsync(ct);
                tcpClient.NoDelay = true;
                _ = Task.Run(() => HandleClientAsync(tcpClient, ct), ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception ex)
            {
                AppLogger.LogError("LanWebSocketServer.AcceptLoopAsync", ex);
                try { await Task.Delay(500, ct); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private async Task HandleClientAsync(TcpClient tcpClient, CancellationToken ct)
    {
        ClientSession? session = null;
        try
        {
            using var _ = tcpClient;
            using var stream = tcpClient.GetStream();

            using var headerCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            headerCts.CancelAfter(TimeSpan.FromSeconds(10));

            var request = await TryReadHttpRequestAsync(stream, headerCts.Token);
            if (request == null)
            {
                return;
            }

            // 1. 断点续传状态查询：GET /upload/status?transferId=...
            if (request.Method.Equals("GET", StringComparison.OrdinalIgnoreCase) &&
                request.Path.Equals("/upload/status", StringComparison.OrdinalIgnoreCase))
            {
                await HandleUploadStatusAsync(stream, request.Headers, request.Query, ct);
                return;
            }

            // 2. 流式 HTTP 文件上传：POST /upload（手机 -> 电脑）
            if (request.Method.Equals("POST", StringComparison.OrdinalIgnoreCase) &&
                request.Path.Equals("/upload", StringComparison.OrdinalIgnoreCase))
            {
                await HandleFileUploadAsync(stream, request.Headers, ct);
                return;
            }

            // 3. 流式 HTTP 文件下载：GET /download/<id>（电脑 -> 手机）
            if (request.Method.Equals("GET", StringComparison.OrdinalIgnoreCase) &&
                request.Path.StartsWith("/download/", StringComparison.OrdinalIgnoreCase))
            {
                var fileId = request.Path["/download/".Length..].Trim('/');
                await HandleFileDownloadAsync(stream, request.Headers, fileId, ct);
                return;
            }

            // 3. 剪切板同步长连接：GET /clip/ + WebSocket 握手
            if (!request.Method.Equals("GET", StringComparison.OrdinalIgnoreCase) ||
                !request.Path.StartsWith("/clip", StringComparison.OrdinalIgnoreCase))
            {
                await WriteHttpResponseAsync(stream, "404 Not Found", "Not Found", ct);
                return;
            }

            if (!await TryCompleteWebSocketHandshakeAsync(stream, request.Headers, headerCts.Token))
            {
                return;
            }

            var remoteIp = (tcpClient.Client.RemoteEndPoint as IPEndPoint)?.Address;
            var channel = ClassifyRemoteAddress(remoteIp);
            session = new ClientSession(tcpClient, stream, channel);
            var authed = false;
            using var messageBuffer = new MemoryStream();
            var messageOpcode = -1;

            while (!ct.IsCancellationRequested && session.IsOpen)
            {
                var frame = await ReadWebSocketFrameAsync(stream, ct);
                if (frame == null) break;

                var (fin, opcode, data) = frame.Value;

                switch (opcode)
                {
                    case 0x8: // Close
                        await SendControlFrameAsync(session, 0x8, data, ct);
                        return;

                    case 0x9: // Ping
                        await SendControlFrameAsync(session, 0xA, data, ct);
                        continue;

                    case 0xA: // Pong
                        continue;

                    case 0x1: // Text
                    case 0x2: // Binary
                        if (messageOpcode != -1)
                        {
                            await CloseWithCodeAsync(session, 1002, "Unexpected new frame", ct);
                            return;
                        }
                        messageOpcode = opcode;
                        messageBuffer.SetLength(0);
                        if (data.Length > MaxWebSocketFrameBytes)
                        {
                            await CloseWithCodeAsync(session, 1009, "Message too big", ct);
                            return;
                        }
                        messageBuffer.Write(data, 0, data.Length);
                        break;

                    case 0x0: // Continuation
                        if (messageOpcode == -1)
                        {
                            await CloseWithCodeAsync(session, 1002, "Unexpected continuation", ct);
                            return;
                        }
                        if (messageBuffer.Length + data.Length > MaxWebSocketFrameBytes)
                        {
                            await CloseWithCodeAsync(session, 1009, "Message too big", ct);
                            return;
                        }
                        messageBuffer.Write(data, 0, data.Length);
                        break;

                    default:
                        await CloseWithCodeAsync(session, 1002, "Unsupported opcode", ct);
                        return;
                }

                if (!fin) continue;

                var payloadBytes = messageBuffer.ToArray();
                messageBuffer.SetLength(0);
                messageOpcode = -1;

                var clipFrame = ClipFrame.Deserialize(payloadBytes);
                if (clipFrame == null) continue;

                if (!authed)
                {
                    if (clipFrame.Type == FrameType.Auth &&
                        Encoding.UTF8.GetString(clipFrame.Payload) == _token)
                    {
                        authed = true;
                        var previous = Interlocked.Exchange(ref _activeSession, session);
                        if (previous != null && previous != session)
                        {
                            previous.Dispose();
                        }
                        ConnectionStateChanged?.Invoke(session.Channel);
                    }
                    else
                    {
                        await CloseWithCodeAsync(session, 1008, "Bad Token", ct);
                        return;
                    }
                    continue;
                }

                if (clipFrame.Type is FrameType.Text or FrameType.Image or FrameType.FilePause or FrameType.FileAbort)
                {
                    FrameReceived?.Invoke(clipFrame);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 正常取消
        }
        catch (Exception ex) when (ex is IOException or SocketException or ObjectDisposedException)
        {
            // 客户端正常或网络断开
        }
        catch (Exception ex)
        {
            AppLogger.LogError("LanWebSocketServer.HandleClientAsync", ex);
        }
        finally
        {
            if (session != null && Interlocked.CompareExchange(ref _activeSession, null, session) == session)
            {
                ConnectionStateChanged?.Invoke(ChannelKind.None);
            }
            session?.Dispose();
        }
    }

    public bool PauseTransfer(string id, bool sendRemoteControl = true)
    {
        var matched = new List<TransferControl>();
        lock (_transferControlLock)
        {
            foreach (var ctrl in _activeTransfers.Values)
            {
                if (string.Equals(ctrl.TransferId, id, StringComparison.Ordinal) ||
                    string.Equals(ctrl.BatchId, id, StringComparison.Ordinal))
                {
                    ctrl.PauseRequested = true;
                    matched.Add(ctrl);
                }
            }
        }
        foreach (var ctrl in matched)
        {
            try { ctrl.Cts.Cancel(); } catch { }
        }
        if (sendRemoteControl && IsConnected)
        {
            var json = JsonSerializer.Serialize(new { transferId = id, batchId = id });
            _ = SendAsync(ClipFrame.CreateFilePause(json));
        }
        return matched.Count > 0;
    }

    public bool CancelTransfer(string id, bool sendRemoteControl = true)
    {
        var matched = new List<TransferControl>();
        lock (_transferControlLock)
        {
            foreach (var ctrl in _activeTransfers.Values)
            {
                if (string.Equals(ctrl.TransferId, id, StringComparison.Ordinal) ||
                    string.Equals(ctrl.BatchId, id, StringComparison.Ordinal))
                {
                    ctrl.CancelRequested = true;
                    matched.Add(ctrl);
                }
            }
        }
        foreach (var ctrl in matched)
        {
            try { ctrl.Cts.Cancel(); } catch { }
        }
        lock (_outgoingLock)
        {
            var toRemove = _outgoingFiles
                .Where(kv => string.Equals(kv.Key, id, StringComparison.Ordinal) ||
                             string.Equals(kv.Value.Batch.BatchId, id, StringComparison.Ordinal))
                .Select(kv => kv.Key)
                .ToList();
            foreach (var key in toRemove) _outgoingFiles.Remove(key);
            _outgoingBatches.Remove(id);
        }
        if (sendRemoteControl && IsConnected)
        {
            _ = SendAsync(ClipFrame.CreateFileAbort(id));
        }
        return matched.Count > 0;
    }

    private TransferControl RegisterTransfer(string transferId, string batchId, CancellationToken parentCt)
    {
        var ctrl = new TransferControl(transferId, batchId, CancellationTokenSource.CreateLinkedTokenSource(parentCt));
        lock (_transferControlLock)
        {
            _activeTransfers[transferId] = ctrl;
        }
        return ctrl;
    }

    private void UnregisterTransfer(string transferId, TransferControl ctrl)
    {
        lock (_transferControlLock)
        {
            if (_activeTransfers.TryGetValue(transferId, out var current) && ReferenceEquals(current, ctrl))
            {
                _activeTransfers.Remove(transferId);
            }
        }
        ctrl.Cts.Dispose();
    }

    public async Task<bool> OfferFilesToPhoneAsync(IReadOnlyList<string> filePaths, string? existingBatchId = null)
    {
        if (!IsConnected || filePaths.Count == 0) return false;

        var validInfos = new List<FileInfo>();
        foreach (var rawPath in filePaths)
        {
            if (string.IsNullOrWhiteSpace(rawPath) || !File.Exists(rawPath)) continue;
            validInfos.Add(new FileInfo(rawPath));
        }

        if (validInfos.Count == 0) return false;

        var batchId = string.IsNullOrWhiteSpace(existingBatchId) ? Guid.NewGuid().ToString("N") : existingBatchId;
        var totalBatchBytes = validInfos.Sum(f => f.Length);
        var batch = new OutgoingBatch(batchId, validInfos.Count, totalBatchBytes);
        var offerItems = new List<object>(validInfos.Count);
        var now = DateTime.UtcNow;

        lock (_outgoingLock)
        {
            var stale = _outgoingFiles.Where(kv => kv.Value.ExpiresAt < now).Select(kv => kv.Key).ToList();
            foreach (var key in stale) _outgoingFiles.Remove(key);

            _outgoingBatches[batchId] = batch;
            for (int i = 0; i < validInfos.Count; i++)
            {
                var info = validInfos[i];
                var id = $"{batchId}_{i}";
                _outgoingFiles[id] = new OutgoingFileEntry(
                    info.FullName,
                    info.Name,
                    info.Length,
                    i,
                    batch,
                    now.AddHours(24));
                offerItems.Add(new
                {
                    id,
                    name = info.Name,
                    size = info.Length,
                    mime = GuessMimeType(info.Extension)
                });
            }
        }

        var json = JsonSerializer.Serialize(new
        {
            batchId,
            resume = !string.IsNullOrWhiteSpace(existingBatchId),
            files = offerItems
        });
        var sent = await SendAsync(ClipFrame.CreateFileOffer(json));
        if (sent)
        {
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: false,
                Stage: TransferStage.Started,
                FileName: validInfos[0].Name,
                FileIndex: 0,
                TotalFiles: validInfos.Count,
                TransferredBytes: 0,
                TotalBytes: totalBatchBytes,
                TransferId: $"{batchId}_0",
                LocalPath: validInfos[0].FullName));
        }
        return sent;
    }

    public async Task<bool> ResumeOutgoingBatchAsync(string batchIdOrTransferId)
    {
        if (!IsConnected || string.IsNullOrWhiteSpace(batchIdOrTransferId)) return false;
        List<OutgoingFileEntry> entries;
        lock (_outgoingLock)
        {
            entries = _outgoingFiles.Values
                .Where(e => string.Equals(e.Batch.BatchId, batchIdOrTransferId, StringComparison.Ordinal) ||
                            string.Equals($"{e.Batch.BatchId}_{e.FileIndex}", batchIdOrTransferId, StringComparison.Ordinal))
                .OrderBy(e => e.FileIndex)
                .ToList();
        }
        if (entries.Count == 0) return false;
        var batch = entries[0].Batch;
        var paths = entries.Select(e => e.FullPath).ToList();
        return await OfferFilesToPhoneAsync(paths, batch.BatchId);
    }

    private async Task HandleFileDownloadAsync(
        NetworkStream stream,
        Dictionary<string, string> headers,
        string fileId,
        CancellationToken ct)
    {
        if (!headers.TryGetValue("X-ClipBridge-Token", out var reqToken) ||
            !string.Equals(reqToken.Trim(), _token, StringComparison.Ordinal))
        {
            await WriteHttpResponseAsync(stream, "401 Unauthorized", "Invalid token", ct);
            return;
        }

        OutgoingFileEntry? entry = null;
        lock (_outgoingLock)
        {
            if (_outgoingFiles.TryGetValue(fileId, out var found) && found.ExpiresAt >= DateTime.UtcNow)
            {
                entry = found;
            }
        }

        if (entry == null || string.IsNullOrEmpty(entry.FullPath) || !File.Exists(entry.FullPath))
        {
            await WriteHttpResponseAsync(stream, "404 Not Found", "File not found or expired", ct);
            return;
        }

        var batch = entry.Batch;
        var batchCompletedBefore = Interlocked.Read(ref batch.CompletedBytes);
        long startOffset = 0;
        long sentForFile = 0;
        var ctrl = RegisterTransfer(fileId, batch.BatchId, ct);

        try
        {
            var info = new FileInfo(entry.FullPath);
            if (headers.TryGetValue("Range", out var rangeHeader) &&
                TryParseRangeStart(rangeHeader, info.Length, out var parsedOffset))
            {
                startOffset = parsedOffset;
            }

            if (startOffset >= info.Length && info.Length > 0)
            {
                // 客户端已完整持有文件，直接返回 206 0 字节完成
                var doneHeader =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    $"Content-Range: bytes {info.Length - 1}-{info.Length - 1}/{info.Length}\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(doneHeader), ctrl.Cts.Token);
                await stream.FlushAsync(ctrl.Cts.Token);
            }
            else
            {
                var remaining = Math.Max(0, info.Length - startOffset);
                var header = startOffset > 0
                    ? "HTTP/1.1 206 Partial Content\r\n" +
                      "Content-Type: application/octet-stream\r\n" +
                      "Accept-Ranges: bytes\r\n" +
                      $"Content-Range: bytes {startOffset}-{info.Length - 1}/{info.Length}\r\n" +
                      $"Content-Length: {remaining}\r\n" +
                      "Connection: close\r\n\r\n"
                    : "HTTP/1.1 200 OK\r\n" +
                      "Content-Type: application/octet-stream\r\n" +
                      "Accept-Ranges: bytes\r\n" +
                      $"Content-Length: {info.Length}\r\n" +
                      "Connection: close\r\n\r\n";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(header), ctrl.Cts.Token);

                await using var fs = new FileStream(
                    entry.FullPath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite,
                    UploadBufferSize,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);

                if (startOffset > 0)
                {
                    fs.Seek(startOffset, SeekOrigin.Begin);
                }

                var buffer = new byte[UploadBufferSize];
                long lastEmitTick = 0;
                while (true)
                {
                    int read = await fs.ReadAsync(buffer, ctrl.Cts.Token);
                    if (read <= 0) break;
                    await stream.WriteAsync(buffer.AsMemory(0, read), ctrl.Cts.Token);
                    sentForFile += read;

                    var nowTick = Environment.TickCount64;
                    if (nowTick - lastEmitTick >= 150)
                    {
                        lastEmitTick = nowTick;
                        var totalSent = batchCompletedBefore + startOffset + sentForFile;
                        var elapsedSec = batch.Clock.Elapsed.TotalSeconds;
                        var speed = elapsedSec >= 0.2 ? (startOffset + sentForFile) / elapsedSec : 0;
                        TransferProgress?.Invoke(new TransferProgressInfo(
                            TransferKey: batch.BatchId,
                            Direction: TransferDirection.Send,
                            ViaBluetooth: false,
                            Stage: TransferStage.InProgress,
                            FileName: entry.FileName,
                            FileIndex: entry.FileIndex,
                            TotalFiles: batch.TotalFiles,
                            TransferredBytes: totalSent,
                            TotalBytes: batch.TotalBytes,
                            BytesPerSecond: speed,
                            TransferId: fileId,
                            LocalPath: entry.FullPath));
                    }
                }
                await stream.FlushAsync(ctrl.Cts.Token);
            }

            var newCompletedBytes = Interlocked.Add(ref batch.CompletedBytes, info.Length);
            var newCompletedFiles = Interlocked.Increment(ref batch.CompletedFiles);
            var doneElapsed = batch.Clock.Elapsed.TotalSeconds;
            var doneSpeed = doneElapsed >= 0.2 ? newCompletedBytes / doneElapsed : 0;

            if (newCompletedFiles >= batch.TotalFiles)
            {
                var summary = batch.TotalFiles == 1
                    ? $"已发送「{entry.FileName}」到 OPPO Find X8"
                    : $"已发送 {batch.TotalFiles} 个文件到 OPPO Find X8";
                TransferProgress?.Invoke(new TransferProgressInfo(
                    TransferKey: batch.BatchId,
                    Direction: TransferDirection.Send,
                    ViaBluetooth: false,
                    Stage: TransferStage.Completed,
                    FileName: entry.FileName,
                    FileIndex: entry.FileIndex,
                    TotalFiles: batch.TotalFiles,
                    TransferredBytes: batch.TotalBytes,
                    TotalBytes: batch.TotalBytes,
                    BytesPerSecond: doneSpeed,
                    Message: summary,
                    TransferId: fileId,
                    LocalPath: entry.FullPath));
            }
            else
            {
                TransferProgress?.Invoke(new TransferProgressInfo(
                    TransferKey: batch.BatchId,
                    Direction: TransferDirection.Send,
                    ViaBluetooth: false,
                    Stage: TransferStage.InProgress,
                    FileName: entry.FileName,
                    FileIndex: entry.FileIndex,
                    TotalFiles: batch.TotalFiles,
                    TransferredBytes: newCompletedBytes,
                    TotalBytes: batch.TotalBytes,
                    BytesPerSecond: doneSpeed,
                    TransferId: fileId,
                    LocalPath: entry.FullPath));
            }
        }
        catch (Exception ex) when (ex is IOException or SocketException or OperationCanceledException)
        {
            var stage = ctrl.CancelRequested
                ? TransferStage.Cancelled
                : (ctrl.PauseRequested ? TransferStage.Paused : TransferStage.Paused);
            var msg = ctrl.CancelRequested
                ? "已取消发送"
                : (ctrl.PauseRequested ? "已暂停发送，可随时继续" : "连接中断，已保留进度可继续");
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batch.BatchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: false,
                Stage: stage,
                FileName: entry.FileName,
                FileIndex: entry.FileIndex,
                TotalFiles: batch.TotalFiles,
                TransferredBytes: batchCompletedBefore + startOffset + sentForFile,
                TotalBytes: batch.TotalBytes,
                Message: msg,
                TransferId: fileId,
                LocalPath: entry.FullPath));
        }
        catch (Exception ex)
        {
            AppLogger.LogError("LanWebSocketServer.HandleFileDownloadAsync", ex);
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: batch.BatchId,
                Direction: TransferDirection.Send,
                ViaBluetooth: false,
                Stage: TransferStage.Failed,
                FileName: entry.FileName,
                FileIndex: entry.FileIndex,
                TotalFiles: batch.TotalFiles,
                TransferredBytes: batchCompletedBefore + startOffset + sentForFile,
                TotalBytes: batch.TotalBytes,
                Message: $"文件发送失败：{ex.Message}",
                TransferId: fileId,
                LocalPath: entry.FullPath));
        }
        finally
        {
            UnregisterTransfer(fileId, ctrl);
        }
    }

    private static bool TryParseRangeStart(string rangeHeader, long totalLength, out long offset)
    {
        offset = 0;
        if (string.IsNullOrWhiteSpace(rangeHeader)) return false;
        var trimmed = rangeHeader.Trim();
        if (!trimmed.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase)) return false;
        var spec = trimmed["bytes=".Length..].Trim();
        var dash = spec.IndexOf('-');
        if (dash <= 0) return false;
        var startStr = spec[..dash].Trim();
        if (!long.TryParse(startStr, out var parsed) || parsed < 0) return false;
        offset = Math.Min(parsed, totalLength);
        return offset > 0;
    }

    private async Task HandleUploadStatusAsync(
        NetworkStream stream,
        Dictionary<string, string> headers,
        string query,
        CancellationToken ct)
    {
        if (!headers.TryGetValue("X-ClipBridge-Token", out var reqToken) ||
            !string.Equals(reqToken.Trim(), _token, StringComparison.Ordinal))
        {
            await WriteHttpResponseAsync(stream, "401 Unauthorized", "Invalid token", ct);
            return;
        }

        var transferId = GetQueryParam(query, "transferId");
        var saveDir = _getSaveDirectory();
        if (string.IsNullOrWhiteSpace(saveDir)) saveDir = AppConfig.GetDefaultSaveDirectory();
        long received = 0;
        bool exists = false;
        if (!string.IsNullOrWhiteSpace(transferId))
        {
            var partPath = TransferManager.GetPartFilePath(saveDir, transferId);
            if (File.Exists(partPath))
            {
                received = new FileInfo(partPath).Length;
                exists = true;
            }
        }

        var json = JsonSerializer.Serialize(new { transferId = transferId ?? "", receivedBytes = received, exists });
        await WriteJsonResponseAsync(stream, "200 OK", json, ct);
    }

    private static string? GetQueryParam(string query, string key)
    {
        if (string.IsNullOrEmpty(query)) return null;
        var trimmed = query.TrimStart('?');
        foreach (var part in trimmed.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var eq = part.IndexOf('=');
            if (eq <= 0) continue;
            var name = Uri.UnescapeDataString(part[..eq]);
            if (string.Equals(name, key, StringComparison.OrdinalIgnoreCase))
            {
                return Uri.UnescapeDataString(part[(eq + 1)..]);
            }
        }
        return null;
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

    private async Task HandleFileUploadAsync(
        NetworkStream stream,
        Dictionary<string, string> headers,
        CancellationToken ct)
    {
        if (!headers.TryGetValue("X-ClipBridge-Token", out var reqToken) ||
            !string.Equals(reqToken.Trim(), _token, StringComparison.Ordinal))
        {
            await WriteHttpResponseAsync(stream, "401 Unauthorized", "Invalid token", ct);
            return;
        }

        bool isChunked = headers.TryGetValue("Transfer-Encoding", out var te) &&
                         te.Contains("chunked", StringComparison.OrdinalIgnoreCase);

        long contentLength = -1;
        if (!isChunked)
        {
            if (!headers.TryGetValue("Content-Length", out var lenStr) ||
                !long.TryParse(lenStr.Trim(), out contentLength) ||
                contentLength < 0)
            {
                await WriteHttpResponseAsync(stream, "411 Length Required", "Missing Content-Length", ct);
                return;
            }
        }

        if (headers.TryGetValue("Expect", out var expect) &&
            expect.Contains("100-continue", StringComparison.OrdinalIgnoreCase))
        {
            var cont = Encoding.ASCII.GetBytes("HTTP/1.1 100 Continue\r\n\r\n");
            await stream.WriteAsync(cont, ct);
            await stream.FlushAsync(ct);
        }

        headers.TryGetValue("X-File-Name", out var rawName);
        var sanitizedName = SanitizeFileName(rawName);
        headers.TryGetValue("X-Batch-Id", out var batchId);
        headers.TryGetValue("X-Transfer-Id", out var rawTransferId);
        var transferId = string.IsNullOrWhiteSpace(rawTransferId)
            ? (!string.IsNullOrWhiteSpace(batchId) ? $"{batchId}_{Guid.NewGuid():N}" : Guid.NewGuid().ToString("N"))
            : TransferManager.SanitizeId(rawTransferId.Trim());
        long resumeOffset = headers.TryGetValue("X-File-Offset", out var offStr) && long.TryParse(offStr.Trim(), out var parsedOff) && parsedOff > 0 ? parsedOff : 0;
        long declaredFileSize = headers.TryGetValue("X-File-Size", out var fsStr) && long.TryParse(fsStr.Trim(), out var parsedFs) && parsedFs > 0 ? parsedFs : -1;
        int batchIndex = headers.TryGetValue("X-Batch-Index", out var idxStr) && int.TryParse(idxStr, out var idx) ? idx : 0;
        int batchTotal = headers.TryGetValue("X-Batch-Total", out var totStr) && int.TryParse(totStr, out var tot) ? Math.Max(1, tot) : 1;
        long fullFileSize = declaredFileSize > 0 ? declaredFileSize : (contentLength >= 0 ? resumeOffset + contentLength : -1);
        long batchTotalBytes = headers.TryGetValue("X-Batch-Total-Bytes", out var btbStr) && long.TryParse(btbStr, out var btb) && btb > 0
            ? btb
            : (batchTotal == 1 ? fullFileSize : -1);
        var transferKey = !string.IsNullOrWhiteSpace(batchId) ? batchId : transferId;

        var (batchClock, batchCompletedBefore, resolvedBatchTotalBytes) = BeginReceiveBatchProgress(
            batchId, batchTotal, batchTotalBytes);
        var totalExpectedBytes = resolvedBatchTotalBytes > 0 ? resolvedBatchTotalBytes : fullFileSize;

        var saveDir = _getSaveDirectory();
        if (string.IsNullOrWhiteSpace(saveDir))
        {
            saveDir = AppConfig.GetDefaultSaveDirectory();
        }
        Directory.CreateDirectory(saveDir);
        var partPath = TransferManager.GetPartFilePath(saveDir, transferId);

        if (batchIndex == 0 || batchTotal == 1)
        {
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: transferKey,
                Direction: TransferDirection.Receive,
                ViaBluetooth: false,
                Stage: TransferStage.Started,
                FileName: sanitizedName,
                FileIndex: batchIndex,
                TotalFiles: batchTotal,
                TransferredBytes: batchCompletedBefore + resumeOffset,
                TotalBytes: totalExpectedBytes,
                TransferId: transferId,
                PartPath: partPath));
        }

        string? finalPath = null;
        FileStream? fileStream = null;
        var completed = false;
        long receivedForFile = resumeOffset;
        long lastEmitTick = 0;
        var ctrl = RegisterTransfer(transferId, transferKey, ct);

        void OnBytesReceived(long chunkTotalBytes)
        {
            receivedForFile = resumeOffset + chunkTotalBytes;
            var nowTick = Environment.TickCount64;
            if (nowTick - lastEmitTick < 150) return;
            lastEmitTick = nowTick;

            var transferred = resolvedBatchTotalBytes > 0 ? batchCompletedBefore + receivedForFile : receivedForFile;
            var elapsedSec = batchClock.Elapsed.TotalSeconds;
            var speed = elapsedSec >= 0.2 ? chunkTotalBytes / elapsedSec : 0;
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: transferKey,
                Direction: TransferDirection.Receive,
                ViaBluetooth: false,
                Stage: TransferStage.InProgress,
                FileName: sanitizedName,
                FileIndex: batchIndex,
                TotalFiles: batchTotal,
                TransferredBytes: transferred,
                TotalBytes: totalExpectedBytes,
                BytesPerSecond: speed,
                TransferId: transferId,
                PartPath: partPath));
        }

        try
        {
            var canAppend = resumeOffset > 0 && File.Exists(partPath) && new FileInfo(partPath).Length == resumeOffset;
            if (!canAppend)
            {
                resumeOffset = 0;
                receivedForFile = 0;
                fileStream = new FileStream(
                    partPath,
                    FileMode.Create,
                    FileAccess.Write,
                    FileShare.None,
                    UploadBufferSize,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);
            }
            else
            {
                fileStream = new FileStream(
                    partPath,
                    FileMode.Append,
                    FileAccess.Write,
                    FileShare.None,
                    UploadBufferSize,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);
            }

            if (isChunked)
            {
                var written = await CopyChunkedBodyAsync(stream, fileStream, OnBytesReceived, ctrl.Cts.Token);
                receivedForFile = resumeOffset + written;
            }
            else
            {
                var written = await CopyFixedLengthBodyAsync(stream, fileStream, contentLength, OnBytesReceived, ctrl.Cts.Token);
                receivedForFile = resumeOffset + written;
            }

            await fileStream.FlushAsync(ctrl.Cts.Token);
            await fileStream.DisposeAsync();
            fileStream = null;

            finalPath = AllocateUniqueFilePath(saveDir, sanitizedName);
            File.Move(partPath, finalPath, overwrite: false);
            completed = true;

            await WriteHttpResponseAsync(stream, "200 OK", "OK", ct);

            CompleteBatchFile(batchId, batchIndex, batchTotal, finalPath, receivedForFile);
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: transferKey,
                Direction: TransferDirection.Receive,
                ViaBluetooth: false,
                Stage: TransferStage.Completed,
                FileName: sanitizedName,
                FileIndex: batchIndex,
                TotalFiles: batchTotal,
                TransferredBytes: totalExpectedBytes > 0 ? totalExpectedBytes : receivedForFile,
                TotalBytes: totalExpectedBytes > 0 ? totalExpectedBytes : receivedForFile,
                Message: $"已接收「{sanitizedName}」",
                TransferId: transferId,
                LocalPath: finalPath));
        }
        catch (Exception ex) when (ex is IOException or SocketException or OperationCanceledException)
        {
            var stage = ctrl.CancelRequested ? TransferStage.Cancelled : TransferStage.Paused;
            var msg = ctrl.CancelRequested
                ? "已取消接收，临时文件已清理"
                : (ctrl.PauseRequested ? "已暂停接收，进度已保留" : "连接中断，已保留断点可继续");
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: transferKey,
                Direction: TransferDirection.Receive,
                ViaBluetooth: false,
                Stage: stage,
                FileName: sanitizedName,
                FileIndex: batchIndex,
                TotalFiles: batchTotal,
                TransferredBytes: resolvedBatchTotalBytes > 0 ? batchCompletedBefore + receivedForFile : receivedForFile,
                TotalBytes: totalExpectedBytes,
                Message: msg,
                TransferId: transferId,
                PartPath: ctrl.CancelRequested ? null : partPath));
        }
        catch (Exception ex)
        {
            AppLogger.LogError("LanWebSocketServer.HandleFileUploadAsync", ex);
            TransferProgress?.Invoke(new TransferProgressInfo(
                TransferKey: transferKey,
                Direction: TransferDirection.Receive,
                ViaBluetooth: false,
                Stage: TransferStage.Failed,
                FileName: sanitizedName,
                FileIndex: batchIndex,
                TotalFiles: batchTotal,
                TransferredBytes: resolvedBatchTotalBytes > 0 ? batchCompletedBefore + receivedForFile : receivedForFile,
                TotalBytes: totalExpectedBytes,
                Message: $"文件接收失败：{ex.Message}",
                TransferId: transferId,
                PartPath: partPath));
            try { await WriteHttpResponseAsync(stream, "500 Internal Server Error", "Upload failed", ct); } catch { }
        }
        finally
        {
            var shouldDeletePart = ctrl.CancelRequested;
            UnregisterTransfer(transferId, ctrl);
            if (fileStream != null)
            {
                try { await fileStream.DisposeAsync(); } catch { }
            }
            if (!completed && shouldDeletePart && File.Exists(partPath))
            {
                try { File.Delete(partPath); } catch { }
            }
        }
    }

    private static async Task<long> CopyFixedLengthBodyAsync(
        NetworkStream input,
        FileStream output,
        long contentLength,
        Action<long>? onProgress,
        CancellationToken ct)
    {
        var buffer = new byte[UploadBufferSize];
        long remaining = contentLength;
        long totalRead = 0;
        while (remaining > 0)
        {
            int toRead = (int)Math.Min(buffer.Length, remaining);
            int read = await input.ReadAsync(buffer.AsMemory(0, toRead), ct);
            if (read == 0)
            {
                throw new EndOfStreamException("Client disconnected before upload completed.");
            }
            await output.WriteAsync(buffer.AsMemory(0, read), ct);
            remaining -= read;
            totalRead += read;
            onProgress?.Invoke(totalRead);
        }
        return totalRead;
    }

    private static async Task<long> CopyChunkedBodyAsync(
        NetworkStream input,
        FileStream output,
        Action<long>? onProgress,
        CancellationToken ct)
    {
        var buffer = new byte[UploadBufferSize];
        long totalRead = 0;
        while (true)
        {
            var sizeLine = await ReadAsciiLineAsync(input, ct)
                ?? throw new EndOfStreamException("Unexpected EOF reading chunk size.");
            var semi = sizeLine.IndexOf(';');
            var hex = (semi >= 0 ? sizeLine[..semi] : sizeLine).Trim();
            if (!long.TryParse(hex, System.Globalization.NumberStyles.HexNumber, null, out long chunkSize) || chunkSize < 0)
            {
                throw new InvalidDataException($"Invalid chunk size: {sizeLine}");
            }

            if (chunkSize == 0)
            {
                // 跳过尾部 CRLF 及可选 trailer headers
                while (true)
                {
                    var trailer = await ReadAsciiLineAsync(input, ct);
                    if (string.IsNullOrEmpty(trailer)) break;
                }
                break;
            }

            long remaining = chunkSize;
            while (remaining > 0)
            {
                int toRead = (int)Math.Min(buffer.Length, remaining);
                int read = await input.ReadAsync(buffer.AsMemory(0, toRead), ct);
                if (read == 0) throw new EndOfStreamException("Unexpected EOF inside chunk.");
                await output.WriteAsync(buffer.AsMemory(0, read), ct);
                remaining -= read;
                totalRead += read;
                onProgress?.Invoke(totalRead);
            }

            // 读取块末尾的 \r\n
            var crlf = new byte[2];
            if (!await ReadExactAsync(input, crlf, ct))
            {
                throw new EndOfStreamException("Unexpected EOF after chunk.");
            }
        }
        return totalRead;
    }

    private static async Task<string?> ReadAsciiLineAsync(NetworkStream stream, CancellationToken ct)
    {
        var bytes = new List<byte>(64);
        var one = new byte[1];
        while (bytes.Count < 4096)
        {
            int read = await stream.ReadAsync(one.AsMemory(0, 1), ct);
            if (read == 0) return null;
            if (one[0] == '\n')
            {
                if (bytes.Count > 0 && bytes[^1] == '\r')
                {
                    bytes.RemoveAt(bytes.Count - 1);
                }
                return Encoding.ASCII.GetString(bytes.ToArray());
            }
            bytes.Add(one[0]);
        }
        throw new InvalidDataException("HTTP line too long.");
    }

    private string AllocateUniqueFilePath(string saveDir, string sanitizedName)
    {
        var stem = Path.GetFileNameWithoutExtension(sanitizedName);
        var ext = Path.GetExtension(sanitizedName);
        if (string.IsNullOrWhiteSpace(stem))
        {
            stem = "shared_file";
        }

        lock (_fileLock)
        {
            for (int i = 0; i < 10000; i++)
            {
                var fileName = i == 0 ? $"{stem}{ext}" : $"{stem} ({i}){ext}";
                var fullPath = Path.Combine(saveDir, fileName);
                if (!File.Exists(fullPath)) return fullPath;
            }
        }

        return Path.Combine(saveDir, $"{stem}_{Guid.NewGuid():N}{ext}");
    }

    private static string SanitizeFileName(string? rawHeader)
    {
        var decoded = string.Empty;
        if (!string.IsNullOrWhiteSpace(rawHeader))
        {
            try
            {
                decoded = Uri.UnescapeDataString(rawHeader.Trim());
            }
            catch
            {
                decoded = rawHeader.Trim();
            }
        }

        // 防路径穿越：只取最后一级文件名，剔除目录分隔符
        var lastSlash = Math.Max(decoded.LastIndexOf('/'), decoded.LastIndexOf('\\'));
        if (lastSlash >= 0)
        {
            decoded = decoded[(lastSlash + 1)..];
        }

        var invalidChars = Path.GetInvalidFileNameChars();
        var sb = new StringBuilder(decoded.Length);
        foreach (var ch in decoded)
        {
            sb.Append(Array.IndexOf(invalidChars, ch) >= 0 || char.IsControl(ch) ? '_' : ch);
        }

        var cleaned = sb.ToString().Trim().TrimEnd('.');
        if (string.IsNullOrWhiteSpace(cleaned) || cleaned is "." or "..")
        {
            return $"shared_{DateTime.Now:yyyyMMdd_HHmmss}.bin";
        }

        return cleaned.Length > 180 ? cleaned[..180] : cleaned;
    }

    private (Stopwatch Clock, long CompletedBytes, long BatchTotalBytes) BeginReceiveBatchProgress(
        string? batchId,
        int batchTotal,
        long batchTotalBytes)
    {
        if (batchTotal <= 1 || string.IsNullOrWhiteSpace(batchId))
        {
            return (Stopwatch.StartNew(), 0L, batchTotalBytes);
        }

        lock (_batchLock)
        {
            if (!_batches.TryGetValue(batchId, out var batch))
            {
                batch = new UploadBatch(batchTotal, batchTotalBytes);
                _batches[batchId] = batch;
            }
            else if (batchTotalBytes > 0 && batch.TotalBytes <= 0)
            {
                batch.TotalBytes = batchTotalBytes;
            }

            batch.UpdatedAt = DateTime.UtcNow;
            return (batch.Clock, batch.CompletedBytes, batch.TotalBytes);
        }
    }

    private void CompleteBatchFile(string? batchId, int batchIndex, int batchTotal, string filePath, long fileBytes)
    {
        if (batchTotal <= 1 || string.IsNullOrWhiteSpace(batchId))
        {
            FilesReceived?.Invoke(new[] { filePath });
            return;
        }

        List<string>? readyFiles = null;
        lock (_batchLock)
        {
            // 清理超过 30 分钟的陈旧未完成批次
            var expireCutoff = DateTime.UtcNow.AddMinutes(-30);
            var staleKeys = _batches.Where(kv => kv.Value.UpdatedAt < expireCutoff).Select(kv => kv.Key).ToList();
            foreach (var key in staleKeys) _batches.Remove(key);

            if (!_batches.TryGetValue(batchId, out var batch))
            {
                batch = new UploadBatch(batchTotal, -1);
                _batches[batchId] = batch;
            }

            batch.UpdatedAt = DateTime.UtcNow;
            batch.CompletedBytes += Math.Max(0, fileBytes);
            batch.Items.Add((batchIndex, filePath));

            if (batch.Items.Count >= batch.Total)
            {
                readyFiles = batch.Items.OrderBy(x => x.Index).Select(x => x.Path).ToList();
                _batches.Remove(batchId);
            }
        }

        if (readyFiles is { Count: > 0 })
        {
            FilesReceived?.Invoke(readyFiles);
        }
    }

    private static async Task<HttpRequestHead?> TryReadHttpRequestAsync(NetworkStream stream, CancellationToken ct)
    {
        var headerBytes = new List<byte>(1024);
        var single = new byte[1];
        const int maxHeaderBytes = 16 * 1024;

        while (headerBytes.Count < maxHeaderBytes)
        {
            int read = await stream.ReadAsync(single.AsMemory(0, 1), ct);
            if (read == 0) return null;
            headerBytes.Add(single[0]);

            int count = headerBytes.Count;
            if (count >= 4 &&
                headerBytes[count - 4] == '\r' &&
                headerBytes[count - 3] == '\n' &&
                headerBytes[count - 2] == '\r' &&
                headerBytes[count - 1] == '\n')
            {
                break;
            }
        }

        if (headerBytes.Count >= maxHeaderBytes) return null;

        var requestText = Encoding.ASCII.GetString(headerBytes.ToArray());
        var lines = requestText.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length == 0) return null;

        var parts = lines[0].Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length < 2) return null;

        var method = parts[0];
        var rawTarget = parts[1];
        var queryIdx = rawTarget.IndexOf('?');
        var path = queryIdx >= 0 ? rawTarget[..queryIdx] : rawTarget;
        var query = queryIdx >= 0 ? rawTarget[(queryIdx + 1)..] : string.Empty;

        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        for (int i = 1; i < lines.Length; i++)
        {
            var idx = lines[i].IndexOf(':');
            if (idx <= 0) continue;
            var name = lines[i][..idx].Trim();
            var value = lines[i][(idx + 1)..].Trim();
            headers[name] = value;
        }

        return new HttpRequestHead(method, path, query, headers);
    }

    private static async Task<bool> TryCompleteWebSocketHandshakeAsync(
        NetworkStream stream,
        Dictionary<string, string> headers,
        CancellationToken ct)
    {
        var hasUpgrade = headers.TryGetValue("Upgrade", out var upgrade) &&
                         upgrade.Contains("websocket", StringComparison.OrdinalIgnoreCase);
        var hasConnectionUpgrade = headers.TryGetValue("Connection", out var conn) &&
                                   conn.Contains("upgrade", StringComparison.OrdinalIgnoreCase);
        headers.TryGetValue("Sec-WebSocket-Key", out var secWebSocketKey);

        if (!hasUpgrade || !hasConnectionUpgrade || string.IsNullOrEmpty(secWebSocketKey))
        {
            await WriteHttpResponseAsync(stream, "400 Bad Request", "Bad WebSocket Request", ct);
            return false;
        }

        var acceptRaw = Encoding.ASCII.GetBytes(secWebSocketKey + WebSocketGuid);
        var acceptKey = Convert.ToBase64String(SHA1.HashData(acceptRaw));
        var response =
            "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            $"Sec-WebSocket-Accept: {acceptKey}\r\n\r\n";

        var responseBytes = Encoding.ASCII.GetBytes(response);
        await stream.WriteAsync(responseBytes, ct);
        await stream.FlushAsync(ct);
        return true;
    }

    private static async Task WriteHttpResponseAsync(
        NetworkStream stream,
        string status,
        string body,
        CancellationToken ct)
    {
        var bodyBytes = Encoding.UTF8.GetBytes(body);
        var header =
            $"HTTP/1.1 {status}\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            $"Content-Length: {bodyBytes.Length}\r\n" +
            "Connection: close\r\n\r\n";
        var headerBytes = Encoding.ASCII.GetBytes(header);
        await stream.WriteAsync(headerBytes, ct);
        if (bodyBytes.Length > 0)
        {
            await stream.WriteAsync(bodyBytes, ct);
        }
        await stream.FlushAsync(ct);
    }

    private static async Task WriteJsonResponseAsync(
        NetworkStream stream,
        string status,
        string json,
        CancellationToken ct)
    {
        var bodyBytes = Encoding.UTF8.GetBytes(json);
        var header =
            $"HTTP/1.1 {status}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            $"Content-Length: {bodyBytes.Length}\r\n" +
            "Connection: close\r\n\r\n";
        var headerBytes = Encoding.ASCII.GetBytes(header);
        await stream.WriteAsync(headerBytes, ct);
        if (bodyBytes.Length > 0)
        {
            await stream.WriteAsync(bodyBytes, ct);
        }
        await stream.FlushAsync(ct);
    }

    private static async Task<(bool fin, int opcode, byte[] payload)?> ReadWebSocketFrameAsync(
        NetworkStream stream,
        CancellationToken ct)
    {
        var header = new byte[2];
        if (!await ReadExactAsync(stream, header, ct)) return null;

        bool fin = (header[0] & 0x80) != 0;
        int opcode = header[0] & 0x0F;
        bool masked = (header[1] & 0x80) != 0;
        ulong payloadLen = (ulong)(header[1] & 0x7F);

        if (payloadLen == 126)
        {
            var ext = new byte[2];
            if (!await ReadExactAsync(stream, ext, ct)) return null;
            payloadLen = BinaryPrimitives.ReadUInt16BigEndian(ext);
        }
        else if (payloadLen == 127)
        {
            var ext = new byte[8];
            if (!await ReadExactAsync(stream, ext, ct)) return null;
            payloadLen = BinaryPrimitives.ReadUInt64BigEndian(ext);
        }

        if (payloadLen > MaxWebSocketFrameBytes)
        {
            return (true, 0x8, BuildClosePayload(1009, "Frame too large"));
        }

        byte[]? maskKey = null;
        if (masked)
        {
            maskKey = new byte[4];
            if (!await ReadExactAsync(stream, maskKey, ct)) return null;
        }

        var payload = payloadLen == 0 ? Array.Empty<byte>() : new byte[(int)payloadLen];
        if (payload.Length > 0 && !await ReadExactAsync(stream, payload, ct)) return null;

        if (masked && maskKey != null)
        {
            for (int i = 0; i < payload.Length; i++)
            {
                payload[i] ^= maskKey[i & 3];
            }
        }

        return (fin, opcode, payload);
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), ct);
            if (read == 0) return false;
            offset += read;
        }
        return true;
    }

    private async Task SendControlFrameAsync(ClientSession session, byte opcode, byte[] payload, CancellationToken ct)
    {
        if (!session.IsOpen) return;
        var trimmed = payload.Length > 125 ? payload[..125] : payload;
        await SendRawFrameAsync(session, opcode, trimmed, ct);
    }

    private async Task CloseWithCodeAsync(ClientSession session, ushort code, string reason, CancellationToken ct)
    {
        try
        {
            await SendControlFrameAsync(session, 0x8, BuildClosePayload(code, reason), ct);
        }
        catch
        {
            // 忽略关闭握手时的发送异常
        }
    }

    private static byte[] BuildClosePayload(ushort code, string reason)
    {
        var reasonBytes = Encoding.UTF8.GetBytes(reason);
        var maxReason = Math.Min(reasonBytes.Length, 123);
        var buf = new byte[2 + maxReason];
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(0, 2), code);
        if (maxReason > 0)
        {
            Buffer.BlockCopy(reasonBytes, 0, buf, 2, maxReason);
        }
        return buf;
    }

    private async Task SendRawFrameAsync(ClientSession session, byte opcode, byte[] payload, CancellationToken ct)
    {
        await _sendLock.WaitAsync(ct);
        try
        {
            if (!session.IsOpen) return;

            int headerLen = payload.Length switch
            {
                <= 125 => 2,
                <= 65535 => 4,
                _ => 10
            };

            var frame = new byte[headerLen + payload.Length];
            frame[0] = (byte)(0x80 | (opcode & 0x0F));

            if (payload.Length <= 125)
            {
                frame[1] = (byte)payload.Length;
            }
            else if (payload.Length <= 65535)
            {
                frame[1] = 126;
                BinaryPrimitives.WriteUInt16BigEndian(frame.AsSpan(2, 2), (ushort)payload.Length);
            }
            else
            {
                frame[1] = 127;
                BinaryPrimitives.WriteUInt64BigEndian(frame.AsSpan(2, 8), (ulong)payload.Length);
            }

            if (payload.Length > 0)
            {
                Buffer.BlockCopy(payload, 0, frame, headerLen, payload.Length);
            }

            await session.Stream.WriteAsync(frame, ct);
            await session.Stream.FlushAsync(ct);
        }
        finally
        {
            _sendLock.Release();
        }
    }

    public async Task<bool> SendAsync(ClipFrame frame)
    {
        var session = _activeSession;
        if (session == null || !session.IsOpen) return false;

        try
        {
            var data = frame.Serialize();
            await SendRawFrameAsync(session, 0x2, data, _cts.Token);
            return true;
        }
        catch (Exception ex)
        {
            AppLogger.LogError("LanWebSocketServer.SendAsync", ex);
            return false;
        }
    }

    public static (List<string> LanIps, List<string> MeshIps) GetCategorizedIPv4Addresses()
    {
        var lanIps = new List<string>();
        var meshIps = new List<string>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                var isVirtualNic = IsMeshInterface(ni);
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork ||
                        IPAddress.IsLoopback(ua.Address))
                    {
                        continue;
                    }

                    var ipStr = ua.Address.ToString();
                    if (IsCgnatRange(ua.Address) || isVirtualNic)
                    {
                        meshIps.Add(ipStr);
                    }
                    else
                    {
                        lanIps.Add(ipStr);
                    }
                }
            }
        }
        catch
        {
            // 回退到 DNS 主机解析
        }

        if (lanIps.Count == 0 && meshIps.Count == 0)
        {
            try
            {
                foreach (var ip in Dns.GetHostEntry(Dns.GetHostName()).AddressList)
                {
                    if (ip.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ip))
                    {
                        if (IsCgnatRange(ip)) meshIps.Add(ip.ToString());
                        else lanIps.Add(ip.ToString());
                    }
                }
            }
            catch
            {
                // 忽略网络枚举异常
            }
        }

        return (lanIps.Distinct().ToList(), meshIps.Distinct().ToList());
    }

    public static List<string> GetLocalIPv4Addresses()
    {
        var (lanIps, meshIps) = GetCategorizedIPv4Addresses();
        return lanIps.Concat(meshIps).Distinct().ToList();
    }

    private static ChannelKind ClassifyRemoteAddress(IPAddress? remoteIp)
    {
        if (remoteIp == null) return ChannelKind.Lan;
        if (remoteIp.IsIPv4MappedToIPv6)
        {
            remoteIp = remoteIp.MapToIPv4();
        }

        if (IPAddress.IsLoopback(remoteIp))
        {
            return ChannelKind.Usb;
        }

        if (IsCgnatRange(remoteIp) || IsInVirtualInterfaceSubnet(remoteIp))
        {
            return ChannelKind.Mesh;
        }

        return ChannelKind.Lan;
    }

    private static bool IsCgnatRange(IPAddress ip)
    {
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        // 100.64.0.0/10（Tailscale 等标准虚拟组网网段）
        return b[0] == 100 && (b[1] & 0xC0) == 64;
    }

    private static bool IsMeshInterface(NetworkInterface ni)
    {
        if (ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) return true;
        var text = $"{ni.Name} {ni.Description}".ToLowerInvariant();
        return text.Contains("tailscale") ||
               text.Contains("zerotier") ||
               text.Contains("wireguard") ||
               text.Contains("wintun") ||
               text.Contains("easytier") ||
               text.Contains("nebula") ||
               text.Contains("openvpn");
    }

    private static bool IsInVirtualInterfaceSubnet(IPAddress remoteIp)
    {
        if (remoteIp.AddressFamily != AddressFamily.InterNetwork) return false;
        var remoteBytes = remoteIp.GetAddressBytes();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || !IsMeshInterface(ni))
                {
                    continue;
                }

                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var localBytes = ua.Address.GetAddressBytes();
                    var maskBytes = ua.IPv4Mask?.GetAddressBytes();
                    if (maskBytes == null || maskBytes.Length != 4) continue;

                    bool sameSubnet = true;
                    for (int i = 0; i < 4; i++)
                    {
                        if ((localBytes[i] & maskBytes[i]) != (remoteBytes[i] & maskBytes[i]))
                        {
                            sameSubnet = false;
                            break;
                        }
                    }
                    if (sameSubnet) return true;
                }
            }
        }
        catch
        {
            // 忽略网卡枚举异常
        }
        return false;
    }

    private static List<IPEndPoint> GetBroadcastEndpoints()
    {
        var endpoints = new List<IPEndPoint> { new(IPAddress.Broadcast, DiscoveryPort) };
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork ||
                        IPAddress.IsLoopback(ua.Address))
                    {
                        continue;
                    }

                    var ipBytes = ua.Address.GetAddressBytes();
                    var maskBytes = ua.IPv4Mask?.GetAddressBytes();
                    if (maskBytes == null || maskBytes.Length != 4) continue;

                    var broadcastBytes = new byte[4];
                    for (int i = 0; i < 4; i++)
                    {
                        broadcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                    }
                    var directed = new IPAddress(broadcastBytes);
                    if (!directed.Equals(IPAddress.Broadcast))
                    {
                        endpoints.Add(new IPEndPoint(directed, DiscoveryPort));
                    }
                }
            }
        }
        catch
        {
            // 至少保留全局广播地址
        }

        return endpoints;
    }

    public void Dispose()
    {
        _cts.Cancel();
        try { _listener?.Stop(); } catch { }
        _activeSession?.Dispose();
    }

    private sealed record HttpRequestHead(string Method, string Path, string Query, Dictionary<string, string> Headers);

    private sealed class TransferControl(string transferId, string batchId, CancellationTokenSource cts)
    {
        public string TransferId { get; } = transferId;
        public string BatchId { get; } = batchId;
        public CancellationTokenSource Cts { get; } = cts;
        public volatile bool PauseRequested;
        public volatile bool CancelRequested;
    }

    private sealed class OutgoingBatch(string batchId, int totalFiles, long totalBytes)
    {
        public string BatchId { get; } = batchId;
        public int TotalFiles { get; } = totalFiles;
        public long TotalBytes { get; } = totalBytes;
        public Stopwatch Clock { get; } = Stopwatch.StartNew();
        public long CompletedBytes;
        public int CompletedFiles;
    }

    private sealed record OutgoingFileEntry(
        string FullPath,
        string FileName,
        long FileSize,
        int FileIndex,
        OutgoingBatch Batch,
        DateTime ExpiresAt);

    private sealed class UploadBatch(int total, long totalBytes)
    {
        public int Total { get; } = total;
        public long TotalBytes { get; set; } = totalBytes;
        public long CompletedBytes { get; set; }
        public Stopwatch Clock { get; } = Stopwatch.StartNew();
        public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
        public List<(int Index, string Path)> Items { get; } = new();
    }

    private sealed class ClientSession(TcpClient client, NetworkStream stream, ChannelKind channel) : IDisposable
    {
        private int _disposed;
        public NetworkStream Stream { get; } = stream;
        public ChannelKind Channel { get; } = channel;
        public bool IsOpen => Volatile.Read(ref _disposed) == 0 && client.Connected;

        public void Dispose()
        {
            if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
            try { Stream.Dispose(); } catch { }
            try { client.Dispose(); } catch { }
        }
    }
}
