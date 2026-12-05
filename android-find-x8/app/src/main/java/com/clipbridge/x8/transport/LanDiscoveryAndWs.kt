package com.clipbridge.x8.transport

import android.content.Context
import android.net.Uri
import com.clipbridge.x8.protocol.ClipFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class LanDiscoveryAndWs(
    private val onStateChanged: (Boolean, String?) -> Unit,
    private val onFrameReceived: (ClipFrame) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    // 专用于大文件流式上传/下载，不限制传输时长避免大视频超时
    private val uploadClient = OkHttpClient.Builder()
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

    suspend fun discoverHostIp(timeoutMs: Int = 4000): Pair<String, Int>? = withContext(Dispatchers.IO) {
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

    fun connect(ip: String, port: Int, token: String) {
        disconnect()
        val req = Request.Builder().url("ws://$ip:$port/clip/").build()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(ClipFrame.createAuth(token).serialize().toByteString())
                connectedIp = ip
                connectedPort = port
                isConnected = true
                onStateChanged(true, ip)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = ClipFrame.deserialize(bytes.toByteArray()) ?: return
                onFrameReceived(frame)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) return
                isConnected = false
                connectedIp = null
                onStateChanged(false, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@LanDiscoveryAndWs.webSocket !== webSocket) return
                isConnected = false
                connectedIp = null
                onStateChanged(false, null)
            }
        })
    }

    fun send(frame: ClipFrame): Boolean {
        val ws = webSocket ?: return false
        if (!isConnected) return false
        return ws.send(frame.serialize().toByteString())
    }

    suspend fun uploadFile(
        context: Context,
        uri: Uri,
        fileName: String,
        fileSize: Long,
        ip: String,
        port: Int,
        token: String,
        batchId: String,
        batchIndex: Int,
        batchTotal: Int,
        batchTotalBytes: Long = -1L,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val encodedName = URLEncoder.encode(fileName, Charsets.UTF_8.name()).replace("+", "%20")
            val body = object : RequestBody() {
                override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = if (fileSize >= 0L) fileSize else -1L

                override fun writeTo(sink: BufferedSink) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("无法读取文件：$fileName")
                    input.use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        var sent = 0L
                        var sinceFlush = 0L
                        while (true) {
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
                .header("X-Batch-Id", batchId)
                .header("X-Batch-Index", batchIndex.toString())
                .header("X-Batch-Total", batchTotal.toString())
            if (batchTotalBytes > 0L) {
                reqBuilder.header("X-Batch-Total-Bytes", batchTotalBytes.toString())
            }
            val req = reqBuilder
                .post(body)
                .build()

            uploadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    return@withContext Result.failure(
                        IOException("HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
                    )
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadFile(
        ip: String,
        port: Int,
        token: String,
        fileId: String,
        outputStream: OutputStream,
        totalBytes: Long,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("http://$ip:$port/download/$fileId")
                .header("X-ClipBridge-Token", token)
                .get()
                .build()

            uploadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    return@withContext Result.failure(
                        IOException("HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
                    )
                }

                val body = resp.body ?: return@withContext Result.failure(IOException("空响应体"))
                val expected = if (totalBytes > 0L) totalBytes else body.contentLength()
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        outputStream.write(buffer, 0, read)
                        received += read
                        onProgress(received, expected)
                    }
                    outputStream.flush()
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun disconnect() {
        isConnected = false
        connectedIp = null
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "disconnect")
        try { activeDiscoverySocket?.close() } catch (_: Exception) {}
        activeDiscoverySocket = null
    }
}
