package com.clipbridge.x8.transport

import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class RelayTopics(
    val baseTopic: String,
    val winToPhoneTopic: String,
    val phoneToWinTopic: String
)

/**
 * 云端中转端到端加密（AES-256-GCM）与 Topic 派生工具（与 Win11 端逐字节一致）。
 */
object CloudRelayCrypto {
    const val NONCE_SIZE = 12
    const val TAG_SIZE = 16
    private val secureRandom = SecureRandom()

    fun deriveAesKey(token: String, passphrase: String): ByteArray {
        val secretMaterial = "${token.trim()}:${passphrase.trim()}"
        return MessageDigest.getInstance("SHA-256")
            .digest("ClipBridge-E2EE-v1:$secretMaterial".toByteArray(Charsets.UTF_8))
    }

    fun deriveTopicHash(token: String, passphrase: String): String {
        val secretMaterial = "${token.trim()}:${passphrase.trim()}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("ClipBridge-Topic-v1:$secretMaterial".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 32)
    }

    fun deriveTopics(token: String, passphrase: String): RelayTopics {
        val hash = deriveTopicHash(token, passphrase)
        val base = "clipbridge/v1/$hash"
        return RelayTopics(
            baseTopic = base,
            winToPhoneTopic = "$base/w2p",
            phoneToWinTopic = "$base/p2w"
        )
    }

