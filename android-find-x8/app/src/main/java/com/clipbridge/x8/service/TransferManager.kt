package com.clipbridge.x8.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class TransferDirection {
    SEND,
    RECEIVE
}

enum class TransferStatus {
    ACTIVE,
    PAUSED,
    COMPLETED,
    CANCELLED,
    FAILED
}

data class TransferTask(
    val transferId: String,
    val batchId: String,
    val direction: TransferDirection,
    val viaBluetooth: Boolean,
    val channelLabel: String,
    val fileName: String,
    val sourceUri: String? = null,
    val partPath: String? = null,
    val remoteFileId: String? = null,
    val mimeType: String = "application/octet-stream",
    val fileIndex: Int = 0,
    val totalFiles: Int = 1,
    val transferredBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val status: TransferStatus = TransferStatus.ACTIVE,
    val message: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val percent: Int
        get() = when {
            totalBytes > 0L -> ((transferredBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            status == TransferStatus.COMPLETED -> 100
            else -> 0
        }
}

class TransferManager(private val context: Context) {
    private val lock = Any()
    private val tasks = ArrayList<TransferTask>()
    private val storeFile = File(context.filesDir, "transfers.json")
    private val partsDir = File(context.filesDir, "clipbridge_parts").apply { mkdirs() }
    private var lastPersistMs = 0L

    private val _tasksFlow = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasksFlow: StateFlow<List<TransferTask>> = _tasksFlow

    init {
        loadFromDisk()
    }

    fun getPartFile(transferId: String): File {
        if (!partsDir.exists()) partsDir.mkdirs()
        val safeId = sanitizeId(transferId)
        return File(partsDir, "$safeId.part")
    }

    fun deletePartFile(transferId: String) {
        try {
            val f = getPartFile(transferId)
            if (f.exists()) f.delete()
        } catch (_: Exception) {
        }
    }

    fun getById(id: String): TransferTask? = synchronized(lock) {
        tasks.firstOrNull { it.transferId == id || it.batchId == id }
    }

    fun upsert(task: TransferTask, forcePersist: Boolean = true) {
        val snapshot: List<TransferTask>
        synchronized(lock) {
            val idx = tasks.indexOfFirst { it.transferId == task.transferId }
            val updated = task.copy(updatedAtMs = System.currentTimeMillis())
            if (idx >= 0) {
                val old = tasks[idx]
                tasks[idx] = updated.copy(
                    sourceUri = updated.sourceUri ?: old.sourceUri,
                    partPath = updated.partPath ?: old.partPath,
                    remoteFileId = updated.remoteFileId ?: old.remoteFileId,
                    totalBytes = if (updated.totalBytes > 0L) updated.totalBytes else old.totalBytes
                )
            } else {
                tasks.add(updated)
                trimHistoryLocked()
            }
            if (forcePersist || System.currentTimeMillis() - lastPersistMs >= 1500L) {
                saveToDiskLocked()
            }
            snapshot = buildSortedSnapshotLocked()
        }
        _tasksFlow.value = snapshot
    }

    fun updateStatus(
        id: String,
        status: TransferStatus,
        transferredBytes: Long? = null,
        message: String? = null,
        clearPartPath: Boolean = false,
        forcePersist: Boolean = true
    ) {
        val snapshot: List<TransferTask>
        synchronized(lock) {
            val idx = tasks.indexOfFirst { it.transferId == id || it.batchId == id }
            if (idx < 0) return
            val old = tasks[idx]
            tasks[idx] = old.copy(
                status = status,
                transferredBytes = transferredBytes ?: old.transferredBytes,
                message = message ?: old.message,
                partPath = if (clearPartPath) null else old.partPath,
                updatedAtMs = System.currentTimeMillis()
            )
            if (forcePersist || status != TransferStatus.ACTIVE || System.currentTimeMillis() - lastPersistMs >= 1500L) {
                saveToDiskLocked()
            }
            snapshot = buildSortedSnapshotLocked()
        }
        _tasksFlow.value = snapshot
    }

    fun remove(transferId: String) {
        val snapshot: List<TransferTask>
        synchronized(lock) {
            val target = tasks.firstOrNull { it.transferId == transferId }
            if (target?.status == TransferStatus.PAUSED || target?.status == TransferStatus.FAILED) {
                deletePartFile(target.transferId)
            }
            tasks.removeAll { it.transferId == transferId }
            saveToDiskLocked()
            snapshot = buildSortedSnapshotLocked()
        }
        _tasksFlow.value = snapshot
    }

    fun clearCompleted() {
        val snapshot: List<TransferTask>
        synchronized(lock) {
            tasks.removeAll {
                it.status == TransferStatus.COMPLETED ||
                    it.status == TransferStatus.CANCELLED ||
                    it.status == TransferStatus.FAILED
            }
            saveToDiskLocked()
            snapshot = buildSortedSnapshotLocked()
        }
        _tasksFlow.value = snapshot
    }

    private fun trimHistoryLocked() {
        val maxItems = 100
        if (tasks.size <= maxItems) return
        val removable = tasks
            .filter {
                it.status == TransferStatus.COMPLETED ||
                    it.status == TransferStatus.CANCELLED ||
                    it.status == TransferStatus.FAILED
            }
            .sortedBy { it.updatedAtMs }
            .take(tasks.size - maxItems)
            .map { it.transferId }
            .toSet()
        tasks.removeAll { it.transferId in removable }
    }

    private fun buildSortedSnapshotLocked(): List<TransferTask> = tasks.sortedWith(
        compareByDescending<TransferTask> { it.status == TransferStatus.ACTIVE }
            .thenByDescending { it.status == TransferStatus.PAUSED }
            .thenByDescending { it.updatedAtMs }
    )

    private fun loadFromDisk() {
        try {
            if (!storeFile.exists()) return
            val arr = JSONArray(storeFile.readText(Charsets.UTF_8))
            synchronized(lock) {
                tasks.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tid = o.optString("transferId")
                    if (tid.isBlank()) continue
                    val statusRaw = runCatching { TransferStatus.valueOf(o.optString("status")) }
                        .getOrDefault(TransferStatus.PAUSED)
                    val dirRaw = runCatching { TransferDirection.valueOf(o.optString("direction")) }
                        .getOrDefault(TransferDirection.SEND)
                    val restoredStatus = if (statusRaw == TransferStatus.ACTIVE) TransferStatus.PAUSED else statusRaw
                    val restoredMsg = if (statusRaw == TransferStatus.ACTIVE) {
                        "上次传输已中断，可点击继续"
                    } else {
                        o.optString("message").takeIf { it.isNotBlank() }
                    }
                    tasks.add(
                        TransferTask(
                            transferId = tid,
                            batchId = o.optString("batchId", tid),
                            direction = dirRaw,
                            viaBluetooth = o.optBoolean("viaBluetooth", false),
                            channelLabel = o.optString("channelLabel", if (o.optBoolean("viaBluetooth")) "蓝牙" else "直连"),
                            fileName = o.optString("fileName", "file.bin"),
                            sourceUri = o.optString("sourceUri").takeIf { it.isNotBlank() },
                            partPath = o.optString("partPath").takeIf { it.isNotBlank() },
                            remoteFileId = o.optString("remoteFileId").takeIf { it.isNotBlank() },
                            mimeType = o.optString("mimeType", "application/octet-stream"),
                            fileIndex = o.optInt("fileIndex", 0),
                            totalFiles = o.optInt("totalFiles", 1),
                            transferredBytes = o.optLong("transferredBytes", 0L),
                            totalBytes = o.optLong("totalBytes", -1L),
                            status = restoredStatus,
                            message = restoredMsg,
                            updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis())
                        )
                    )
                }
                _tasksFlow.value = buildSortedSnapshotLocked()
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToDiskLocked() {
        try {
            lastPersistMs = System.currentTimeMillis()
            val arr = JSONArray()
            for (t in tasks) {
                arr.put(
                    JSONObject().apply {
                        put("transferId", t.transferId)
                        put("batchId", t.batchId)
                        put("direction", t.direction.name)
                        put("viaBluetooth", t.viaBluetooth)
                        put("channelLabel", t.channelLabel)
                        put("fileName", t.fileName)
                        t.sourceUri?.let { put("sourceUri", it) }
                        t.partPath?.let { put("partPath", it) }
                        t.remoteFileId?.let { put("remoteFileId", it) }
                        put("mimeType", t.mimeType)
                        put("fileIndex", t.fileIndex)
                        put("totalFiles", t.totalFiles)
                        put("transferredBytes", t.transferredBytes)
                        put("totalBytes", t.totalBytes)
                        put("status", t.status.name)
                        t.message?.let { put("message", it) }
                        put("updatedAtMs", t.updatedAtMs)
                    }
                )
            }
            storeFile.writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    companion object {
        fun sanitizeId(raw: String): String {
            if (raw.isBlank()) return "t_${System.currentTimeMillis()}"
            val clean = raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            return clean.ifBlank { "t_${System.currentTimeMillis()}" }
        }
    }
}
