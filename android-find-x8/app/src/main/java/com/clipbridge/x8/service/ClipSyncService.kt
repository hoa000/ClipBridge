package com.clipbridge.x8.service

import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import com.clipbridge.x8.clipboard.AndroidClipboardManager
import com.clipbridge.x8.clipboard.ClipReadResult
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge
import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import com.clipbridge.x8.transport.BluetoothSppClient
import com.clipbridge.x8.transport.LanDiscoveryAndWs
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.OutputStream
import java.util.UUID

data class SyncUiState(
    val running: Boolean = false,
    val modeLabel: String = "未启动",
    val detail: String = "点击下方开关启动同步"
)

class ClipSyncService : Service() {
    companion object {
        const val ACTION_SEND_FILES = "com.clipbridge.x8.action.SEND_FILES"
        const val ACTION_SEND_SHARED_TEXT = "com.clipbridge.x8.action.SEND_SHARED_TEXT"
        const val ACTION_PUSH_CLIPBOARD = "com.clipbridge.x8.action.PUSH_CLIPBOARD"
        const val EXTRA_SHARED_TEXT = "shared_text"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_MANUAL_IP = "manual_ip"
        const val EXTRA_BT_MAC = "bt_mac"
        const val EXTRA_FLUID_CLOUD = "fluid_cloud"

        private val _state = MutableStateFlow(SyncUiState())
        val state: StateFlow<SyncUiState> = _state

        @Volatile
        private var instance: ClipSyncService? = null

        @Volatile
        private var lanConnectedFlag: Boolean = false

        @Volatile
        private var btConnectedFlag: Boolean = false

        fun isRunning(): Boolean = instance != null
        fun isLanConnected(): Boolean = lanConnectedFlag
        fun isAnyConnected(): Boolean = lanConnectedFlag || btConnectedFlag

        fun triggerClipboardPush(isManual: Boolean) {
            instance?.pushCurrentClipboard(isManual)
        }

        fun triggerShizukuClipboardPush(isManual: Boolean) {
            instance?.pushViaShizuku(isManual)
        }

        fun notifyShizukuStateChanged() {
            ShizukuClipboardBridge.invalidateCache()
            instance?.restoreSteadyStateNotification()
        }

        fun notifyShareFailed(reason: String) {
            instance?.showFluidCloudEvent("未分享", reason, holdMs = 6500L, alert = true)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()
    private lateinit var notifier: FluidCloudNotifier
    private lateinit var clipboard: AndroidClipboardManager
    private lateinit var lan: LanDiscoveryAndWs
    private lateinit var bt: BluetoothSppClient

    private var token = ""
    private var manualIp = ""
    private var btMac = ""
    private var fluidCloudEnabled = true
    private var loopJob: Job? = null
    private var shizukuWatchJob: Job? = null
    private var restoreJob: Job? = null

    @Volatile
    private var isUploading = false

    @Volatile
    private var isServiceDestroyed = false

    private val btReceiveLock = Any()
    private var btReceiveSession: BtReceiveSession? = null
    private var btBatchId: String? = null
    private var btBatchCompletedBytes: Long = 0L
    private var btBatchTotalBytes: Long = -1L

    override fun onCreate() {
        super.onCreate()
        instance = this
        notifier = FluidCloudNotifier(this)
        clipboard = AndroidClipboardManager(
            context = this,
            onLocalClip = { frame -> handleLocalClip(frame, isManual = false) },
            onSensitiveSkipped = { showFluidCloudEvent("已跳过", "检测到敏感内容，已自动跳过") }
        )
        lan = LanDiscoveryAndWs(
            onStateChanged = { connected, ip ->
                if (isServiceDestroyed) return@LanDiscoveryAndWs
                val wasConnected = lanConnectedFlag
                lanConnectedFlag = connected
                if (connected) {
                    if (manualIp.isBlank() && !ip.isNullOrBlank()) {
                        manualIp = ip
                        getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
                            .edit()
                            .putString("manual_ip", ip)
                            .apply()
                    }
                    bt.disconnect() // Wi-Fi 恢复后自动退出蓝牙兜底
                    if (!isUploading) {
                        publishState(
                            capsule = "局域网",
                            uiDetail = "剪切板支持文本及10MB以内图片（超长文本请长按粘贴），其余请走系统分享",
                            notifDetail = "",
                            force = true
                        )
                    }
                } else if (!isUploading && wasConnected && !bt.isConnected) {
                    publishState(
                        capsule = "待连接",
                        uiDetail = "Wi-Fi 断开，正在尝试重连或切蓝牙...",
                        notifDetail = "",
                        force = true
                    )
                }
            },
            onFrameReceived = { frame ->
                if (!isServiceDestroyed) handleRemoteClip(frame)
            }
        )
        bt = BluetoothSppClient(
            context = this,
            onStateChanged = { connected ->
                if (isServiceDestroyed) return@BluetoothSppClient
                val wasConnected = btConnectedFlag
                btConnectedFlag = connected
                if (!connected) {
                    abortBtReceiveIfActive("蓝牙连接已断开")
                }
                if (!isUploading) {
                    if (connected && !lan.isConnected) {
                        publishState(
                            capsule = "蓝牙",
                            uiDetail = "剪切板仅支持纯文本（超长文本请长按粘贴），图片及其他内容请走系统分享",
                            notifDetail = "",
                            force = true
                        )
                    } else if (!lan.isConnected && wasConnected) {
                        publishState(
                            capsule = "待连接",
                            uiDetail = "等待 Win11 上线...",
                            notifDetail = "",
                            force = true
                        )
                    }
                }
            },
            onFrameReceived = { frame ->
                if (!isServiceDestroyed) handleRemoteClip(frame)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SEND_FILES -> {
                val uris = extractClipDataUris(intent)
                if (uris.isEmpty()) return START_STICKY

                if (!lan.isConnected && !bt.isConnected) {
                    showFluidCloudEvent("未分享", "未连接到 Win11 电脑（局域网与蓝牙均未连接）", holdMs = 6500L, alert = true)
                    showToast("请先启动同步并连接 Win11 电脑")
                    return START_STICKY
                }

                scope.launch { uploadFilesBatch(uris) }
                return START_STICKY
            }
            ACTION_SEND_SHARED_TEXT -> {
                val text = intent.getStringExtra(EXTRA_SHARED_TEXT)?.takeIf { it.isNotBlank() }
                    ?: return START_STICKY
                scope.launch { sendSharedText(text) }
                return START_STICKY
            }
            ACTION_PUSH_CLIPBOARD -> {
                scope.launch { pushViaShizuku(isManual = true) }
                return START_STICKY
            }
        }

        val prefs = getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
        token = intent?.getStringExtra(EXTRA_TOKEN) ?: prefs.getString("token", "").orEmpty()
        manualIp = intent?.getStringExtra(EXTRA_MANUAL_IP) ?: prefs.getString("manual_ip", "").orEmpty()
        btMac = intent?.getStringExtra(EXTRA_BT_MAC) ?: prefs.getString("bt_mac", "").orEmpty()
        fluidCloudEnabled = if (intent != null && intent.hasExtra(EXTRA_FLUID_CLOUD)) {
            intent.getBooleanExtra(EXTRA_FLUID_CLOUD, true)
        } else {
            prefs.getBoolean("fluid_cloud", true)
        }

        val initNotification = notifier.buildNotification(
            capsuleText = "待连接",
            detailText = "",
            enableFluidCloud = fluidCloudEnabled
        )
        startForeground(
            FluidCloudNotifier.NOTIFICATION_ID,
            initNotification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        clipboard.start()
        _state.value = SyncUiState(true, "待连接", "正在搜索 Win11 电脑...")
        startDualModeLoop()
        startShizukuWatchLoop()
        return START_STICKY
    }

    private fun startShizukuWatchLoop() {
        shizukuWatchJob?.cancel()
        shizukuWatchJob = scope.launch {
            // 先静默记录启动前的剪切板哈希为基线，避免一开开关就把旧内容推送出去
            clipboard.seedBaselineIfEmpty()
            while (isActive && !isServiceDestroyed) {
                if (isAnyConnected() && !isUploading && ShizukuClipboardBridge.isAuthorized()) {
                    pushViaShizuku(isManual = false)
                }
                delay(1000L)
            }
        }
    }

    private fun pushViaShizuku(isManual: Boolean) {
        when (val result = clipboard.readViaShizukuOnly(allowDuplicate = isManual)) {
            is ClipReadResult.FrameReady -> {
                handleLocalClip(result.frame, isManual = isManual)
            }
            ClipReadResult.SensitiveSkipped -> {
                showFluidCloudEvent("已跳过", "检测到敏感内容，已自动跳过")
            }
            ClipReadResult.ImageTooLarge -> {
                showFluidCloudEvent("未推送", "图片超过 10MB 上限，请改用系统分享发送")
            }
            ClipReadResult.Empty -> {
                if (isManual) {
                    showFluidCloudEvent("未推送", "当前剪切板为空或无支持内容")
                }
            }
            ClipReadResult.UnchangedOrEcho -> Unit
        }
    }

    /**
     * 在主线程（获得窗口焦点时）读取系统剪切板并推送至 Win11，结果实时反馈到流体云。
     */
    fun pushCurrentClipboard(isManual: Boolean) {
        when (val result = clipboard.readPrimaryClip(allowDuplicate = isManual)) {
            is ClipReadResult.FrameReady -> {
                handleLocalClip(result.frame, isManual = isManual)
            }
            ClipReadResult.SensitiveSkipped -> {
                showFluidCloudEvent("已跳过", "检测到敏感内容，已自动跳过")
            }
            ClipReadResult.ImageTooLarge -> {
                showFluidCloudEvent("未推送", "图片超过 10MB 上限，请改用系统分享发送")
            }
            ClipReadResult.Empty -> {
                if (isManual) {
                    showFluidCloudEvent("未推送", "当前剪切板为空或无支持内容")
                }
            }
            ClipReadResult.UnchangedOrEcho -> {
                // 自动触发时内容未变化，保持当前常驻状态不打扰
            }
        }
    }

    private fun sendSharedText(text: String) {
        val frame = ClipFrame.createText(text)
        val sent = trySendFrame(frame)
        if (sent) {
            val preview = text.replace('\n', ' ').take(18)
            showFluidCloudEvent("已分享", "已分享文字到电脑：$preview")
        } else {
            val reason = if (!lan.isConnected && !bt.isConnected) {
                "未连接到 Win11 电脑（局域网与蓝牙均未连接）"
            } else {
                "发送通道异常，文字未能送达电脑"
            }
            showFluidCloudEvent("未分享", reason, holdMs = 6500L, alert = true)
        }
    }

    private fun extractClipDataUris(intent: Intent): List<Uri> {
        val clip = intent.clipData ?: return emptyList()
        val list = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.uri?.let { list.add(it) }
        }
        return list
    }

    private suspend fun uploadFilesBatch(uris: List<Uri>) {
        uploadMutex.withLock {
            val ip = lan.connectedIp
            val port = lan.connectedPort
            val useLan = lan.isConnected && ip != null
            val useBt = !useLan && bt.isConnected
            if (!useLan && !useBt) {
                showFluidCloudEvent("未分享", "未连接到 Win11 电脑（局域网与蓝牙均未连接）", holdMs = 6500L, alert = true)
                showToast("请先启动同步并连接 Win11 电脑")
                return
            }

            val items = uris.mapIndexed { index, uri -> queryFileMeta(uri, index) }
            val allSizesKnown = items.all { it.size > 0L }
            val totalBatchBytes = if (allSizesKnown) items.sumOf { it.size } else -1L
            val batchId = UUID.randomUUID().toString()
            val totalCount = items.size

            restoreJob?.cancel()
            isUploading = true
            notifier.resetProgress()

            var completedBytes = 0L
            var errorMsg: String? = null

            try {
                for ((index, meta) in items.withIndex()) {
                    val initPct = if (totalBatchBytes > 0L) {
                        ((completedBytes * 100L) / totalBatchBytes).toInt().coerceIn(0, 100)
                    } else {
                        ((index * 100) / totalCount).coerceIn(0, 99)
                    }
                    emitUploadProgress(meta.name, index, totalCount, initPct, viaBluetooth = useBt, force = true)

                    val result = if (useLan && ip != null) {
                        lan.uploadFile(
                            context = this@ClipSyncService,
                            uri = meta.uri,
                            fileName = meta.name,
                            fileSize = meta.size,
                            ip = ip,
                            port = port,
                            token = token,
                            batchId = batchId,
                            batchIndex = index,
                            batchTotal = totalCount,
                            batchTotalBytes = totalBatchBytes,
                            onProgress = { sentBytes, fileSize ->
                                val pct = when {
                                    totalBatchBytes > 0L -> (((completedBytes + sentBytes) * 100L) / totalBatchBytes).toInt()
                                    fileSize > 0L -> ((sentBytes * 100L) / fileSize).toInt()
                                    else -> ((index * 100) / totalCount)
                                }.coerceIn(0, 100)
                                emitUploadProgress(meta.name, index, totalCount, pct, viaBluetooth = false, force = false)
                            }
                        )
                    } else {
                        val mime = contentResolver.getType(meta.uri)?.takeIf { it.isNotBlank() }
                            ?: "application/octet-stream"
                        bt.sendFile(
                            context = this@ClipSyncService,
                            uri = meta.uri,
                            transferId = UUID.randomUUID().toString(),
                            batchId = batchId,
                            batchIndex = index,
                            batchTotal = totalCount,
                            fileName = meta.name,
                            fileSize = meta.size,
                            mime = mime,
                            batchTotalBytes = totalBatchBytes,
                            onProgress = { sentBytes, fileSize ->
                                val pct = when {
                                    totalBatchBytes > 0L -> (((completedBytes + sentBytes) * 100L) / totalBatchBytes).toInt()
                                    fileSize > 0L -> ((sentBytes * 100L) / fileSize).toInt()
                                    else -> ((index * 100) / totalCount)
                                }.coerceIn(0, 100)
                                emitUploadProgress(meta.name, index, totalCount, pct, viaBluetooth = true, force = false)
                            }
                        )
                    }

                    if (result.isFailure) {
                        errorMsg = result.exceptionOrNull()?.message ?: "传输中断"
                        break
                    }

                    if (meta.size > 0L) {
                        completedBytes += meta.size
                    }
                }
                if (errorMsg == null) {
                    emitUploadProgress(items.last().name, totalCount - 1, totalCount, 100, viaBluetooth = useBt, force = true)
                    delay(250L)
                }
            } finally {
                isUploading = false
                notifier.resetProgress()
            }

            if (errorMsg == null) {
                val viaTag = if (useBt) "（蓝牙）" else ""
                val detail = if (totalCount == 1) {
                    "已分享「${items[0].name}」到电脑$viaTag，可直接 Ctrl+V"
                } else {
                    "已分享 $totalCount 个文件到电脑$viaTag，可直接 Ctrl+V"
                }
                showFluidCloudEvent("已分享", detail)
            } else {
                val channel = if (useBt) "蓝牙" else "局域网"
                showFluidCloudEvent("未分享", "文件发送失败（$channel）：$errorMsg", holdMs = 6500L, alert = true)
            }
        }
    }

    private fun emitUploadProgress(
        fileName: String,
        index: Int,
        totalCount: Int,
        percent: Int,
        viaBluetooth: Boolean,
        force: Boolean
    ) {
        emitTransferProgress(
            verb = "正在发送",
            fileName = fileName,
            index = index,
            totalCount = totalCount,
            percent = percent,
            viaBluetooth = viaBluetooth,
            force = force
        )
    }

    private fun showFluidCloudEvent(
        capsule: String,
        detail: String,
        holdMs: Long = 5000L,
        alert: Boolean = false
    ) {
        if (isUploading || isServiceDestroyed) return
        restoreJob?.cancel()
        publishState(
            capsule = capsule,
            uiDetail = detail,
            notifDetail = detail,
            force = true,
            alert = alert
        )
        restoreJob = scope.launch {
            delay(holdMs)
            if (!isUploading) {
                restoreSteadyStateNotification()
            }
        }
    }

    private fun restoreSteadyStateNotification() {
        val ip = lan.connectedIp
        when {
            lan.isConnected && ip != null -> {
                publishState(
                    capsule = "局域网",
                    uiDetail = "剪切板支持文本及10MB以内图片（超长文本请长按粘贴），其余请走系统分享",
                    notifDetail = "",
                    force = true
                )
            }
            bt.isConnected -> {
                publishState(
                    capsule = "蓝牙",
                    uiDetail = "剪切板仅支持纯文本（超长文本请长按粘贴），图片及其他内容请走系统分享",
                    notifDetail = "",
                    force = true
                )
            }
            else -> {
                publishState(
                    capsule = "待连接",
                    uiDetail = "等待 Win11 上线...",
                    notifDetail = "",
                    force = true
                )
            }
        }
    }

    private fun queryFileMeta(uri: Uri, index: Int): FileMeta {
        var name: String? = null
        var size = -1L

        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (size < 0L) {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0L) size = afd.length
                }
            } catch (_: Exception) {
            }
        }

        val resolvedName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "shared_${index + 1}.bin"

        return FileMeta(uri, resolvedName, size)
    }

