using System.Buffers.Binary;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using ClipBridge.Win.Core;
using ClipBridge.Win.Protocol;

namespace ClipBridge.Win.Transport;

/// <summary>
/// 云端中转端到端加密（AES-256-GCM）与 Topic 派生工具（与 Android 端逐字节对齐）。
/// </summary>
public static class CloudRelayCrypto
{
    public const int NonceSize = 12;
    public const int TagSize = 16;

    public static byte[] DeriveAesKey(string token, string passphrase)
    {
        var secretMaterial = $"{token.Trim()}:{passphrase.Trim()}";
        return SHA256.HashData(Encoding.UTF8.GetBytes($"ClipBridge-E2EE-v1:{secretMaterial}"));
    }

    public static string DeriveTopicHash(string token, string passphrase)
    {
        var secretMaterial = $"{token.Trim()}:{passphrase.Trim()}";
        var digest = SHA256.HashData(Encoding.UTF8.GetBytes($"ClipBridge-Topic-v1:{secretMaterial}"));
        return Convert.ToHexString(digest).ToLowerInvariant()[..32];
    }

    public static (string BaseTopic, string WinToPhoneTopic, string PhoneToWinTopic) DeriveTopics(
        string token,
        string passphrase)
    {
        var hash = DeriveTopicHash(token, passphrase);
        var baseTopic = $"clipbridge/v1/{hash}";
        return (baseTopic, $"{baseTopic}/w2p", $"{baseTopic}/p2w");
    }

    /// <summary>
    /// 封装格式：[12 字节随机 Nonce] + [AES-256-GCM 密文] + [16 字节 GCM AuthTag]
    /// </summary>
    public static byte[] Encrypt(ReadOnlySpan<byte> plaintext, byte[] key, byte[]? explicitNonce = null)
    {
        var nonce = explicitNonce is { Length: NonceSize } ? explicitNonce : new byte[NonceSize];
        if (explicitNonce == null)
        {
            RandomNumberGenerator.Fill(nonce);
        }

        var output = new byte[NonceSize + plaintext.Length + TagSize];
        nonce.CopyTo(output, 0);

        using var aes = new AesGcm(key, TagSize);
        aes.Encrypt(
            nonce,
            plaintext,
            output.AsSpan(NonceSize, plaintext.Length),
            output.AsSpan(NonceSize + plaintext.Length, TagSize));
        return output;
    }

    /// <summary>
    /// 解密并校验 GCM Tag；校验失败返回 null 并静默丢弃。
    /// </summary>
    public static byte[]? Decrypt(ReadOnlySpan<byte> encrypted, byte[] key)
    {
        if (encrypted.Length < NonceSize + TagSize) return null;

        int cipherLen = encrypted.Length - NonceSize - TagSize;
        var plaintext = new byte[cipherLen];
        try
        {
            using var aes = new AesGcm(key, TagSize);
            aes.Decrypt(
                encrypted.Slice(0, NonceSize),
                encrypted.Slice(NonceSize, cipherLen),
                encrypted.Slice(NonceSize + cipherLen, TagSize),
                plaintext);
            return plaintext;
        }
        catch (CryptographicException)
        {
            return null;
        }
        catch
        {
            return null;
        }
    }
}

/// <summary>
/// 极简 MQTT 3.1.1 over WebSocket 云端加密中转客户端（零第三方依赖）。
/// </summary>
public sealed class CloudRelayClient : IDisposable
{
    public const int PublicNodeMaxPayloadBytes = 2 * 1024 * 1024;  // 公共节点 2MB
    public const int PrivateNodeMaxPayloadBytes = 10 * 1024 * 1024; // 自定义私服 10MB
    private const int KeepAliveSeconds = 45;
    private const int BrokerPingIntervalSeconds = 30;
    private const int BrokerPongTimeoutSeconds = 15;
    private const int PeerDiscoveryHeartbeatIntervalSeconds = 3; // 未发现对端时每 3 秒快速探测
    private const int PeerHeartbeatIntervalSeconds = 20; // 已在线后每 20 秒发送一次加密心跳
    private const int PeerOfflineTimeoutSeconds = 50;    // 50 秒无对端加密响应判定离线
    private const string HeartbeatPing = "ping";
    private const string HeartbeatPong = "pong";
    private const string HeartbeatBye = "bye";
    private const int MaxMqttPacketBytes = 12 * 1024 * 1024;
    private static readonly int[] BackoffSeconds = { 3, 6, 15, 30 };