    /**
     * 封装格式：[12 字节随机 Nonce] + [AES-256-GCM 密文] + [16 字节 GCM AuthTag]
     * 注：Java AES/GCM/NoPadding 的 doFinal() 天然输出 Ciphertext || Tag(16)。
     */
    fun encrypt(plaintext: ByteArray, key: ByteArray, explicitNonce: ByteArray? = null): ByteArray {
        val nonce = if (explicitNonce != null && explicitNonce.size == NONCE_SIZE) {
            explicitNonce.copyOf()
        } else {
            ByteArray(NONCE_SIZE).also { secureRandom.nextBytes(it) }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, nonce))
        val cipherWithTag = cipher.doFinal(plaintext)
        val out = ByteArray(NONCE_SIZE + cipherWithTag.size)
        System.arraycopy(nonce, 0, out, 0, NONCE_SIZE)
        System.arraycopy(cipherWithTag, 0, out, NONCE_SIZE, cipherWithTag.size)
        return out
    }

    /**
     * 解密并校验 GCM Tag；任何失败直接返回 null（调用方静默丢弃）。
     */
    fun decrypt(encrypted: ByteArray, key: ByteArray): ByteArray? {
        if (encrypted.size < NONCE_SIZE + TAG_SIZE) return null
        return try {
            val nonce = encrypted.copyOfRange(0, NONCE_SIZE)
            val cipherWithTag = encrypted.copyOfRange(NONCE_SIZE, encrypted.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, nonce))
            cipher.doFinal(cipherWithTag)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * 基于现有 OkHttpClient.newWebSocket 实现的极简 MQTT 3.1.1 云端加密中转客户端（零新增依赖）。
 */
class CloudRelayClient(
    private val onStateChanged: (Boolean) -> Unit,
    private val onFrameReceived: (ClipFrame) -> Unit
) {
    companion object {
        const val DEFAULT_RELAY_URL = "wss://broker.emqx.io:8084/mqtt"
        const val PUBLIC_MAX_PAYLOAD_BYTES = 2 * 1024 * 1024   // 默认公共节点 2MB
        const val PRIVATE_MAX_PAYLOAD_BYTES = 10 * 1024 * 1024 // 自定义私服 10MB
        private const val KEEP_ALIVE_SECONDS = 45
        private const val BROKER_PING_INTERVAL_MS = 30_000L
        private const val BROKER_PONG_TIMEOUT_MS = 15_000L
        private const val PEER_DISCOVERY_HEARTBEAT_INTERVAL_MS = 3_000L // 未发现对端时每 3 秒快速探测
        private const val PEER_HEARTBEAT_INTERVAL_MS = 20_000L // 已在线后每 20 秒发一次加密心跳
        private const val PEER_OFFLINE_TIMEOUT_MS = 50_000L    // 50 秒无对端加密响应判定离线
        private const val HEARTBEAT_PING = "ping"
        private const val HEARTBEAT_PONG = "pong"
        private const val HEARTBEAT_BYE = "bye"
        private const val MAX_MQTT_PACKET_BYTES = 12 * 1024 * 1024
        private val BACKOFF_SECONDS = longArrayOf(3L, 6L, 15L, 30L)

        fun isPublicBrokerUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return true
            return try {
                val host = URI(url.trim()).host ?: url
                host.contains("broker.emqx.io", ignoreCase = true)
            } catch (_: Exception) {
                url.contains("broker.emqx.io", ignoreCase = true)
            }
        }

        fun normalizeUrl(url: String?): String =
            url?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_RELAY_URL
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = LanDiscoveryAndWs.sharedHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val stateLock = Any()
    private val random = SecureRandom()

    private var desiredActive = false
    private var generation = 0L
    private var relayUrl = DEFAULT_RELAY_URL
    private var token = ""
    private var passphrase = ""
    private var aesKey = ByteArray(32)
    private var publishTopic = ""
    private var subscribeTopic = ""

    private var activeWs: WebSocket? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var backoffIndex = 0
    private var lastActivityMs = 0L
    private var pendingPingMs = 0L
    private var lastPeerSeenMs = 0L
    private var lastPeerPingSentMs = 0L
    private var streamBuffer = ByteArrayOutputStream(4096)

    @Volatile
    var isBrokerConnected: Boolean = false
        private set

    // 仅当 Broker 已连且 Win11 对端心跳在线时为 true
    @Volatile
    var isConnected: Boolean = false
        private set

    val isActiveDesired: Boolean
        get() = synchronized(stateLock) { desiredActive }

    val isPublicBroker: Boolean
        get() = isPublicBrokerUrl(synchronized(stateLock) { relayUrl })

    val maxPayloadBytes: Int
        get() = if (isPublicBroker) PUBLIC_MAX_PAYLOAD_BYTES else PRIVATE_MAX_PAYLOAD_BYTES

    val limitNoticeText: String
        get() = if (isPublicBroker) {
            "当前为云端中转，仅支持文字与 2MB 内图片，传文件请连同一 Wi-Fi 或 USB"
        } else {
            "当前为云端中转，仅支持文字与 10MB 内图片，传文件请连同一 Wi-Fi 或 USB"
        }

    fun start(url: String, newToken: String, newPassphrase: String) {
        val cleanUrl = normalizeUrl(url)
        val cleanToken = newToken.trim()
        val cleanPass = newPassphrase.trim()
        if (cleanToken.isEmpty()) return

        var shouldOpen = false
        synchronized(stateLock) {
            val configChanged = cleanUrl != relayUrl || cleanToken != token || cleanPass != passphrase
            if (desiredActive && !configChanged && (activeWs != null || reconnectJob?.isActive == true)) {
                return
            }
            relayUrl = cleanUrl
            token = cleanToken
            passphrase = cleanPass
            aesKey = CloudRelayCrypto.deriveAesKey(cleanToken, cleanPass)
            val topics = CloudRelayCrypto.deriveTopics(cleanToken, cleanPass)
            // Find X8：发布到 p2w，订阅 w2p（彻底隔离避免回声）
            publishTopic = topics.phoneToWinTopic
            subscribeTopic = topics.winToPhoneTopic
            desiredActive = true
            backoffIndex = 0
            shouldOpen = true
        }

        if (shouldOpen) {
            openNewSession()
        }
    }

    fun stop() {
        var oldWs: WebSocket? = null
        var wasBrokerConnected = false
        var wasConnected = false
        var pubTopic = ""
        var key = ByteArray(0)
        synchronized(stateLock) {
            desiredActive = false
            generation++
            reconnectJob?.cancel()
            reconnectJob = null
            pingJob?.cancel()
            pingJob = null
            oldWs = activeWs
            activeWs = null
            wasBrokerConnected = isBrokerConnected
            isBrokerConnected = false
            wasConnected = isConnected
            isConnected = false
            lastPeerSeenMs = 0L
            lastPeerPingSentMs = 0L
            pubTopic = publishTopic
            key = aesKey
            streamBuffer = ByteArrayOutputStream(4096)
        }

        try {
            if (oldWs != null && wasBrokerConnected && pubTopic.isNotEmpty() && key.size == 32) {
                val byePacket = buildEncryptedFramePacket(ClipFrame.createHeartbeat(HEARTBEAT_BYE), pubTopic, key)
                oldWs?.send(byePacket.toByteString())
            }
            oldWs?.send(byteArrayOf(0xE0.toByte(), 0x00).toByteString())
            oldWs?.close(1000, "bye")
        } catch (_: Exception) {
        }

        if (wasConnected) {
            onStateChanged(false)
        }
    }

    fun sendFrame(frame: ClipFrame): Boolean {
        if (frame.type != FrameType.TEXT && frame.type != FrameType.IMAGE) return false

        val ws: WebSocket
        val key: ByteArray
        val pubTopic: String
        val maxBytes: Int
        synchronized(stateLock) {
            if (!isConnected) return false
            ws = activeWs ?: return false
            key = aesKey
            pubTopic = publishTopic
            maxBytes = if (isPublicBrokerUrl(relayUrl)) PUBLIC_MAX_PAYLOAD_BYTES else PRIVATE_MAX_PAYLOAD_BYTES
        }

        if (frame.payload.size > maxBytes) return false

        return try {
            val plain = frame.serialize()
            val encrypted = CloudRelayCrypto.encrypt(plain, key)
            val packet = buildPublishPacket(pubTopic, encrypted)
            ws.send(packet.toByteString())
        } catch (_: Exception) {
            false
        }
    }

    private fun openNewSession() {
        val currentGen: Long
        val url: String
        val pubTopic: String
        val subTopic: String
        val key: ByteArray
        var oldWs: WebSocket? = null
        var wasConnected = false

        synchronized(stateLock) {
            if (!desiredActive) return
            generation++
            currentGen = generation
            reconnectJob?.cancel()
            reconnectJob = null
            pingJob?.cancel()
            pingJob = null
            oldWs = activeWs
            activeWs = null
            isBrokerConnected = false
            wasConnected = isConnected
            isConnected = false
            lastPeerSeenMs = 0L
            lastPeerPingSentMs = 0L
            streamBuffer = ByteArrayOutputStream(4096)
            pendingPingMs = 0L
            lastActivityMs = System.currentTimeMillis()
            url = relayUrl
            pubTopic = publishTopic
            subTopic = subscribeTopic
            key = aesKey
        }

        if (wasConnected) {
            onStateChanged(false)
        }

        try {
            oldWs?.close(1000, "reconnect")
        } catch (_: Exception) {
        }

        val req = try {
            Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", "mqtt")
                .build()
        } catch (_: Exception) {
            scheduleReconnect(currentGen)
            return
        }

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentGeneration(currentGen, webSocket)) {
                    webSocket.close(1000, "stale")
                    return
                }
                val suffix = ByteArray(4).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
                val clientId = "cb_x8_$suffix"
                val connectPacket = buildConnectPacket(clientId, KEEP_ALIVE_SECONDS)
                if (!webSocket.send(connectPacket.toByteString())) {
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrentGeneration(currentGen, webSocket)) return
                val data = bytes.toByteArray()
                if (data.isEmpty()) return

                var brokerReadyNow = false
                var peerStateChange: Boolean? = null
                var protocolError = false
                val receivedFrames = ArrayList<ClipFrame>()

                synchronized(stateLock) {
                    if (generation != currentGen || activeWs !== webSocket) return
                    lastActivityMs = System.currentTimeMillis()
                    if (streamBuffer.size() + data.size > MAX_MQTT_PACKET_BYTES) {
                        protocolError = true
                    } else {
                        val prevConnected = isConnected
                        streamBuffer.write(data)
                        val result = drainPacketsLocked(webSocket, pubTopic, subTopic, key, receivedFrames)
                        brokerReadyNow = result.first
                        protocolError = result.second
                        if (isConnected != prevConnected) {
                            peerStateChange = isConnected
                        }
                    }
                }

                if (protocolError) {
                    webSocket.cancel()
                    return
                }

                if (brokerReadyNow) {
                    startPingLoop(currentGen, webSocket, pubTopic, key)
                }

                peerStateChange?.let { onStateChanged(it) }

                for (frame in receivedFrames) {
                    onFrameReceived(frame)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketEnded(currentGen, webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketEnded(currentGen, webSocket)
            }
        })

        synchronized(stateLock) {
            if (generation == currentGen && desiredActive) {
                activeWs = ws
            } else {
                ws.close(1000, "cancelled")
            }
        }
    }

    private fun isCurrentGeneration(gen: Long, ws: WebSocket): Boolean =
        synchronized(stateLock) { desiredActive && generation == gen && activeWs === ws }

    private fun handleSocketEnded(gen: Long, ws: WebSocket) {
        var wasConnected = false
        var shouldReconnect = false

        synchronized(stateLock) {
            if (generation != gen || activeWs !== ws) return
            activeWs = null
            pingJob?.cancel()
            pingJob = null
            streamBuffer = ByteArrayOutputStream(4096)
            isBrokerConnected = false
            lastPeerSeenMs = 0L
            lastPeerPingSentMs = 0L
            wasConnected = isConnected
            isConnected = false
            shouldReconnect = desiredActive
        }

        if (wasConnected) {
            onStateChanged(false)
        }
        if (shouldReconnect) {
            scheduleReconnect(gen)
        }
    }

    private fun startPingLoop(gen: Long, ws: WebSocket, pubTopic: String, key: ByteArray) {
        synchronized(stateLock) {
            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive) {
                    delay(2_000L)
                    var shouldBrokerPing = false
                    var shouldPeerPing = false
                    var brokerTimedOut = false
                    var peerTimedOutNow = false

                    synchronized(stateLock) {
                        if (!desiredActive || generation != gen || activeWs !== ws || !isBrokerConnected) {
                            return@launch
                        }
                        val now = System.currentTimeMillis()
                        if (pendingPingMs > 0L && now - pendingPingMs > BROKER_PONG_TIMEOUT_MS) {
                            brokerTimedOut = true
                        } else if (pendingPingMs == 0L && now - lastActivityMs >= BROKER_PING_INTERVAL_MS) {
                            pendingPingMs = now
                            shouldBrokerPing = true
                        }

                        if (isConnected && lastPeerSeenMs > 0L && now - lastPeerSeenMs >= PEER_OFFLINE_TIMEOUT_MS) {
                            isConnected = false
                            lastPeerSeenMs = 0L
                            peerTimedOutNow = true
                        }

                        val hbInterval = if (isConnected) {
                            PEER_HEARTBEAT_INTERVAL_MS
                        } else {
                            PEER_DISCOVERY_HEARTBEAT_INTERVAL_MS
                        }
                        if (now - lastPeerPingSentMs >= hbInterval) {
                            lastPeerPingSentMs = now
                            shouldPeerPing = true
                        }
                    }

                    if (brokerTimedOut) {
                        ws.cancel()
                        return@launch
                    }
                    if (peerTimedOutNow) {
                        onStateChanged(false)
                    }
                    if (shouldBrokerPing) {
                        if (!ws.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString())) {
                            ws.cancel()
                            return@launch
                        }
                    }
                    if (shouldPeerPing) {
                        val hbPacket = buildEncryptedFramePacket(ClipFrame.createHeartbeat(HEARTBEAT_PING), pubTopic, key)
                        if (!ws.send(hbPacket.toByteString())) {
                            ws.cancel()
                            return@launch
                        }
                    }
                }
            }
        }
    }

    private fun scheduleReconnect(gen: Long) {
        synchronized(stateLock) {
            if (!desiredActive || generation != gen) return
            val delaySec = BACKOFF_SECONDS[backoffIndex.coerceAtMost(BACKOFF_SECONDS.lastIndex)]
            backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_SECONDS.lastIndex)
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(delaySec * 1000L)
                val stillValid = synchronized(stateLock) { desiredActive && generation == gen }
                if (stillValid) {
                    openNewSession()
                }
            }
        }
    }

    private fun buildEncryptedFramePacket(frame: ClipFrame, pubTopic: String, key: ByteArray): ByteArray {
        val encrypted = CloudRelayCrypto.encrypt(frame.serialize(), key)
        return buildPublishPacket(pubTopic, encrypted)
    }

    /**
     * 在 stateLock 保护下解析缓冲区中的所有完整 MQTT 报文。
     * 返回 Pair(brokerReadyNow, hasProtocolError)
     */
    private fun drainPacketsLocked(
        ws: WebSocket,
        pubTopic: String,
        expectedTopic: String,
        key: ByteArray,
        outFrames: MutableList<ClipFrame>
    ): Pair<Boolean, Boolean> {
        val raw = streamBuffer.toByteArray()
        val totalLen = raw.size
        var offset = 0
        var brokerReadyNow = false

        while (offset < totalLen) {
            if (totalLen - offset < 2) break

            val headerByte = raw[offset].toInt() and 0xFF
            val decoded = tryDecodeRemainingLength(raw, offset + 1, totalLen)
                ?: break // 等待更多字节
            val (remainingLen, lenBytes) = decoded
            if (remainingLen < 0) return Pair(false, true)

            val packetLen = 1 + lenBytes + remainingLen
            if (packetLen > MAX_MQTT_PACKET_BYTES) return Pair(false, true)
            if (totalLen - offset < packetLen) break

            val bodyOffset = offset + 1 + lenBytes
            val packetType = (headerByte shr 4) and 0x0F

            when (packetType) {
                2 -> { // CONNACK
                    if (remainingLen >= 2 && raw[bodyOffset + 1].toInt() == 0) {
                        val subPacket = buildSubscribePacket(1, expectedTopic)
                        if (!ws.send(subPacket.toByteString())) {
                            return Pair(false, true)
                        }
                    } else {
                        return Pair(false, true)
                    }
                }
                9 -> { // SUBACK
                    if (remainingLen >= 3 && (raw[bodyOffset + 2].toInt() and 0xFF) != 0x80) {
                        backoffIndex = 0
                        if (!isBrokerConnected) {
                            isBrokerConnected = true
                            brokerReadyNow = true
                        }
                        lastPeerPingSentMs = System.currentTimeMillis()
                        val pingPacket = buildEncryptedFramePacket(ClipFrame.createHeartbeat(HEARTBEAT_PING), pubTopic, key)
                        if (!ws.send(pingPacket.toByteString())) {
                            return Pair(false, true)
                        }
                    } else {
                        return Pair(false, true)
                    }
                }
                3 -> { // PUBLISH
                    val frame = parsePublishFrame(headerByte, raw, bodyOffset, remainingLen, expectedTopic, key)
                    if (frame != null) {
                        when (frame.type) {
                            FrameType.HEARTBEAT -> {
                                val tag = frame.payload.toString(Charsets.UTF_8).trim()
                                if (tag.equals(HEARTBEAT_BYE, ignoreCase = true)) {
                                    isConnected = false
                                    lastPeerSeenMs = 0L
                                } else {
                                    lastPeerSeenMs = System.currentTimeMillis()
                                    isConnected = true
                                    if (tag.equals(HEARTBEAT_PING, ignoreCase = true)) {
                                        val pongPacket = buildEncryptedFramePacket(
                                            ClipFrame.createHeartbeat(HEARTBEAT_PONG),
                                            pubTopic,
                                            key
                                        )
                                        ws.send(pongPacket.toByteString())
                                    }
                                }
                            }
                            FrameType.TEXT,
                            FrameType.IMAGE -> {
                                lastPeerSeenMs = System.currentTimeMillis()
                                isConnected = true
                                outFrames.add(frame)
                            }
                            else -> Unit
                        }
                    }
                }
                13 -> { // PINGRESP
                    pendingPingMs = 0L
                }
            }

            offset += packetLen
        }

        if (offset > 0) {
            if (offset < totalLen) {
                streamBuffer.reset()
                streamBuffer.write(raw, offset, totalLen - offset)
            } else if (totalLen > 64 * 1024) {
                // 排空大报文后主动收缩底层数组，避免大图缓存常驻内存
                streamBuffer = ByteArrayOutputStream(4096)
            } else {
                streamBuffer.reset()
            }
        }
        return Pair(brokerReadyNow, false)
    }

    private fun parsePublishFrame(
        headerByte: Int,
        raw: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        expectedTopic: String,
        key: ByteArray
    ): ClipFrame? {
        if (bodyLen < 2) return null
        val topicLen = ((raw[bodyOffset].toInt() and 0xFF) shl 8) or (raw[bodyOffset + 1].toInt() and 0xFF)
        if (bodyLen < 2 + topicLen) return null

        val topic = String(raw, bodyOffset + 2, topicLen, Charsets.UTF_8)
        if (topic != expectedTopic) return null

        var pos = 2 + topicLen
        val qos = (headerByte shr 1) and 0x03
        if (qos > 0) {
            if (bodyLen < pos + 2) return null
            pos += 2
        }

        val payloadLen = bodyLen - pos
        if (payloadLen < CloudRelayCrypto.NONCE_SIZE + CloudRelayCrypto.TAG_SIZE) return null

        val encrypted = raw.copyOfRange(bodyOffset + pos, bodyOffset + bodyLen)
        val decrypted = CloudRelayCrypto.decrypt(encrypted, key) ?: return null
        return ClipFrame.deserialize(decrypted)
    }

    private fun buildConnectPacket(clientId: String, keepAliveSec: Int): ByteArray {
        val idBytes = clientId.toByteArray(Charsets.UTF_8)
        val remainingLen = 10 + 2 + idBytes.size
        val out = ByteArrayOutputStream(2 + remainingLen)
        out.write(0x10)
        writeRemainingLength(out, remainingLen)
        out.write(0x00)
        out.write(0x04)
        out.write("MQTT".toByteArray(Charsets.US_ASCII))
        out.write(0x04) // MQTT 3.1.1
        out.write(0x02) // Clean Session = true
        out.write((keepAliveSec shr 8) and 0xFF)
        out.write(keepAliveSec and 0xFF)
        writeUtf8String(out, idBytes)
        return out.toByteArray()
    }

    private fun buildSubscribePacket(packetId: Int, topicFilter: String): ByteArray {
        val topicBytes = topicFilter.toByteArray(Charsets.UTF_8)
        val remainingLen = 2 + 2 + topicBytes.size + 1
        val out = ByteArrayOutputStream(2 + remainingLen)
        out.write(0x82)
        writeRemainingLength(out, remainingLen)
        out.write((packetId shr 8) and 0xFF)
        out.write(packetId and 0xFF)
        writeUtf8String(out, topicBytes)
        out.write(0x00) // QoS 0
        return out.toByteArray()
    }

    private fun buildPublishPacket(topic: String, payload: ByteArray): ByteArray {
        val topicBytes = topic.toByteArray(Charsets.UTF_8)
        val remainingLen = 2 + topicBytes.size + payload.size
        val out = ByteArrayOutputStream(5 + remainingLen)
        out.write(0x30) // PUBLISH QoS 0
        writeRemainingLength(out, remainingLen)
        writeUtf8String(out, topicBytes)
        out.write(payload)
        return out.toByteArray()
    }

    private fun writeUtf8String(out: ByteArrayOutputStream, bytes: ByteArray) {
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun writeRemainingLength(out: ByteArrayOutputStream, length: Int) {
        var x = length
        do {
            var encoded = x % 128
            x /= 128
            if (x > 0) encoded = encoded or 0x80
            out.write(encoded)
        } while (x > 0)
    }

    private fun tryDecodeRemainingLength(buf: ByteArray, start: Int, totalLen: Int): Pair<Int, Int>? {
        var multiplier = 1
        var value = 0
        var bytesUsed = 0
        for (i in 0 until 4) {
            if (start + i >= totalLen) return null
            val encoded = buf[start + i].toInt() and 0xFF
            bytesUsed++
            value += (encoded and 0x7F) * multiplier
            if ((encoded and 0x80) == 0) {
                return Pair(value, bytesUsed)
            }
            multiplier *= 128
        }
        return Pair(-1, bytesUsed)
    }
}
