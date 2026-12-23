package com.clipbridge.x8.transport

import android.content.Context
import android.net.Uri
import com.clipbridge.x8.protocol.ClipFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LanDiscoveryAndWs(
    private val onStateChanged: (Boolean, String?, TransportChannel) -> Unit,
    private val onFrameReceived: (ClipFrame) -> Unit
) {
    companion object {
        internal val sharedHttpClient: OkHttpClient = OkHttpClient()
    }

    private val usbClient = sharedHttpClient.newBuilder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(800, TimeUnit.MILLISECONDS)
        .build()

    private val client = sharedHttpClient.newBuilder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .build()

    // 专用于大文件流式上传/下载，不限制传输时长避免大视频超时
    private val uploadClient = sharedHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var activeDiscoverySocket: DatagramSocket? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var connectedIp: String? = null
        private set

    @Volatile
    var connectedPort: Int = 45888
        private set

    @Volatile
    var connectedChannel: TransportChannel = TransportChannel.NONE
        private set

    /**
     * 轻量 TCP 端口探测（不打断现有长连接，用于后台低频探测 USB / 局域网 / 虚拟组网）。
     */
    suspend fun probeTcpReachable(ip: String, port: Int = 45888, timeoutMs: Int = 800): Boolean =
        withContext(Dispatchers.IO) {
            if (ip.isBlank()) return@withContext false
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            } catch (_: Exception) {
                false
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }

    suspend fun discoverHostIp(timeoutMs: Int = 3000): Pair<String, Int>? = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(45889).apply {
                reuseAddress = true
                soTimeout = timeoutMs
            }
            activeDiscoverySocket = socket
            val buf = ByteArray(512)
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
            if (json.optString("app") == "ClipBridge") {
                val ip = packet.address.hostAddress ?: return@withContext null
                val port = json.optInt("port", 45888)
                ip to port
            } else null
        } catch (_: Exception) {
            null
        } finally {
            activeDiscoverySocket = null
            socket?.close()
        }
    }

    /**
     * 建立直连 WebSocket（支持 USB / LAN / MESH 三种模式）并等待握手结果。
     */
    suspend fun connectAndAwait(
        ip: String,
        port: Int,
        token: String,
        channel: TransportChannel,
        timeoutMs: Long = if (channel == TransportChannel.USB) 1000L else 3500L
    ): Boolean {
        disconnect()
        val deferred = CompletableDeferred<Boolean>()
        val targetClient = if (channel == TransportChannel.USB) usbClient else client
        val req = Request.Builder().url("ws://$ip:$port/clip/").build()

        val ws = targetClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) {
                    webSocket.close(1000, "stale")
                    deferred.complete(false)
                    return
                }
                webSocket.send(ClipFrame.createAuth(token).serialize().toByteString())
                connectedIp = ip
                connectedPort = port
                connectedChannel = channel
                isConnected = true
                deferred.complete(true)
                onStateChanged(true, ip, channel)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) return
                val frame = ClipFrame.deserialize(bytes.toByteArray()) ?: return
                onFrameReceived(frame)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                deferred.complete(false)
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) return
                val wasConnected = isConnected
                isConnected = false
                connectedIp = null
                connectedChannel = TransportChannel.NONE
                if (wasConnected) {
                    onStateChanged(false, null, TransportChannel.NONE)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                deferred.complete(false)
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) return
                val wasConnected = isConnected
                isConnected = false
                connectedIp = null
                connectedChannel = TransportChannel.NONE
                if (wasConnected) {
                    onStateChanged(false, null, TransportChannel.NONE)
                }
            }
        })
        webSocket = ws

        val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (!ok && webSocket === ws && !isConnected) {
            webSocket = null
            ws.cancel()
        }
        return ok
    }

    fun send(frame: ClipFrame): Boolean {
        val ws = webSocket ?: return false
        if (!isConnected) return false
        return ws.send(frame.serialize().toByteString())
    }

    suspend fun queryUploadOffset(
        ip: String,
        port: Int,
        token: String,
        transferId: String
    ): Long = withContext(Dispatchers.IO) {
        try {
            val encodedId = URLEncoder.encode(transferId, Charsets.UTF_8.name())
            val req = Request.Builder()
                .url("http://$ip:$port/upload/status?transferId=$encodedId")
                .header("X-ClipBridge-Token", token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext 0L
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                json.optLong("receivedBytes", 0L).coerceAtLeast(0L)
            }
        } catch (_: Exception) {
            0L
        }
    }

    suspend fun uploadFile(
        context: Context,
        uri: Uri,
        fileName: String,
        fileSize: Long,
        ip: String,
        port: Int,
        token: String,
        transferId: String,
        batchId: String,
        batchIndex: Int,
        batchTotal: Int,
        batchTotalBytes: Long = -1L,
        offset: Long = 0L,
        shouldStop: AtomicBoolean? = null,
        onCallCreated: ((Call?) -> Unit)? = null,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val safeOffset = if (offset > 0L && (fileSize <= 0L || offset < fileSize)) offset else 0L
            val remainingLength = if (fileSize >= 0L) (fileSize - safeOffset).coerceAtLeast(0L) else -1L
            val encodedName = URLEncoder.encode(fileName, Charsets.UTF_8.name()).replace("+", "%20")
            val body = object : RequestBody() {
                override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = remainingLength

                override fun writeTo(sink: BufferedSink) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("无法读取文件：$fileName")
                    input.use { stream ->
                        if (safeOffset > 0L) {
                            var toSkip = safeOffset
                            while (toSkip > 0L) {
                                val skipped = stream.skip(toSkip)
                                if (skipped <= 0L) {
                                    if (stream.read() == -1) break
                                    toSkip -= 1L
                                } else {
                                    toSkip -= skipped
                                }
                            }
                        }
                        val buffer = ByteArray(64 * 1024)
                        var sent = safeOffset
                        var sinceFlush = 0L
                        while (true) {
                            if (shouldStop?.get() == true) {
                                throw IOException("TRANSFER_STOPPED")
                            }
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            sink.write(buffer, 0, read)
                            sent += read
                            sinceFlush += read
                            if (sinceFlush >= 256 * 1024) {
                                sink.flush()
                                sinceFlush = 0L
                            }
                            onProgress(sent, fileSize)
                        }
                        sink.flush()
                    }
                }
            }

            val reqBuilder = Request.Builder()
                .url("http://$ip:$port/upload")
                .header("X-ClipBridge-Token", token)
                .header("X-File-Name", encodedName)
                .header("X-Transfer-Id", transferId)
                .header("X-Batch-Id", batchId)
                .header("X-Batch-Index", batchIndex.toString())
                .header("X-Batch-Total", batchTotal.toString())
            if (safeOffset > 0L) {
                reqBuilder.header("X-File-Offset", safeOffset.toString())
            }
            if (fileSize > 0L) {
                reqBuilder.header("X-File-Size", fileSize.toString())
            }
            if (batchTotalBytes > 0L) {
                reqBuilder.header("X-Batch-Total-Bytes", batchTotalBytes.toString())
            }
            val req = reqBuilder
                .post(body)
                .build()

            val call = uploadClient.newCall(req)
            onCallCreated?.invoke(call)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty()
                        return@withContext Result.failure(
                            IOException("HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
                        )
                    }
                }
            } finally {
                onCallCreated?.invoke(null)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadFileToPart(
        ip: String,
        port: Int,
        token: String,
        fileId: String,
        partFile: File,
        totalBytes: Long,
        shouldStop: AtomicBoolean? = null,
        onCallCreated: ((Call?) -> Unit)? = null,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val existingLen = if (partFile.exists()) partFile.length() else 0L
            if (totalBytes > 0L && existingLen >= totalBytes) {
                onProgress(totalBytes, totalBytes)
                return@withContext Result.success(Unit)
            }

            val reqBuilder = Request.Builder()
                .url("http://$ip:$port/download/$fileId")
                .header("X-ClipBridge-Token", token)
                .get()
            if (existingLen > 0L) {
                reqBuilder.header("Range", "bytes=$existingLen-")
            }

            val call = uploadClient.newCall(reqBuilder.build())
            onCallCreated?.invoke(call)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty()
                        return@withContext Result.failure(
                            IOException("HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
                        )
                    }

                    val body = resp.body ?: return@withContext Result.failure(IOException("空响应体"))
                    val isPartial = resp.code == 206 && existingLen > 0L
                    val startOffset = if (isPartial) existingLen else 0L
                    val expected = if (totalBytes > 0L) totalBytes else (if (body.contentLength() >= 0L) startOffset + body.contentLength() else -1L)

                    FileOutputStream(partFile, isPartial).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var received = startOffset
                            while (true) {
                                if (shouldStop?.get() == true) {
                                    throw IOException("TRANSFER_STOPPED")
                                }
                                val read = input.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                received += read
                                onProgress(received, expected)
                            }
                            out.flush()
                        }
                    }
                }
            } finally {
                onCallCreated?.invoke(null)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun disconnect() {
        isConnected = false
        connectedIp = null
        connectedChannel = TransportChannel.NONE
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "disconnect")
        try { activeDiscoverySocket?.close() } catch (_: Exception) {}
        activeDiscoverySocket = null
    }
}