    private readonly object _lifecycleLock = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    private string _relayUrl;
    private string _token;
    private string _passphrase;
    private byte[] _aesKey;
    private string _publishTopic;
    private string _subscribeTopic;

    private bool _desiredActive;
    private bool _disposed;
    private CancellationTokenSource? _loopCts;
    private ClientWebSocket? _activeSocket;
    private volatile bool _isBrokerConnected;
    private volatile bool _isConnected; // 仅当 Broker 已连且对端（Find X8）心跳在线时为 true
    private long _lastPeerSeenTick;
    private long _lastPeerPingSentTick;

    public bool IsBrokerConnected => _isBrokerConnected;
    public bool IsConnected => _isConnected;

    public bool IsPublicBroker => IsPublicBrokerUrl(_relayUrl);

    public int MaxPayloadBytes => IsPublicBroker ? PublicNodeMaxPayloadBytes : PrivateNodeMaxPayloadBytes;

    public string LimitNoticeText => IsPublicBroker
        ? "当前为云端中转，仅支持文字与 2MB 内图片，传文件请连同一 Wi-Fi 或 USB"
        : "当前为云端中转，仅支持文字与 10MB 内图片，传文件请连同一 Wi-Fi 或 USB";

    public event Action<bool>? ConnectionStateChanged;
    public event Action<ClipFrame>? FrameReceived;

    public CloudRelayClient(string relayUrl, string token, string passphrase)
    {
        _relayUrl = NormalizeRelayUrl(relayUrl);
        _token = token.Trim();
        _passphrase = passphrase.Trim();
        _aesKey = CloudRelayCrypto.DeriveAesKey(_token, _passphrase);
        (_, _publishTopic, _subscribeTopic) = CloudRelayCrypto.DeriveTopics(_token, _passphrase);
    }

