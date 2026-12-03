using System.IO.Pipes;
using System.Text;
using System.Text.Json;

namespace ClipBridge.Win.Core;

/// <summary>
/// 本地命名管道 IPC：用于接收右键菜单、发送到、Win11 原生共享弹窗唤起时传入的文件列表或文本，
/// 并自动聚合短时间内连续到达的多选文件为同一批次发往手机。
/// </summary>
public sealed class LocalIpcServer : IDisposable
{
    public const string PipeName = "ClipBridgeWinIpc_v1";

    private readonly CancellationTokenSource _cts = new();
    private readonly object _pendingLock = new();
    private readonly List<string> _pendingFiles = new();
    private System.Threading.Timer? _flushTimer;

    public event Action<IReadOnlyList<string>>? FilesRequested;
    public event Action<string>? TextRequested;

    public void Start()
    {
        _ = Task.Run(() => ListenLoopAsync(_cts.Token));
    }

    public static bool TrySendFilesToRunningInstance(IReadOnlyList<string> filePaths)
    {
        if (filePaths.Count == 0) return false;
        return TrySendPayload(new IpcMessage("files", filePaths.ToList(), null));
    }

    public static bool TrySendTextToRunningInstance(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return false;
        return TrySendPayload(new IpcMessage("text", null, text));
    }

    private static bool TrySendPayload(IpcMessage message)
    {
        try
        {
            using var client = new NamedPipeClientStream(".", PipeName, PipeDirection.Out);
            client.Connect(1500);
            var json = JsonSerializer.Serialize(message);
            var bytes = Encoding.UTF8.GetBytes(json);
            client.Write(bytes, 0, bytes.Length);
            client.Flush();
            return true;
        }
        catch
        {
            return false;
        }
    }

    private async Task ListenLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await using var server = new NamedPipeServerStream(
                    PipeName,
                    PipeDirection.In,
                    NamedPipeServerStream.MaxAllowedServerInstances,
                    PipeTransmissionMode.Byte,
                    PipeOptions.Asynchronous);

                await server.WaitForConnectionAsync(ct);

                using var ms = new MemoryStream();
                await server.CopyToAsync(ms, ct);
                var json = Encoding.UTF8.GetString(ms.ToArray());
                var msg = JsonSerializer.Deserialize<IpcMessage>(json);
                if (msg == null) continue;

                if (msg.Kind == "files" && msg.Files is { Count: > 0 })
                {
                    EnqueueFiles(msg.Files);
                }
                else if (msg.Kind == "text" && !string.IsNullOrWhiteSpace(msg.Text))
                {
                    TextRequested?.Invoke(msg.Text);
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                AppLogger.LogError("LocalIpcServer.ListenLoopAsync", ex);
                try { await Task.Delay(300, ct); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private void EnqueueFiles(IEnumerable<string> files)
    {
        lock (_pendingLock)
        {
            foreach (var f in files)
            {
                if (!string.IsNullOrWhiteSpace(f) && File.Exists(f) && !_pendingFiles.Contains(f, StringComparer.OrdinalIgnoreCase))
                {
                    _pendingFiles.Add(f);
                }
            }

            if (_pendingFiles.Count == 0) return;

            // 聚合 350ms 内连续传入的多选右键文件为同一批次
            _flushTimer?.Dispose();
            _flushTimer = new System.Threading.Timer(_ => FlushPendingFiles(), null, 350, Timeout.Infinite);
        }
    }

    private void FlushPendingFiles()
    {
        List<string> batch;
        lock (_pendingLock)
        {
            if (_pendingFiles.Count == 0) return;
            batch = new List<string>(_pendingFiles);
            _pendingFiles.Clear();
            _flushTimer?.Dispose();
            _flushTimer = null;
        }

        FilesRequested?.Invoke(batch);
    }

    public void Dispose()
    {
        _cts.Cancel();
        lock (_pendingLock)
        {
            _flushTimer?.Dispose();
            _flushTimer = null;
        }
    }

    private sealed record IpcMessage(string Kind, List<string>? Files, string? Text);
}
