package com.clipbridge.x8.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.Uri
import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothSppClient(
    private val context: Context,
    private val onStateChanged: (Boolean) -> Unit,
    private val onFrameReceived: (ClipFrame) -> Unit
) {
    private val serviceUuid: UUID = UUID.fromString("8f3c6b20-9a14-4d2e-8b71-5c9e1a3f7d02")
    private val isConnecting = AtomicBoolean(false)
    private val writeLock = Any()
    private val pendingResumeQueries = ConcurrentHashMap<String, CompletableDeferred<Long>>()
    private var socket: BluetoothSocket? = null
    private var outStream: OutputStream? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    companion object {
        @SuppressLint("MissingPermission")
        fun getBondedDevices(context: Context): List<BluetoothDevice> {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter: BluetoothAdapter = manager.adapter ?: return emptyList()
            return adapter.bondedDevices?.toList() ?: emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> = getBondedDevices(context)

    @SuppressLint("MissingPermission")
    suspend fun connectAndListen(macAddress: String, token: String) = withContext(Dispatchers.IO) {
        if (!isConnecting.compareAndSet(false, true)) return@withContext
        try {
            disconnect()
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val device = manager.adapter?.getRemoteDevice(macAddress) ?: return@withContext

            val s = device.createRfcommSocketToServiceRecord(serviceUuid)
            s.connect()
            socket = s
            outStream = s.outputStream
            synchronized(writeLock) {
                outStream?.write(ClipFrame.createAuth(token).serialize())
                outStream?.flush()
            }

            isConnected = true
            onStateChanged(true)

            val input = s.inputStream
            while (isConnected) {
                val frame = ClipFrame.readFromStream(input) ?: break
                when (frame.type) {
                    FrameType.FILE_RESUME_OFFSET -> {
                        try {
                            val json = JSONObject(frame.payload.toString(Charsets.UTF_8))
                            val tid = json.optString("transferId")
                            val offset = json.optLong("offset", 0L).coerceAtLeast(0L)
                            pendingResumeQueries.remove(tid)?.complete(offset)
                        } catch (_: Exception) {
                        }
                    }
                    FrameType.TEXT,
                    FrameType.FILE_START,
                    FrameType.FILE_CHUNK,
                    FrameType.FILE_END,
                    FrameType.FILE_ABORT,
                    FrameType.FILE_PAUSE,
                    FrameType.FILE_RESUME_QUERY -> onFrameReceived(frame)
                    else -> Unit
                }
            }
        } catch (_: Exception) {
        } finally {
            disconnect()
            isConnecting.set(false)
        }
    }

    fun sendFrame(frame: ClipFrame): Boolean {
        if (!isConnected) return false
        return synchronized(writeLock) {
            if (!isConnected) return false
            try {
                val out = outStream ?: return false
                out.write(frame.serialize())
                out.flush()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun sendText(frame: ClipFrame): Boolean {
        if (frame.type != FrameType.TEXT) return false
        return sendFrame(frame)
    }

    suspend fun queryRemoteOffset(transferId: String, fileName: String, fileSize: Long): Long {
        if (!isConnected) return 0L
        val deferred = CompletableDeferred<Long>()
        pendingResumeQueries[transferId] = deferred
        return try {
            val json = JSONObject().apply {
                put("transferId", transferId)
                put("name", fileName)
                put("size", fileSize)
            }.toString()
            if (!sendFrame(ClipFrame.createFileResumeQuery(json))) {
                0L
            } else {
                (withTimeoutOrNull(2000L) { deferred.await() } ?: 0L)
                    .coerceIn(0L, fileSize.coerceAtLeast(0L))
            }
        } finally {
            pendingResumeQueries.remove(transferId)
        }
    }

    suspend fun sendFile(
        context: Context,
        uri: Uri,
        transferId: String,
        batchId: String,
        batchIndex: Int,
        batchTotal: Int,
        fileName: String,
        fileSize: Long,
        mime: String,
        batchTotalBytes: Long = -1L,
        resumeOffset: Long = 0L,
        shouldPause: AtomicBoolean? = null,
        shouldCancel: AtomicBoolean? = null,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConnected) {
            return@withContext Result.failure(IllegalStateException("蓝牙未连接"))
        }

        val safeOffset = if (resumeOffset > 0L && (fileSize <= 0L || resumeOffset < fileSize)) resumeOffset else 0L
        val metaJson = JSONObject().apply {
            put("transferId", transferId)
            put("batchId", batchId)
            put("batchIndex", batchIndex)
            put("batchTotal", batchTotal)
            put("name", fileName)
            put("size", fileSize)
            put("mime", mime)
            put("resumeOffset", safeOffset)
            if (batchTotalBytes > 0L) {
                put("batchTotalBytes", batchTotalBytes)
            }
        }.toString()

        if (!sendFrame(ClipFrame.createFileStart(metaJson))) {
            return@withContext Result.failure(IllegalStateException("蓝牙发送文件头失败"))
        }

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取文件：$fileName")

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
                val buffer = ByteArray(ClipFrame.FILE_CHUNK_BYTES)
                var sentBytes = safeOffset
                while (true) {
                    if (shouldCancel?.get() == true) {
                        if (isConnected) sendFrame(ClipFrame.createFileAbort(transferId))
                        return@withContext Result.failure(IllegalStateException("TRANSFER_CANCELLED"))
                    }
                    if (shouldPause?.get() == true) {
                        if (isConnected) {
                            val pauseJson = JSONObject().apply {
                                put("transferId", transferId)
                                put("batchId", batchId)
                            }.toString()
                            sendFrame(ClipFrame.createFilePause(pauseJson))
                        }
                        return@withContext Result.failure(IllegalStateException("TRANSFER_PAUSED"))
                    }
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                    if (!sendFrame(ClipFrame.createFileChunk(chunk))) {
                        throw IllegalStateException("蓝牙连接中断")
                    }
                    sentBytes += read
                    onProgress(sentBytes, fileSize)
                }
            }

            if (!sendFrame(ClipFrame.createFileEnd(transferId))) {
                throw IllegalStateException("蓝牙发送完成标记失败")
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun disconnect() {
        val wasConnected = isConnected
        isConnected = false
        pendingResumeQueries.values.forEach { it.complete(0L) }
        pendingResumeQueries.clear()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        outStream = null
        if (wasConnected) onStateChanged(false)
    }
}