    public static bool IsPublicBrokerUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return true;
        if (Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri))
        {
            return uri.Host.Contains("broker.emqx.io", StringComparison.OrdinalIgnoreCase);
        }
        return url.Contains("broker.emqx.io", StringComparison.OrdinalIgnoreCase);
    }

    private static string NormalizeRelayUrl(string? url) =>
        string.IsNullOrWhiteSpace(url) ? AppConfig.DefaultRelayUrl : url.Trim();

    public void UpdateConfig(string relayUrl, string token, string passphrase)
    {
        var normalizedUrl = NormalizeRelayUrl(relayUrl);
        var cleanToken = token.Trim();
        var cleanPass = passphrase.Trim();

        bool shouldRestart;
        lock (_lifecycleLock)
        {
            if (_disposed) return;
            var changed = !string.Equals(_relayUrl, normalizedUrl, StringComparison.Ordinal) ||
                          !string.Equals(_token, cleanToken, StringComparison.Ordinal) ||
                          !string.Equals(_passphrase, cleanPass, StringComparison.Ordinal);
            if (!changed) return;

            _relayUrl = normalizedUrl;
            _token = cleanToken;
            _passphrase = cleanPass;
            _aesKey = CloudRelayCrypto.DeriveAesKey(_token, _passphrase);
            (_, _publishTopic, _subscribeTopic) = CloudRelayCrypto.DeriveTopics(_token, _passphrase);
            shouldRestart = _desiredActive;
        }

        if (shouldRestart)
        {
            StopInternal();
            StartInternal();
        }
    }

    public void SetActive(bool active)
    {
        if (active)
        {
            StartInternal();
        }
        else
        {
            StopInternal();
        }
    }

    private void StartInternal()
    {
        CancellationTokenSource cts;
        lock (_lifecycleLock)
        {
            if (_disposed) return;
            _desiredActive = true;
            if (_loopCts != null && !_loopCts.IsCancellationRequested)
            {
                return;
            }
            _loopCts?.Dispose();
            cts = new CancellationTokenSource();
            _loopCts = cts;
        }

        _ = Task.Run(() => RunLoopAsync(cts.Token));
    }

    private void StopInternal()
    {
        CancellationTokenSource? oldCts;
        ClientWebSocket? oldSocket;
        bool wasBrokerConnected;
        bool wasConnected;
        byte[] key;
        string pubTopic;

        lock (_lifecycleLock)
        {
            _desiredActive = false;
            oldCts = _loopCts;
            _loopCts = null;
            oldSocket = _activeSocket;
            _activeSocket = null;
            wasBrokerConnected = _isBrokerConnected;
            _isBrokerConnected = false;
            wasConnected = _isConnected;
            _isConnected = false;
            Volatile.Write(ref _lastPeerSeenTick, 0L);
            Volatile.Write(ref _lastPeerPingSentTick, 0L);
            key = _aesKey;
            pubTopic = _publishTopic;
        }

        try { oldCts?.Cancel(); } catch { }
        try
        {
            if (oldSocket is { State: WebSocketState.Open })
            {
                bool locked = false;
                try
                {
                    locked = _sendLock.Wait(300);
                    using var closeCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(500));
                    if (wasBrokerConnected)
                    {
                        var byePacket = BuildEncryptedFramePacket(ClipFrame.CreateHeartbeat(HeartbeatBye), pubTopic, key);
                        oldSocket.SendAsync(byePacket, WebSocketMessageType.Binary, true, closeCts.Token)
                            .GetAwaiter().GetResult();
                    }
                    oldSocket.SendAsync(new byte[] { 0xE0, 0x00 }, WebSocketMessageType.Binary, true, closeCts.Token)
                        .GetAwaiter().GetResult();
                    oldSocket.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", closeCts.Token)
                        .GetAwaiter().GetResult();
                }
                finally
                {
                    if (locked) _sendLock.Release();
                }
            }
        }
        catch
        {
            // 忽略断开清理异常
        }
        try { oldSocket?.Dispose(); } catch { }
        try { oldCts?.Dispose(); } catch { }

        if (wasConnected)
        {
            ConnectionStateChanged?.Invoke(false);
        }
    }

    public async Task<bool> SendFrameAsync(ClipFrame frame)
    {
        if (frame.Type is not (FrameType.Text or FrameType.Image))
        {
            return false;
        }

        ClientWebSocket? ws;
        byte[] key;
        string pubTopic;
        int maxPayload;
        lock (_lifecycleLock)
        {
            if (!_isConnected || _activeSocket == null) return false;
            ws = _activeSocket;
            key = _aesKey;
            pubTopic = _publishTopic;
            maxPayload = MaxPayloadBytes;
        }

        if (frame.Payload.Length > maxPayload)
        {
            return false;
        }

        try
        {
            var plain = frame.Serialize();
            var encrypted = CloudRelayCrypto.Encrypt(plain, key);
            var mqttPacket = BuildPublishPacket(pubTopic, encrypted);
            return await SendWebSocketBinaryAsync(ws, mqttPacket, CancellationToken.None);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("CloudRelayClient.SendFrameAsync", ex);
            return false;
        }
    }

    private async Task RunLoopAsync(CancellationToken ct)
    {
        int backoffIdx = 0;

        while (!ct.IsCancellationRequested)
        {
            string url;
            string pubTopic;
            string subTopic;
            byte[] key;
            lock (_lifecycleLock)
            {
                if (_disposed || !_desiredActive) break;
                url = _relayUrl;
                pubTopic = _publishTopic;
                subTopic = _subscribeTopic;
                key = _aesKey;
            }

            if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
                (uri.Scheme != "ws" && uri.Scheme != "wss"))
            {
                AppLogger.LogInfo("CloudRelayClient", $"无效的云端中转地址：{url}");
                break;
            }

            var connectedSuccessfully = false;
            using var ws = new ClientWebSocket();
            ws.Options.AddSubProtocol("mqtt");
            ws.Options.KeepAliveInterval = TimeSpan.Zero; // 由 MQTT PINGREQ 控制保活

            using var sessionCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            try
            {
                using (var connectCts = CancellationTokenSource.CreateLinkedTokenSource(sessionCts.Token))
                {
                    connectCts.CancelAfter(TimeSpan.FromSeconds(10));
                    await ws.ConnectAsync(uri, connectCts.Token);
                }

                lock (_lifecycleLock)
                {
                    if (ct.IsCancellationRequested || !_desiredActive)
                    {
                        break;
                    }
                    _activeSocket = ws;
                }

                var clientId = $"cb_win_{Convert.ToHexString(RandomNumberGenerator.GetBytes(4)).ToLowerInvariant()}";
                var connectPacket = BuildConnectPacket(clientId, KeepAliveSeconds);
                if (!await SendWebSocketBinaryAsync(ws, connectPacket, sessionCts.Token))
                {
                    throw new IOException("发送 MQTT CONNECT 失败");
                }

                var lastActivityTick = Environment.TickCount64;
                var pendingPingTick = 0L;

                // 保活与对端在线检测定时任务（每 30 秒发 MQTT PINGREQ；每 20 秒发加密心跳，50 秒无响应判定对端离线）
                var pingTask = Task.Run(async () =>
                {
                    while (!sessionCts.Token.IsCancellationRequested)
                    {
                        await Task.Delay(TimeSpan.FromSeconds(2), sessionCts.Token);
                        if (!_isBrokerConnected) continue;

                        var now = Environment.TickCount64;

                        // 1. MQTT Broker 链路保活
                        var pingSentAt = Volatile.Read(ref pendingPingTick);
                        if (pingSentAt > 0 && now - pingSentAt > BrokerPongTimeoutSeconds * 1000L)
                        {
                            sessionCts.Cancel();
                            break;
                        }

                        var lastAct = Volatile.Read(ref lastActivityTick);
                        if (pingSentAt == 0 && now - lastAct >= BrokerPingIntervalSeconds * 1000L)
                        {
                            Volatile.Write(ref pendingPingTick, now);
                            if (!await SendWebSocketBinaryAsync(ws, new byte[] { 0xC0, 0x00 }, sessionCts.Token))
                            {
                                sessionCts.Cancel();
                                break;
                            }
                        }

                        // 2. 对端加密心跳超时判定（50 秒无任何对端加密帧则切回待连接）
                        var lastPeer = Volatile.Read(ref _lastPeerSeenTick);
                        if (_isConnected && lastPeer > 0 && now - lastPeer >= PeerOfflineTimeoutSeconds * 1000L)
                        {
                            SetPeerOnlineState(ws, online: false);
                        }

                        // 3. 未连上对端时每 3 秒快速探测，连上后每 20 秒发送一次加密心跳 ping
                        var lastPeerPing = Volatile.Read(ref _lastPeerPingSentTick);
                        var hbIntervalMs = (_isConnected ? PeerHeartbeatIntervalSeconds : PeerDiscoveryHeartbeatIntervalSeconds) * 1000L;
                        if (now - lastPeerPing >= hbIntervalMs)
                        {
                            Volatile.Write(ref _lastPeerPingSentTick, now);
                            var hbPacket = BuildEncryptedFramePacket(ClipFrame.CreateHeartbeat(HeartbeatPing), pubTopic, key);
                            if (!await SendWebSocketBinaryAsync(ws, hbPacket, sessionCts.Token))
                            {
                                sessionCts.Cancel();
                                break;
                            }
                        }
                    }
                }, sessionCts.Token);

                var recvBuffer = new byte[64 * 1024];
                using var streamBuf = new MemoryStream();

                while (!sessionCts.Token.IsCancellationRequested && ws.State == WebSocketState.Open)
                {
                    var result = await ws.ReceiveAsync(recvBuffer, sessionCts.Token);
                    if (result.MessageType == WebSocketMessageType.Close)
                    {
                        break;
                    }
                    if (result.Count > 0)
                    {
                        Volatile.Write(ref lastActivityTick, Environment.TickCount64);
                        if (streamBuf.Length + result.Count > MaxMqttPacketBytes)
                        {
                            throw new InvalidDataException("云端中转报文超过安全上限");
                        }
                        streamBuf.Write(recvBuffer, 0, result.Count);
                        await ProcessIncomingPacketsAsync(
                            ws,
                            streamBuf,
                            pubTopic,
                            subTopic,
                            key,
                            onBrokerReady: async () =>
                            {
                                connectedSuccessfully = true;
                                backoffIdx = 0;
                                _isBrokerConnected = true;
                                Volatile.Write(ref _lastPeerPingSentTick, Environment.TickCount64);
                                var pingPacket = BuildEncryptedFramePacket(ClipFrame.CreateHeartbeat(HeartbeatPing), pubTopic, key);
                                await SendWebSocketBinaryAsync(ws, pingPacket, sessionCts.Token);
                            },
                            onBrokerPong: () => Volatile.Write(ref pendingPingTick, 0L),
                            sessionCts.Token);
                    }
                }

                sessionCts.Cancel();
                try { await pingTask; } catch { }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                if (!ct.IsCancellationRequested)
                {
                    AppLogger.LogError("CloudRelayClient.RunLoopAsync", ex);
                }
            }
            finally
            {
                bool wasConnected = false;
                lock (_lifecycleLock)
                {
                    if (_activeSocket == ws)
                    {
                        _activeSocket = null;
                        _isBrokerConnected = false;
                        wasConnected = _isConnected;
                        _isConnected = false;
                        Volatile.Write(ref _lastPeerSeenTick, 0L);
                        Volatile.Write(ref _lastPeerPingSentTick, 0L);
                    }
                }
                if (wasConnected)
                {
                    ConnectionStateChanged?.Invoke(false);
                }
            }

            if (ct.IsCancellationRequested) break;

            var delaySec = connectedSuccessfully ? BackoffSeconds[0] : BackoffSeconds[Math.Min(backoffIdx, BackoffSeconds.Length - 1)];
            backoffIdx = Math.Min(backoffIdx + 1, BackoffSeconds.Length - 1);

            try
            {
                await Task.Delay(TimeSpan.FromSeconds(delaySec), ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private void SetPeerOnlineState(ClientWebSocket ws, bool online)
    {
        bool changed = false;
        lock (_lifecycleLock)
        {
            if (_activeSocket != ws || !_isBrokerConnected) return;
            if (online)
            {
                Volatile.Write(ref _lastPeerSeenTick, Environment.TickCount64);
                if (!_isConnected)
                {
                    _isConnected = true;
                    changed = true;
                }
            }
            else
            {
                Volatile.Write(ref _lastPeerSeenTick, 0L);
                if (_isConnected)
                {
                    _isConnected = false;
                    changed = true;
                }
            }
        }

        if (changed)
        {
            ConnectionStateChanged?.Invoke(online);
        }
    }

    private static byte[] BuildEncryptedFramePacket(ClipFrame frame, string publishTopic, byte[] aesKey)
    {
        var encrypted = CloudRelayCrypto.Encrypt(frame.Serialize(), aesKey);
        return BuildPublishPacket(publishTopic, encrypted);
    }

    private async Task ProcessIncomingPacketsAsync(
        ClientWebSocket ws,
        MemoryStream streamBuf,
        string publishTopic,
        string subscribeTopic,
        byte[] aesKey,
        Func<Task> onBrokerReady,
        Action onBrokerPong,
        CancellationToken ct)
    {
        var buffer = streamBuf.GetBuffer();
        int totalLen = (int)streamBuf.Length;
        int offset = 0;

        while (offset < totalLen)
        {
            if (totalLen - offset < 2) break;

            byte headerByte = buffer[offset];
            if (!TryDecodeRemainingLength(buffer, offset + 1, totalLen, out int remainingLen, out int lenBytes))
            {
                break; // 等待更多字节
            }

            int packetLen = 1 + lenBytes + remainingLen;
            if (packetLen > MaxMqttPacketBytes)
            {
                throw new InvalidDataException($"MQTT packet too large: {packetLen}");
            }
            if (totalLen - offset < packetLen)
            {
                break; // 报文尚未完整接收
            }

            int bodyOffset = offset + 1 + lenBytes;
            int packetType = (headerByte >> 4) & 0x0F;

            switch (packetType)
            {
                case 2: // CONNACK
                    if (remainingLen >= 2 && buffer[bodyOffset + 1] == 0x00)
                    {
                        var subPacket = BuildSubscribePacket(1, subscribeTopic);
                        await SendWebSocketBinaryAsync(ws, subPacket, ct);
                    }
                    else
                    {
                        throw new IOException($"MQTT CONNACK 拒绝连接 (code={(remainingLen >= 2 ? buffer[bodyOffset + 1] : -1)})");
                    }
                    break;

                case 9: // SUBACK
                    if (remainingLen >= 3 && buffer[bodyOffset + 2] != 0x80)
                    {
                        await onBrokerReady();
                    }
                    else
                    {
                        throw new IOException("MQTT SUBACK 订阅失败");
                    }
                    break;

                case 3: // PUBLISH
                    await HandlePublishPacketAsync(
                        ws,
                        headerByte,
                        buffer.AsMemory(bodyOffset, remainingLen),
                        publishTopic,
                        subscribeTopic,
                        aesKey,
                        ct);
                    break;

                case 13: // PINGRESP
                    onBrokerPong();
                    break;
            }

            offset += packetLen;
        }

        if (offset > 0)
        {
            int leftover = totalLen - offset;
            if (leftover > 0)
            {
                Buffer.BlockCopy(buffer, offset, buffer, 0, leftover);
            }
            streamBuf.SetLength(leftover);
            streamBuf.Position = leftover;
            if (leftover == 0 && streamBuf.Capacity > 64 * 1024)
            {
                streamBuf.Capacity = 4096;
            }
        }
    }

    private async Task HandlePublishPacketAsync(
        ClientWebSocket ws,
        byte headerByte,
        ReadOnlyMemory<byte> bodyMem,
        string publishTopic,
        string expectedTopic,
        byte[] aesKey,
        CancellationToken ct)
    {
        var frame = TryDecodePublishFrame(headerByte, bodyMem.Span, expectedTopic, aesKey);
        if (frame == null) return;

        if (frame.Type == FrameType.Heartbeat)
        {
            var tag = Encoding.UTF8.GetString(frame.Payload).Trim();
            if (string.Equals(tag, HeartbeatBye, StringComparison.OrdinalIgnoreCase))
            {
                SetPeerOnlineState(ws, online: false);
                return;
            }

            SetPeerOnlineState(ws, online: true);
            if (string.Equals(tag, HeartbeatPing, StringComparison.OrdinalIgnoreCase))
            {
                var pongPacket = BuildEncryptedFramePacket(ClipFrame.CreateHeartbeat(HeartbeatPong), publishTopic, aesKey);
                await SendWebSocketBinaryAsync(ws, pongPacket, ct);
            }
            return;
        }

        if (frame.Type is FrameType.Text or FrameType.Image)
        {
            SetPeerOnlineState(ws, online: true);
            FrameReceived?.Invoke(frame);
        }
    }

    private static ClipFrame? TryDecodePublishFrame(
        byte headerByte,
        ReadOnlySpan<byte> body,
        string expectedTopic,
        byte[] aesKey)
    {
        if (body.Length < 2) return null;
        int topicLen = BinaryPrimitives.ReadUInt16BigEndian(body[..2]);
        if (body.Length < 2 + topicLen) return null;

        var topic = Encoding.UTF8.GetString(body.Slice(2, topicLen));
        if (!string.Equals(topic, expectedTopic, StringComparison.Ordinal))
        {
            return null;
        }

        int pos = 2 + topicLen;
        int qos = (headerByte >> 1) & 0x03;
        if (qos > 0)
        {
            if (body.Length < pos + 2) return null;
            pos += 2; // 跳过 Packet Identifier
        }

        var encryptedPayload = body[pos..];
        var decrypted = CloudRelayCrypto.Decrypt(encryptedPayload, aesKey);
        if (decrypted == null) return null; // 解密或 GCM Tag 校验失败静默丢弃

        return ClipFrame.Deserialize(decrypted);
    }

    private async Task<bool> SendWebSocketBinaryAsync(ClientWebSocket ws, byte[] packet, CancellationToken ct)
    {
        await _sendLock.WaitAsync(ct);
        try
        {
            if (ws.State != WebSocketState.Open) return false;
            await ws.SendAsync(packet, WebSocketMessageType.Binary, true, ct);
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

    internal static byte[] BuildConnectPacket(string clientId, ushort keepAliveSec)
    {
        var clientIdBytes = Encoding.UTF8.GetBytes(clientId);
        int remainingLen = 10 + 2 + clientIdBytes.Length;
        using var ms = new MemoryStream(2 + remainingLen);
        ms.WriteByte(0x10); // CONNECT
        WriteRemainingLength(ms, remainingLen);
        // Protocol Name "MQTT"
        ms.WriteByte(0x00);
        ms.WriteByte(0x04);
        ms.Write("MQTT"u8);
        ms.WriteByte(0x04); // Protocol Level 4 (MQTT 3.1.1)
        ms.WriteByte(0x02); // Clean Session = true
        ms.WriteByte((byte)(keepAliveSec >> 8));
        ms.WriteByte((byte)(keepAliveSec & 0xFF));
        WriteUtf8String(ms, clientIdBytes);
        return ms.ToArray();
    }

    internal static byte[] BuildSubscribePacket(ushort packetId, string topicFilter)
    {
        var topicBytes = Encoding.UTF8.GetBytes(topicFilter);
        int remainingLen = 2 + 2 + topicBytes.Length + 1;
        using var ms = new MemoryStream(2 + remainingLen);
        ms.WriteByte(0x82); // SUBSCRIBE (reserved flags 0010)
        WriteRemainingLength(ms, remainingLen);
        ms.WriteByte((byte)(packetId >> 8));
        ms.WriteByte((byte)(packetId & 0xFF));
        WriteUtf8String(ms, topicBytes);
        ms.WriteByte(0x00); // QoS 0
        return ms.ToArray();
    }

    internal static byte[] BuildPublishPacket(string topic, byte[] payload)
    {
        var topicBytes = Encoding.UTF8.GetBytes(topic);
        int remainingLen = 2 + topicBytes.Length + payload.Length;
        using var ms = new MemoryStream(5 + remainingLen);
        ms.WriteByte(0x30); // PUBLISH QoS 0
        WriteRemainingLength(ms, remainingLen);
        WriteUtf8String(ms, topicBytes);
        if (payload.Length > 0)
        {
            ms.Write(payload, 0, payload.Length);
        }
        return ms.ToArray();
    }

    private static void WriteUtf8String(MemoryStream ms, byte[] utf8Bytes)
    {
        ms.WriteByte((byte)(utf8Bytes.Length >> 8));
        ms.WriteByte((byte)(utf8Bytes.Length & 0xFF));
        ms.Write(utf8Bytes, 0, utf8Bytes.Length);
    }

    private static void WriteRemainingLength(MemoryStream ms, int length)
    {
        int x = length;
        do
        {
            byte encoded = (byte)(x % 128);
            x /= 128;
            if (x > 0) encoded |= 0x80;
            ms.WriteByte(encoded);
        } while (x > 0);
    }

    private static bool TryDecodeRemainingLength(
        byte[] buffer,
        int startIndex,
        int totalLen,
        out int value,
        out int bytesUsed)
    {
        value = 0;
        bytesUsed = 0;
        int multiplier = 1;

        for (int i = 0; i < 4; i++)
        {
            if (startIndex + i >= totalLen)
            {
                return false;
            }
            byte encoded = buffer[startIndex + i];
            bytesUsed++;
            value += (encoded & 0x7F) * multiplier;
            if ((encoded & 0x80) == 0)
            {
                return true;
            }
            multiplier *= 128;
        }

        throw new InvalidDataException("Malformed MQTT remaining length");
    }

    public void Dispose()
    {
        lock (_lifecycleLock)
        {
            _disposed = true;
        }
        StopInternal();
        _sendLock.Dispose();
    }
}