    private fun showToast(text: String) {
        scope.launch(Dispatchers.Main) {
            Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDualModeLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                if (!lan.isConnected) {
                    val target = if (manualIp.isNotBlank()) {
                        manualIp to 45888
                    } else {
                        lan.discoverHostIp(3500)
                    }

                    if (target != null) {
                        lan.connect(target.first, target.second, token)
                        delay(4500)
                    }

                    if (!lan.isConnected && btMac.isNotBlank() && !bt.isConnected) {
                        // Wi-Fi 不可达时自动切入经典蓝牙 SPP 兜底
                        launch { bt.connectAndListen(btMac, token) }
                    }
                }
                delay(5000)
            }
        }
    }

    private fun trySendFrame(frame: ClipFrame): Boolean {
        if (lan.isConnected && lan.send(frame)) return true
        if (bt.isConnected && frame.type == FrameType.TEXT && bt.sendText(frame)) return true
        return false
    }

    private fun handleLocalClip(frame: ClipFrame, isManual: Boolean) {
        scope.launch {
            val sent = trySendFrame(frame)
            if (sent) {
                val desc = if (frame.type == FrameType.IMAGE) "已推送图片到电脑" else "已推送文字到电脑"
                showFluidCloudEvent("已推送", desc)
            } else {
                val reason = when {
                    !lan.isConnected && bt.isConnected && frame.type == FrameType.IMAGE ->
                        "蓝牙模式暂不支持图片，连 Wi-Fi 后可点「推送剪切板」"
                    !lan.isConnected && !bt.isConnected ->
                        "未连接电脑，连上后可点流体云「推送剪切板」"
                    else ->
                        if (isManual) "推送失败，请稍后重试" else "未推送，可点流体云「推送剪切板」补发"
                }
                showFluidCloudEvent("未推送", reason)
            }
        }
    }

    private fun handleRemoteClip(frame: ClipFrame) {
        when (frame.type) {
            FrameType.FILE_OFFER -> {
                scope.launch { downloadOfferedFiles(frame) }
                return
            }
            FrameType.FILE_START -> {
                handleBtFileStart(frame)
                return
            }
            FrameType.FILE_CHUNK -> {
                handleBtFileChunk(frame)
                return
            }
            FrameType.FILE_END -> {
                handleBtFileEnd()
                return
            }
            FrameType.FILE_ABORT -> {
                abortBtReceiveIfActive("电脑端已取消传输")
                return
            }
            else -> Unit
        }

        scope.launch(Dispatchers.Main) {
            clipboard.applyRemoteFrame(frame)
            val desc = if (frame.type == FrameType.IMAGE) "已从电脑接收图片" else "已从电脑接收文字"
            showFluidCloudEvent("已接收", desc)
        }
    }

    private fun handleBtFileStart(frame: ClipFrame) {
        synchronized(btReceiveLock) {
            cleanupBtReceiveSessionLocked(deletePending = true)
            try {
                val obj = JSONObject(frame.payload.toString(Charsets.UTF_8))
                val transferId = obj.optString("transferId")
                val batchId = obj.optString("batchId")
                val batchIndex = obj.optInt("batchIndex", 0)
                val batchTotal = obj.optInt("batchTotal", 1).coerceAtLeast(1)
                val fileName = obj.optString("name").ifBlank { "bt_file_${batchIndex + 1}.bin" }
                val fileSize = obj.optLong("size", -1L)
                val incomingBatchTotalBytes = obj.optLong("batchTotalBytes", -1L)
                val mime = obj.optString("mime").ifBlank { "application/octet-stream" }

                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ClipBridge")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val targetUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("无法创建保存文件：$fileName")
                val out = contentResolver.openOutputStream(targetUri)
                    ?: run {
                        try { contentResolver.delete(targetUri, null, null) } catch (_: Exception) {}
                        throw IllegalStateException("无法打开写入流")
                    }

                val isNewBatch = batchId.isBlank() || batchId != btBatchId || batchIndex == 0
                if (isNewBatch) {
                    btBatchId = batchId.ifBlank { null }
                    btBatchCompletedBytes = 0L
                    btBatchTotalBytes = if (incomingBatchTotalBytes > 0L) incomingBatchTotalBytes else -1L
                    notifier.resetProgress()
                } else if (incomingBatchTotalBytes > 0L && btBatchTotalBytes <= 0L) {
                    btBatchTotalBytes = incomingBatchTotalBytes
                }

                restoreJob?.cancel()
                isUploading = true

                btReceiveSession = BtReceiveSession(
                    transferId = transferId,
                    batchId = batchId,
                    batchIndex = batchIndex,
                    batchTotal = batchTotal,
                    fileName = fileName,
                    fileSize = fileSize,
                    targetUri = targetUri,
                    outputStream = out
                )

                val initPct = computeBtReceivePercent(receivedInFile = 0L, fileSize = fileSize, batchIndex = batchIndex, batchTotal = batchTotal)
                emitTransferProgress(
                    verb = "正在接收",
                    fileName = fileName,
                    index = batchIndex,
                    totalCount = batchTotal,
                    percent = initPct,
                    viaBluetooth = true,
                    force = true
                )
            } catch (e: Exception) {
                resetBtBatchStateLocked()
                isUploading = false
                notifier.resetProgress()
                showFluidCloudEvent("未接收", "蓝牙接收初始化失败：${e.message ?: "未知错误"}")
            }
        }
    }

    private fun handleBtFileChunk(frame: ClipFrame) {
        synchronized(btReceiveLock) {
            val session = btReceiveSession ?: return
            try {
                if (frame.payload.isNotEmpty()) {
                    session.outputStream.write(frame.payload)
                    session.receivedBytes += frame.payload.size
                }
                val pct = computeBtReceivePercent(
                    receivedInFile = session.receivedBytes,
                    fileSize = session.fileSize,
                    batchIndex = session.batchIndex,
                    batchTotal = session.batchTotal
                )
                emitTransferProgress(
                    verb = "正在接收",
                    fileName = session.fileName,
                    index = session.batchIndex,
                    totalCount = session.batchTotal,
                    percent = pct,
                    viaBluetooth = true,
                    force = false
                )
            } catch (e: Exception) {
                cleanupBtReceiveSessionLocked(deletePending = true)
                resetBtBatchStateLocked()
                isUploading = false
                notifier.resetProgress()
                showFluidCloudEvent("未接收", "蓝牙写入失败：${e.message ?: "存储异常"}")
            }
        }
    }

    private fun handleBtFileEnd() {
        var finishedName: String? = null
        var finishedTotal = 1
        var isBatchDone = false

        synchronized(btReceiveLock) {
            val session = btReceiveSession ?: return
            btReceiveSession = null
            try {
                session.outputStream.flush()
                session.outputStream.close()
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(session.targetUri, doneValues, null, null)
                finishedName = session.fileName
                finishedTotal = session.batchTotal
                isBatchDone = session.batchIndex + 1 >= session.batchTotal
                val fileCompletedBytes = if (session.fileSize > 0L) session.fileSize else session.receivedBytes
                btBatchCompletedBytes += fileCompletedBytes
                val endPct = if (isBatchDone) {
                    100
                } else {
                    computeBtReceivePercent(
                        receivedInFile = 0L,
                        fileSize = -1L,
                        batchIndex = session.batchIndex + 1,
                        batchTotal = session.batchTotal
                    )
                }
                emitTransferProgress(
                    verb = "正在接收",
                    fileName = session.fileName,
                    index = session.batchIndex,
                    totalCount = session.batchTotal,
                    percent = endPct,
                    viaBluetooth = true,
                    force = isBatchDone
                )
            } catch (e: Exception) {
                try { session.outputStream.close() } catch (_: Exception) {}
                try { contentResolver.delete(session.targetUri, null, null) } catch (_: Exception) {}
                resetBtBatchStateLocked()
                isUploading = false
                notifier.resetProgress()
                showFluidCloudEvent("未接收", "蓝牙保存失败：${e.message ?: "存储异常"}")
                return
            }

            if (isBatchDone) {
                resetBtBatchStateLocked()
                isUploading = false
                notifier.resetProgress()
            }
        }

        if (isBatchDone && finishedName != null) {
            val detail = if (finishedTotal == 1) {
                "已接收「$finishedName」（蓝牙）到 Download/ClipBridge"
            } else {
                "已接收 $finishedTotal 个文件（蓝牙）到 Download/ClipBridge"
            }
            showFluidCloudEvent("已接收", detail)
        }
    }

    private fun computeBtReceivePercent(
        receivedInFile: Long,
        fileSize: Long,
        batchIndex: Int,
        batchTotal: Int
    ): Int {
        return when {
            btBatchTotalBytes > 0L -> (((btBatchCompletedBytes + receivedInFile) * 100L) / btBatchTotalBytes).toInt()
            fileSize > 0L -> ((receivedInFile * 100L) / fileSize).toInt()
            else -> ((batchIndex * 100) / batchTotal.coerceAtLeast(1))
        }.coerceIn(0, 100)
    }

    private fun resetBtBatchStateLocked() {
        btBatchId = null
        btBatchCompletedBytes = 0L
        btBatchTotalBytes = -1L
    }

    private fun abortBtReceiveIfActive(reason: String) {
        val hadActive: Boolean
        synchronized(btReceiveLock) {
            hadActive = btReceiveSession != null
            cleanupBtReceiveSessionLocked(deletePending = true)
            resetBtBatchStateLocked()
            if (hadActive) {
                isUploading = false
                notifier.resetProgress()
            }
        }
        if (hadActive && !isServiceDestroyed) {
            showFluidCloudEvent("未接收", "蓝牙文件接收中断：$reason", holdMs = 6500L, alert = true)
        }
    }

    private fun cleanupBtReceiveSessionLocked(deletePending: Boolean) {
        val session = btReceiveSession ?: return
        btReceiveSession = null
        try { session.outputStream.close() } catch (_: Exception) {}
        if (deletePending) {
            try { contentResolver.delete(session.targetUri, null, null) } catch (_: Exception) {}
        }
    }

    private suspend fun downloadOfferedFiles(frame: ClipFrame) {
        val offers = parseFileOffers(frame.payload.toString(Charsets.UTF_8))
        if (offers.isEmpty()) return

        uploadMutex.withLock {
            val ip = lan.connectedIp
            val port = lan.connectedPort
            if (!lan.isConnected || ip == null) {
                showFluidCloudEvent("未接收", "局域网未连接，无法接收文件")
                return
            }

            val totalCount = offers.size
            val allSizesKnown = offers.all { it.size > 0L }
            val totalBatchBytes = if (allSizesKnown) offers.sumOf { it.size } else -1L

            restoreJob?.cancel()
            isUploading = true
            notifier.resetProgress()

            var completedBytes = 0L
            var errorMsg: String? = null

            try {
                for ((index, offer) in offers.withIndex()) {
                    val initPct = if (totalBatchBytes > 0L) {
                        ((completedBytes * 100L) / totalBatchBytes).toInt().coerceIn(0, 100)
                    } else {
                        ((index * 100) / totalCount).coerceIn(0, 99)
                    }
                    emitTransferProgress("正在接收", offer.name, index, totalCount, initPct, force = true)

                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, offer.name)
                        put(MediaStore.Downloads.MIME_TYPE, offer.mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ClipBridge")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val targetUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (targetUri == null) {
                        errorMsg = "无法创建保存文件：${offer.name}"
                        break
                    }

                    val result = try {
                        val out = contentResolver.openOutputStream(targetUri)
                            ?: throw IllegalStateException("无法打开写入流")
                        out.use { stream ->
                            lan.downloadFile(
                                ip = ip,
                                port = port,
                                token = token,
                                fileId = offer.id,
                                outputStream = stream,
                                totalBytes = offer.size,
                                onProgress = { receivedBytes, fileSize ->
                                    val pct = when {
                                        totalBatchBytes > 0L -> (((completedBytes + receivedBytes) * 100L) / totalBatchBytes).toInt()
                                        fileSize > 0L -> ((receivedBytes * 100L) / fileSize).toInt()
                                        else -> ((index * 100) / totalCount)
                                    }.coerceIn(0, 100)
                                    emitTransferProgress("正在接收", offer.name, index, totalCount, pct, force = false)
                                }
                            )
                        }
                    } catch (e: Exception) {
                        Result.failure(e)
                    }

                    if (result.isFailure) {
                        try { contentResolver.delete(targetUri, null, null) } catch (_: Exception) {}
                        errorMsg = result.exceptionOrNull()?.message ?: "下载中断"
                        break
                    }

                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    contentResolver.update(targetUri, doneValues, null, null)

                    if (offer.size > 0L) {
                        completedBytes += offer.size
                    }
                }

                if (errorMsg == null) {
                    emitTransferProgress("正在接收", offers.last().name, totalCount - 1, totalCount, 100, force = true)
                    delay(250L)
                }
            } finally {
                isUploading = false
                notifier.resetProgress()
            }

            if (errorMsg == null) {
                val detail = if (totalCount == 1) {
                    "已接收「${offers[0].name}」到 Download/ClipBridge"
                } else {
                    "已接收 $totalCount 个文件到 Download/ClipBridge"
                }
                showFluidCloudEvent("已接收", detail)
            } else {
                showFluidCloudEvent("未接收", "接收失败：$errorMsg", holdMs = 6500L, alert = true)
            }
        }
    }

    private fun parseFileOffers(jsonText: String): List<RemoteFileOffer> {
        return try {
            val root = JSONObject(jsonText)
            val arr = root.optJSONArray("files") ?: return emptyList()
            val list = ArrayList<RemoteFileOffer>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val name = obj.optString("name").ifBlank { "win11_file_${i + 1}.bin" }
                val size = obj.optLong("size", -1L)
                val mime = obj.optString("mime").ifBlank { "application/octet-stream" }
                if (id.isNotBlank()) {
                    list.add(RemoteFileOffer(id, name, size, mime))
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun emitTransferProgress(
        verb: String,
        fileName: String,
        index: Int,
        totalCount: Int,
        percent: Int,
        viaBluetooth: Boolean = false,
        force: Boolean
    ) {
        val pct = percent.coerceIn(0, 100)
        val capsule = when {
            pct < 10 -> "\u2007\u2007\u2007$pct%"
            pct < 100 -> "\u2007\u2007$pct%"
            else -> "\u2007100%"
        }
        val baseDetail = if (totalCount == 1) {
            "$verb $fileName ($pct%)"
        } else {
            "[${index + 1}/$totalCount] $fileName · $pct%"
        }
        val detail = if (viaBluetooth) {
            "蓝牙传输中（速度较慢，大文件建议连同一 Wi-Fi）· $baseDetail"
        } else {
            baseDetail
        }
        emitProgress(capsule, detail, pct, force)
    }

    private fun emitProgress(capsule: String, detail: String, pct: Int, force: Boolean) {
        if (notifier.updateProgress(capsule, detail, pct, fluidCloudEnabled, force)) {
            _state.value = SyncUiState(true, "$pct%", detail)
        }
    }

    private fun publishState(
        capsule: String,
        uiDetail: String,
        notifDetail: String = uiDetail,
        force: Boolean = false,
        alert: Boolean = false
    ) {
        if (isServiceDestroyed) return
        _state.value = SyncUiState(true, capsule, uiDetail)
        notifier.update(
            capsuleText = capsule,
            detailText = notifDetail,
            enableFluidCloud = fluidCloudEnabled,
            force = force,
            alert = alert
        )
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        instance = null
        lanConnectedFlag = false
        btConnectedFlag = false
        synchronized(btReceiveLock) {
            cleanupBtReceiveSessionLocked(deletePending = true)
        }
        restoreJob?.cancel()
        shizukuWatchJob?.cancel()
        loopJob?.cancel()
        clipboard.stop()
        lan.disconnect()
        bt.disconnect()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifier.cancel()
        _state.value = SyncUiState(false, "未启动", "同步服务已关闭")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class FileMeta(val uri: Uri, val name: String, val size: Long)
    private data class RemoteFileOffer(val id: String, val name: String, val size: Long, val mime: String)
    private class BtReceiveSession(
        val transferId: String,
        val batchId: String,
        val batchIndex: Int,
        val batchTotal: Int,
        val fileName: String,
        val fileSize: Long,
        val targetUri: Uri,
        val outputStream: OutputStream,
        var receivedBytes: Long = 0L
    )
}
