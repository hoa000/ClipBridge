using System.Text;
using ClipBridge.Win.Protocol;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;

namespace ClipBridge.Win.Transport;

public sealed class BluetoothSppServer : IDisposable
{
    public static readonly Guid ServiceUuid = Guid.Parse("8f3c6b20-9a14-4d2e-8b71-5c9e1a3f7d02");

    private readonly string _token;
    private readonly CancellationTokenSource _cts = new();
    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;
    private StreamSocket? _activeSocket;
    private Stream? _writeStream;
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    public bool IsConnected => _activeSocket != null;
    public event Action<bool>? ConnectionStateChanged;
    public event Action<ClipFrame>? FrameReceived;

    public BluetoothSppServer(string token)
    {
        _token = token;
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
        catch
        {
            // 若电脑未开启蓝牙适配器，静默跳过蓝牙服务，不影响局域网模式
        }
    }

    private async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        var socket = args.Socket;
        var authed = false;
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

                // 蓝牙兜底模式仅接收纯文本，避免大图阻塞
                if (frame.Type == FrameType.Text)
                {
                    FrameReceived?.Invoke(frame);
                }
            }
        }
        catch { }
        finally
        {
            if (_activeSocket == socket)
            {
                _activeSocket = null;
                _writeStream = null;
                ConnectionStateChanged?.Invoke(false);
            }
            socket.Dispose();
        }
    }

    public async Task<bool> SendTextAsync(ClipFrame frame)
    {
        if (frame.Type != FrameType.Text) return false;
        var stream = _writeStream;
        if (stream == null) return false;

        await _sendLock.WaitAsync();
        try
        {
            var data = frame.Serialize();
            await stream.WriteAsync(data, _cts.Token);
            await stream.FlushAsync(_cts.Token);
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

    public void Dispose()
    {
        _cts.Cancel();
        try { _provider?.StopAdvertising(); } catch { }
        _listener?.Dispose();
        _activeSocket?.Dispose();
    }
}
