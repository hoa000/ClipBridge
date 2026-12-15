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
import com.clipbridge.x8.transport.CloudRelayClient
import com.clipbridge.x8.transport.LanDiscoveryAndWs
import com.clipbridge.x8.transport.TransportChannel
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
import org.json.JSONObject
import java.io.OutputStream
import java.util.UUID

data class SyncUiState(
    val running: Boolean = false,
    val modeLabel: String = "未启动",
    val detail: String = "点击下方开关启动同步",
    val channel: TransportChannel = TransportChannel.NONE
)

class ClipSyncService : Service() {
    companion object {
        const val ACTION_SEND_FILES = "com.clipbridge.x8.action.SEND_FILES"
        const val ACTION_SEND_SHARED_TEXT = "com.clipbridge.x8.action.SEND_SHARED_TEXT"
        const val ACTION_PUSH_CLIPBOARD = "com.clipbridge.x8.action.PUSH_CLIPBOARD"
        const val EXTRA_SHARED_TEXT = "shared_text"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_MANUAL_IP = "manual_ip"
        const val EXTRA_MESH_IP = "mesh_ip"
        const val EXTRA_BT_MAC = "bt_mac"
        const val EXTRA_FLUID_CLOUD = "fluid_cloud"
        const val EXTRA_RELAY_ENABLED = "relay_enabled"
        const val EXTRA_RELAY_URL = "relay_url"
        const val EXTRA_RELAY_PASSPHRASE = "relay_passphrase"

        private const val USB_HOST = "127.0.0.1"
        private const val DEFAULT_PORT = 45888
        private const val USB_PROBE_INTERVAL_MS = 5_000L
        private const val LAN_PROBE_INTERVAL_MS = 15_000L
        private const val MESH_PROBE_INTERVAL_MS = 15_000L
        private const val CLOUD_BEFORE_BT_GRACE_MS = 5_000L
        private const val DEDUP_WINDOW_MS = 5_000L

        private val _state = MutableStateFlow(SyncUiState())
        val state: StateFlow<SyncUiState> = _state

        @Volatile
        private var instance: ClipSyncService? = null

        @Volatile
        private var activeChannelFlag: TransportChannel = TransportChannel.NONE

        fun isRunning(): Boolean = instance != null
        fun currentChannel(): TransportChannel = activeChannelFlag
        fun isLanConnected(): Boolean = activeChannelFlag.isDirectTcp
        fun isAnyConnected(): Boolean = activeChannelFlag != TransportChannel.NONE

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

    private sealed class SendFrameResult {
        data class Sent(val channel: TransportChannel) : SendFrameResult()
        data class CloudTooLarge(val notice: String) : SendFrameResult()
        data object BtImageUnsupported : SendFrameResult()
        data object NotConnected : SendFrameResult()
        data object Failed : SendFrameResult()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()
    private val remoteDedupLock = Any()
    private val recentRemoteHashes = HashMap<String, Long>()

    private lateinit var notifier: FluidCloudNotifier
    private lateinit var clipboard: AndroidClipboardManager
    private lateinit var lan: LanDiscoveryAndWs
    private lateinit var cloud: CloudRelayClient
    private lateinit var bt: BluetoothSppClient

    private var token = ""
    private var manualIp = ""
    private var meshIp = ""
    private var btMac = ""
    private var fluidCloudEnabled = true
    private var relayEnabled = true
    private var relayUrl = CloudRelayClient.DEFAULT_RELAY_URL
    private var relayPassphrase = ""

    private var hasStartedForeground = false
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
            onStateChanged = { connected, ip, channel ->
                if (isServiceDestroyed) return@LanDiscoveryAndWs
                if (connected) {
                    if (channel == TransportChannel.LAN && manualIp.isBlank() && !ip.isNullOrBlank()) {
                        manualIp = ip
                        getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
                            .edit()
                            .putString("manual_ip", ip)
                            .apply()
                    }
                    // 高优先级通道连接成功后，自动断开云端中转与蓝牙以省电省流量
                    cloud.stop()
                    bt.disconnect()
                }
                refreshActiveChannelAndNotify()
            },
            onFrameReceived = { frame ->
                if (!isServiceDestroyed) handleRemoteClip(frame)
            }
        )

        cloud = CloudRelayClient(
            onStateChanged = { connected ->
                if (isServiceDestroyed) return@CloudRelayClient
                if (connected && !lan.isConnected && !isUploading) {
                    // 云端优先级高于蓝牙，连上后自动断开蓝牙兜底
                    bt.disconnect()
                }
                refreshActiveChannelAndNotify()
            },
            onFrameReceived = { frame ->
                if (!isServiceDestroyed) handleRemoteClip(frame)
            }
        )

        bt = BluetoothSppClient(
            context = this,
            onStateChanged = { connected ->
                if (isServiceDestroyed) return@BluetoothSppClient
                if (!connected) {
                    abortBtReceiveIfActive("蓝牙连接已断开")
                }
                refreshActiveChannelAndNotify()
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

                when {
                    lan.isConnected || bt.isConnected -> scope.launch { uploadFilesBatch(uris) }
                    cloud.isConnected -> {
                        val notice = cloud.limitNoticeText
                        showFluidCloudEvent("未分享", notice, holdMs = 6500L, alert = true)
                        showToast(notice)
                    }
                    else -> {
                        showFluidCloudEvent("未分享", "未连接到 Win11 电脑（所有通道均未连接）", holdMs = 6500L, alert = true)
                        showToast("请先启动同步并连接 Win11 电脑")
                    }
                }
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
        val oldToken = token
        val oldManualIp = manualIp
        val oldMeshIp = meshIp
        val oldRelayEnabled = relayEnabled
        val oldRelayUrl = relayUrl
        val oldRelayPass = relayPassphrase

        token = (intent?.getStringExtra(EXTRA_TOKEN) ?: prefs.getString("token", "").orEmpty()).trim()
        manualIp = (intent?.getStringExtra(EXTRA_MANUAL_IP) ?: prefs.getString("manual_ip", "").orEmpty()).trim()
        meshIp = (intent?.getStringExtra(EXTRA_MESH_IP) ?: prefs.getString("mesh_ip", "").orEmpty()).trim()
        btMac = (intent?.getStringExtra(EXTRA_BT_MAC) ?: prefs.getString("bt_mac", "").orEmpty()).trim()
        fluidCloudEnabled = if (intent != null && intent.hasExtra(EXTRA_FLUID_CLOUD)) {
            intent.getBooleanExtra(EXTRA_FLUID_CLOUD, true)
        } else {
            prefs.getBoolean("fluid_cloud", true)
        }
        relayEnabled = if (intent != null && intent.hasExtra(EXTRA_RELAY_ENABLED)) {
            intent.getBooleanExtra(EXTRA_RELAY_ENABLED, true)
        } else {
            prefs.getBoolean("relay_enabled", true)
        }
        relayUrl = CloudRelayClient.normalizeUrl(
            if (intent != null && intent.hasExtra(EXTRA_RELAY_URL)) {
                intent.getStringExtra(EXTRA_RELAY_URL)
            } else {
                prefs.getString("relay_url", CloudRelayClient.DEFAULT_RELAY_URL)
            }
        )
        relayPassphrase = (if (intent != null && intent.hasExtra(EXTRA_RELAY_PASSPHRASE)) {
            intent.getStringExtra(EXTRA_RELAY_PASSPHRASE).orEmpty()
        } else {
            prefs.getString("relay_passphrase", "").orEmpty()
        }).trim()

        if (!hasStartedForeground) {
            val initNotification = notifier.buildNotification(
                capsuleText = "待连接",
                detailText = "正在自动探测连接通道",
                enableFluidCloud = fluidCloudEnabled
            )
            try {
                startForeground(
                    FluidCloudNotifier.NOTIFICATION_ID,
                    initNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (_: Exception) {
                _state.value = SyncUiState(false, "未启动", "前台服务启动受限，请点开应用主页重试", TransportChannel.NONE)
                ClipSyncTileService.requestUpdate(this)
                stopSelf()
                return START_NOT_STICKY
            }
            hasStartedForeground = true
            clipboard.start()
            _state.value = SyncUiState(true, "待连接", "正在搜索 Win11 电脑...", TransportChannel.NONE)
            ClipSyncTileService.requestUpdate(this)
            startMultiChannelLoop()
            startShizukuWatchLoop()
        } else {
            // 配置热更新：按需平滑重连受影响的通道
            if (token != oldToken) {
                lan.disconnect()
                bt.disconnect()
                cloud.stop()
            } else {
                if (lan.isConnected && lan.connectedChannel == TransportChannel.LAN &&
                    manualIp.isNotBlank() && manualIp != oldManualIp
                ) {
                    lan.disconnect()
                }
                if (lan.isConnected && lan.connectedChannel == TransportChannel.MESH && meshIp != oldMeshIp) {
                    lan.disconnect()
                }
                if (!relayEnabled) {
                    cloud.stop()
                } else if (cloud.isActiveDesired &&
                    (relayUrl != oldRelayUrl || relayPassphrase != oldRelayPass || !oldRelayEnabled)
                ) {
                    cloud.stop()
                    if (!lan.isConnected && token.isNotBlank()) {
                        cloud.start(relayUrl, token, relayPassphrase)
                    }
                }
            }
            restoreSteadyStateNotification()
        }

        return START_STICKY
    }

    private fun computeActiveChannel(): TransportChannel {
        if (lan.isConnected) {
            return when (lan.connectedChannel) {
                TransportChannel.USB,
                TransportChannel.LAN,
                TransportChannel.MESH -> lan.connectedChannel
                else -> TransportChannel.LAN
            }
        }
        if (cloud.isConnected) return TransportChannel.CLOUD_RELAY
        if (bt.isConnected) return TransportChannel.BLUETOOTH
        return TransportChannel.NONE
    }

    private fun refreshActiveChannelAndNotify() {
        val current = computeActiveChannel()
        activeChannelFlag = current
        if (!isUploading) {
            restoreSteadyStateNotification()
        }
    }

    private fun startShizukuWatchLoop() {
        shizukuWatchJob?.cancel()
        shizukuWatchJob = scope.launch {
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
            is ClipReadResult.FrameReady -> handleLocalClip(result.frame, isManual = isManual)
            ClipReadResult.SensitiveSkipped -> showFluidCloudEvent("已跳过", "检测到敏感内容，已自动跳过")
            ClipReadResult.ImageTooLarge -> showFluidCloudEvent("未推送", "图片超过 10MB 上限，请改用系统分享发送")
            ClipReadResult.Empty -> {
                if (isManual) showFluidCloudEvent("未推送", "当前剪切板为空或无支持内容")
            }
            ClipReadResult.UnchangedOrEcho -> Unit
        }
    }

    fun pushCurrentClipboard(isManual: Boolean) {
        when (val result = clipboard.readPrimaryClip(allowDuplicate = isManual)) {
            is ClipReadResult.FrameReady -> handleLocalClip(result.frame, isManual = isManual)
            ClipReadResult.SensitiveSkipped -> showFluidCloudEvent("已跳过", "检测到敏感内容，已自动跳过")
            ClipReadResult.ImageTooLarge -> showFluidCloudEvent("未推送", "图片超过 10MB 上限，请改用系统分享发送")
            ClipReadResult.Empty -> {
                if (isManual) showFluidCloudEvent("未推送", "当前剪切板为空或无支持内容")
            }
            ClipReadResult.UnchangedOrEcho -> Unit
        }
    }

    private fun sendSharedText(text: String) {
        val frame = ClipFrame.createText(text)
        when (val res = trySendFrame(frame)) {
            is SendFrameResult.Sent -> {
                val preview = text.replace('\n', ' ').take(18)
                showFluidCloudEvent("已分享", "已分享文字到电脑（${res.channel.capsuleLabel}）：$preview")
            }
            is SendFrameResult.CloudTooLarge -> {
                showFluidCloudEvent("未分享", res.notice, holdMs = 6500L, alert = true)
            }
            SendFrameResult.NotConnected -> {
                showFluidCloudEvent("未分享", "未连接到 Win11 电脑（所有通道均未连接）", holdMs = 6500L, alert = true)
            }
            else -> {
                showFluidCloudEvent("未分享", "发送通道异常，文字未能送达电脑", holdMs = 6500L, alert = true)
            }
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
            val directChannel = lan.connectedChannel
            val useDirect = lan.isConnected && ip != null
            val useBt = !useDirect && bt.isConnected
            if (!useDirect && !useBt) {
                if (cloud.isConnected) {
                    val notice = cloud.limitNoticeText
                    showFluidCloudEvent("未分享", notice, holdMs = 6500L, alert = true)
                    showToast(notice)
                } else {
                    showFluidCloudEvent("未分享", "未连接到 Win11 电脑（所有通道均未连接）", holdMs = 6500L, alert = true)
                    showToast("请先启动同步并连接 Win11 电脑")
                }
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

                    val result = if (useDirect) {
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
                val viaTag = if (useBt) "（蓝牙）" else "（${directChannel.capsuleLabel}）"
                val detail = if (totalCount == 1) {
                    "已分享「${items[0].name}」到电脑$viaTag，可直接 Ctrl+V"
                } else {
                    "已分享 $totalCount 个文件到电脑$viaTag，可直接 Ctrl+V"
                }
                showFluidCloudEvent("已分享", detail)
            } else {
                val channelName = if (useBt) "蓝牙" else directChannel.capsuleLabel
                showFluidCloudEvent("未分享", "文件发送失败（$channelName）：$errorMsg", holdMs = 6500L, alert = true)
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
            channel = computeActiveChannel(),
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
        val current = computeActiveChannel()
        activeChannelFlag = current
        val detail = when (current) {
            TransportChannel.USB ->
                "USB 有线直连，全功能支持文本、10MB 图片与无限大文件流式传输"
            TransportChannel.LAN ->
                "Wi-Fi 局域网直连，支持文本、10MB 图片与双向大文件传输"
            TransportChannel.MESH ->
                "虚拟组网直连（${lan.connectedIp.orEmpty()}），支持文本、10MB 图片与双向文件传输"
            TransportChannel.CLOUD_RELAY ->
                if (cloud.isPublicBroker) {
                    "云端加密中转（公共节点），支持纯文本与 2MB 内图片，传文件请连同一 Wi-Fi 或 USB"
                } else {
                    "云端加密中转（自定义私服），支持纯文本与 10MB 内图片，传文件请连同一 Wi-Fi 或 USB"
                }
            TransportChannel.BLUETOOTH ->
                "经典蓝牙离线兜底，剪切板仅支持纯文本，文件请走系统分享"
            else ->
                "等待 Win11 上线（自动探测 USB / Wi-Fi / 组网 / 云端 / 蓝牙）..."
        }
        val notifDetail = when (current) {
            TransportChannel.USB -> "USB 直连 · 支持文本/图片/文件"
            TransportChannel.LAN -> "Wi-Fi 局域网 · 支持文本/图片/文件"
            TransportChannel.MESH -> "虚拟组网直连 · 支持文本/图片/文件"
            TransportChannel.CLOUD_RELAY -> "云端加密中转 · 支持文本与图片"
            TransportChannel.BLUETOOTH -> "经典蓝牙兜底 · 仅支持纯文本"
            else -> "正在自动探测连接通道"
        }
        publishState(
            capsule = current.capsuleLabel,
            uiDetail = detail,
            notifDetail = notifDetail,
            channel = current,
            force = true
        )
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

    /**
     * 多通道统一优先级调度与后台抢占循环：
     * USB > Wi-Fi > (Wi-Fi Direct 预留) > 虚拟组网 > 云端加密中转 > 经典蓝牙 SPP
     */
    private fun startMultiChannelLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            var lastUsbProbeMs = 0L
            var lastLanProbeMs = 0L
            var lastMeshProbeMs = 0L
            var cloudGraceStartMs = 0L

            while (isActive && !isServiceDestroyed) {
                val now = System.currentTimeMillis()
                val current = computeActiveChannel()
                activeChannelFlag = current

                if (token.isBlank()) {
                    cloudGraceStartMs = 0L
                    delay(2000L)
                    continue
                }

                when (current) {
                    TransportChannel.USB -> {
                        cloudGraceStartMs = 0L
                        // 最高优先级，确保云端和蓝牙已断开
                        if (cloud.isActiveDesired) cloud.stop()
                        if (bt.isConnected) bt.disconnect()
                        delay(2000L)
                    }

                    TransportChannel.LAN -> {
                        cloudGraceStartMs = 0L
                        if (cloud.isActiveDesired) cloud.stop()
                        if (bt.isConnected) bt.disconnect()
                        // 处于 Wi-Fi 时每 5 秒轻探一次 USB 有线直连
                        if (!isUploading && now - lastUsbProbeMs >= USB_PROBE_INTERVAL_MS) {
                            lastUsbProbeMs = now
                            if (lan.probeTcpReachable(USB_HOST, DEFAULT_PORT, 800)) {
                                lan.connectAndAwait(USB_HOST, DEFAULT_PORT, token, TransportChannel.USB, 1000L)
                            }
                        }
                        delay(1500L)
                    }

                    TransportChannel.MESH -> {
                        cloudGraceStartMs = 0L
                        if (cloud.isActiveDesired) cloud.stop()
                        if (bt.isConnected) bt.disconnect()
                        if (!isUploading) {
                            // 1) 每 5 秒轻探 USB
                            if (now - lastUsbProbeMs >= USB_PROBE_INTERVAL_MS) {
                                lastUsbProbeMs = now
                                if (lan.probeTcpReachable(USB_HOST, DEFAULT_PORT, 800)) {
                                    if (lan.connectAndAwait(USB_HOST, DEFAULT_PORT, token, TransportChannel.USB, 1000L)) {
                                        continue
                                    }
                                }
                            }
                            // 2) 每 15 秒轻探局域网 Wi-Fi，回到同一 Wi-Fi 后无缝切回
                            if (now - lastLanProbeMs >= LAN_PROBE_INTERVAL_MS) {
                                lastLanProbeMs = now
                                val lanTarget = probeLanTarget(udpTimeoutMs = 1800)
                                if (lanTarget != null) {
                                    lan.connectAndAwait(lanTarget.first, lanTarget.second, token, TransportChannel.LAN, 3000L)
                                }
                            }
                        }
                        delay(1500L)
                    }

                    TransportChannel.CLOUD_RELAY,
                    TransportChannel.BLUETOOTH -> {
                        cloudGraceStartMs = 0L
                        if (current == TransportChannel.CLOUD_RELAY && bt.isConnected && !isUploading) {
                            bt.disconnect()
                        }
                        if (!isUploading) {
                            // 1) 每 5 秒轻探 USB
                            if (now - lastUsbProbeMs >= USB_PROBE_INTERVAL_MS) {
                                lastUsbProbeMs = now
                                if (lan.probeTcpReachable(USB_HOST, DEFAULT_PORT, 800)) {
                                    if (lan.connectAndAwait(USB_HOST, DEFAULT_PORT, token, TransportChannel.USB, 1000L)) {
                                        continue
                                    }
                                }
                            }
                            // 2) 每 15 秒轻探局域网 Wi-Fi
                            if (now - lastLanProbeMs >= LAN_PROBE_INTERVAL_MS) {
                                lastLanProbeMs = now
                                val lanTarget = probeLanTarget(udpTimeoutMs = 1800)
                                if (lanTarget != null) {
                                    if (lan.connectAndAwait(lanTarget.first, lanTarget.second, token, TransportChannel.LAN, 3000L)) {
                                        continue
                                    }
                                }
                            }
                            // 3) 每 15 秒轻探虚拟组网（若已配置）
                            if (meshIp.isNotBlank() && now - lastMeshProbeMs >= MESH_PROBE_INTERVAL_MS) {
                                lastMeshProbeMs = now
                                if (lan.probeTcpReachable(meshIp, DEFAULT_PORT, 1500)) {
                                    if (lan.connectAndAwait(meshIp, DEFAULT_PORT, token, TransportChannel.MESH, 3000L)) {
                                        continue
                                    }
                                }
                            }
                            // 若当前在蓝牙但启用了云端中转，则后台保持云端重连
                            if (current == TransportChannel.BLUETOOTH && relayEnabled && !cloud.isActiveDesired) {
                                cloud.start(relayUrl, token, relayPassphrase)
                            }
                        }
                        delay(1500L)
                    }

                    else -> {
                        // 当前待连接：严格按优先级 USB → LAN → (Wi-Fi Direct 预留) → MESH → 云端 → 蓝牙 依次尝试
                        lastUsbProbeMs = now
                        if (lan.probeTcpReachable(USB_HOST, DEFAULT_PORT, 800)) {
                            if (lan.connectAndAwait(USB_HOST, DEFAULT_PORT, token, TransportChannel.USB, 1000L)) {
                                continue
                            }
                        }

                        lastLanProbeMs = System.currentTimeMillis()
                        val lanTarget = probeLanTarget(udpTimeoutMs = 2500)
                        if (lanTarget != null) {
                            if (lan.connectAndAwait(lanTarget.first, lanTarget.second, token, TransportChannel.LAN, 3000L)) {
                                continue
                            }
                        }

                        if (meshIp.isNotBlank()) {
                            lastMeshProbeMs = System.currentTimeMillis()
                            if (lan.probeTcpReachable(meshIp, DEFAULT_PORT, 1500)) {
                                if (lan.connectAndAwait(meshIp, DEFAULT_PORT, token, TransportChannel.MESH, 3000L)) {
                                    continue
                                }
                            }
                        }

                        if (relayEnabled) {
                            if (!cloud.isActiveDesired) {
                                cloud.start(relayUrl, token, relayPassphrase)
                                cloudGraceStartMs = System.currentTimeMillis()
                            } else if (cloudGraceStartMs == 0L) {
                                cloudGraceStartMs = System.currentTimeMillis()
                            }
                        } else {
                            cloudGraceStartMs = 0L
                            if (cloud.isActiveDesired) {
                                cloud.stop()
                            }
                        }

                        // 若启用了云端中转，预留短暂握手窗口后再启动蓝牙兜底，避免蓝牙抢跑
                        val waitingForCloudGrace = relayEnabled &&
                            cloud.isActiveDesired &&
                            !cloud.isConnected &&
                            cloudGraceStartMs > 0L &&
                            (System.currentTimeMillis() - cloudGraceStartMs) < CLOUD_BEFORE_BT_GRACE_MS

                        // 若云端未连上（如无外网或关闭云端），自动尝试经典蓝牙 SPP 离线兜底
                        if (!waitingForCloudGrace && !lan.isConnected && !cloud.isConnected && btMac.isNotBlank() && !bt.isConnected) {
                            launch { bt.connectAndListen(btMac, token) }
                        }

                        delay(if (waitingForCloudGrace) 1000L else 3000L)
                    }
                }
            }
        }
    }

    private suspend fun probeLanTarget(udpTimeoutMs: Int): Pair<String, Int>? {
        val savedLanIp = manualIp
        if (savedLanIp.isNotBlank() && lan.probeTcpReachable(savedLanIp, DEFAULT_PORT, 1000)) {
            return savedLanIp to DEFAULT_PORT
        }
        return lan.discoverHostIp(udpTimeoutMs)
    }

    /**
     * 单主通道发送：严格只选择当前最高优先级已连接通道发送一次，绝不向多个通道同时广播。
     */
    private fun trySendFrame(frame: ClipFrame): SendFrameResult {
        return when (val channel = computeActiveChannel()) {
            TransportChannel.USB,
            TransportChannel.LAN,
            TransportChannel.MESH -> {
                if (lan.send(frame)) SendFrameResult.Sent(channel) else SendFrameResult.Failed
            }
            TransportChannel.CLOUD_RELAY -> {
                if (frame.payload.size > cloud.maxPayloadBytes) {
                    SendFrameResult.CloudTooLarge(cloud.limitNoticeText)
                } else if (cloud.sendFrame(frame)) {
                    SendFrameResult.Sent(channel)
                } else {
                    SendFrameResult.Failed
                }
            }
            TransportChannel.BLUETOOTH -> {
                if (frame.type == FrameType.IMAGE) {
                    SendFrameResult.BtImageUnsupported
                } else if (bt.sendText(frame)) {
                    SendFrameResult.Sent(channel)
                } else {
                    SendFrameResult.Failed
                }
            }
            else -> SendFrameResult.NotConnected
        }
    }

    private fun handleLocalClip(frame: ClipFrame, isManual: Boolean) {
        scope.launch {
            when (val res = trySendFrame(frame)) {
                is SendFrameResult.Sent -> {
                    val desc = if (frame.type == FrameType.IMAGE) {
                        "已推送图片到电脑（${res.channel.capsuleLabel}）"
                    } else {
                        "已推送文字到电脑（${res.channel.capsuleLabel}）"
                    }
                    showFluidCloudEvent("已推送", desc)
                }
                is SendFrameResult.CloudTooLarge -> {
                    showFluidCloudEvent("未推送", res.notice, holdMs = 6500L, alert = true)
                }
                SendFrameResult.BtImageUnsupported -> {
                    showFluidCloudEvent("未推送", "蓝牙模式暂不支持图片，连 Wi-Fi / USB 后可点「推送剪切板」")
                }
                SendFrameResult.NotConnected -> {
                    showFluidCloudEvent("未推送", "未连接电脑，连上后可点流体云「推送剪切板」")
                }
                SendFrameResult.Failed -> {
                    val reason = if (isManual) "推送失败，请稍后重试" else "未推送，可点流体云「推送剪切板」补发"
                    showFluidCloudEvent("未推送", reason)
                }
            }
        }
    }

    private fun isDuplicateRemoteFrame(hashHex: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(remoteDedupLock) {
            val iter = recentRemoteHashes.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (now - entry.value >= DEDUP_WINDOW_MS) {
                    iter.remove()
                }
            }
            val prev = recentRemoteHashes[hashHex]
            if (prev != null && now - prev < DEDUP_WINDOW_MS) {
                return true
            }
            recentRemoteHashes[hashHex] = now
            return false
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
            FrameType.TEXT,
            FrameType.IMAGE -> {
                if (isDuplicateRemoteFrame(frame.hashHex)) return
            }
            else -> return
        }

        scope.launch(Dispatchers.Main) {
            val applied = clipboard.applyRemoteFrame(frame)
            if (applied) {
                val desc = if (frame.type == FrameType.IMAGE) "已从电脑接收图片" else "已从电脑接收文字"
                showFluidCloudEvent("已接收", desc)
            } else {
                val desc = if (frame.type == FrameType.IMAGE) {
                    "后台写入图片剪切板被系统拦截，请授权 Shizuku 或切回前台"
                } else {
                    "后台写入文字剪切板被系统拦截，请授权 Shizuku 或切回前台"
                }
                showFluidCloudEvent("未接收", desc, holdMs = 5000L, alert = true)
            }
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
                showFluidCloudEvent("未接收", "直连通道未连接，无法接收文件")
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
            "蓝牙传输中（速度较慢，大文件建议连同一 Wi-Fi 或 USB）· $baseDetail"
        } else {
            baseDetail
        }
        emitProgress(capsule, detail, pct, force)
    }

    private fun emitProgress(capsule: String, detail: String, pct: Int, force: Boolean) {
        if (notifier.updateProgress(capsule, detail, pct, fluidCloudEnabled, force)) {
            _state.value = SyncUiState(true, "$pct%", detail, computeActiveChannel())
        }
    }

    private fun publishState(
        capsule: String,
        uiDetail: String,
        notifDetail: String = uiDetail,
        channel: TransportChannel = computeActiveChannel(),
        force: Boolean = false,
        alert: Boolean = false
    ) {
        if (isServiceDestroyed) return
        val modeChanged = _state.value.modeLabel != capsule ||
            _state.value.channel != channel ||
            !_state.value.running
        _state.value = SyncUiState(true, capsule, uiDetail, channel)
        if (modeChanged) {
            ClipSyncTileService.requestUpdate(this)
        }
        notifier.update(
            capsuleText = capsule,
            detailText = notifDetail,
            enableFluidCloud = fluidCloudEnabled,
            force = force,
            alert = alert
        )
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        instance = null
        activeChannelFlag = TransportChannel.NONE
        synchronized(btReceiveLock) {
            cleanupBtReceiveSessionLocked(deletePending = true)
        }
        restoreJob?.cancel()
        shizukuWatchJob?.cancel()
        loopJob?.cancel()
        clipboard.stop()
        lan.disconnect()
        cloud.stop()
        bt.disconnect()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifier.cancel()
        _state.value = SyncUiState(false, "未启动", "同步服务已关闭", TransportChannel.NONE)
        ClipSyncTileService.requestUpdate(this)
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
