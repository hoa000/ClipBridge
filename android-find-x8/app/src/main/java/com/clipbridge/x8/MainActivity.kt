package com.clipbridge.x8

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.DownloadManager
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge
import com.clipbridge.x8.service.ClipSyncService
import com.clipbridge.x8.service.ClipboardAccessibilityService
import com.clipbridge.x8.service.TransferStatus
import com.clipbridge.x8.transport.BluetoothSppClient
import com.clipbridge.x8.transport.CloudRelayClient
import com.clipbridge.x8.transport.TransportChannel
import com.clipbridge.x8.ui.theme.ColorOSTheme
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val hideRecents = getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
            .getBoolean("hide_recents", false)
        applyExcludeFromRecents(this, hideRecents)
        setContent {
            ColorOSTheme {
                ClipBridgeScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val hideRecents = getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
            .getBoolean("hide_recents", false)
        applyExcludeFromRecents(this, hideRecents)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ClipSyncService.isRunning()) {
            ClipSyncService.triggerClipboardPush(isManual = false)
        }
    }
}

private enum class HeroVisualState {
    USB,
    WIFI,
    MESH,
    CLOUD,
    BLUETOOTH,
    IDLE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipBridgeScreen() {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val isDark = isSystemInDarkTheme()
    val prefs = remember { context.getSharedPreferences("clipbridge", Context.MODE_PRIVATE) }
    val syncState by ClipSyncService.state.collectAsState()
    val transferTasks by ClipSyncService.transfers.collectAsState()

    var token by remember { mutableStateOf(prefs.getString("token", "") ?: "") }
    var manualIp by remember { mutableStateOf(prefs.getString("manual_ip", "") ?: "") }
    var meshIp by remember { mutableStateOf(prefs.getString("mesh_ip", "") ?: "") }
    var btMac by remember { mutableStateOf(prefs.getString("bt_mac", "") ?: "") }
    var relayEnabled by remember { mutableStateOf(prefs.getBoolean("relay_enabled", true)) }
    var relayUrl by remember {
        mutableStateOf(
            CloudRelayClient.normalizeUrl(prefs.getString("relay_url", CloudRelayClient.DEFAULT_RELAY_URL))
        )
    }
    var relayPassphrase by remember { mutableStateOf(prefs.getString("relay_passphrase", "") ?: "") }
    var fluidCloud by remember { mutableStateOf(prefs.getBoolean("fluid_cloud", true)) }
    var hideRecents by remember { mutableStateOf(prefs.getBoolean("hide_recents", false)) }

    var showPairingSheet by remember { mutableStateOf(false) }
    var showChannelSheet by remember { mutableStateOf(false) }
    var showTransferSheet by remember { mutableStateOf(false) }
    var showBtDialog by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var accessibilityEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    var shizukuAlive by remember { mutableStateOf(ShizukuClipboardBridge.isBinderAlive()) }
    var shizukuAuthorized by remember { mutableStateOf(ShizukuClipboardBridge.isAuthorized()) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        permLauncher.launch(
            arrayOf(
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        )
    }

    DisposableEffect(lifecycleOwner) {
        fun refreshShizuku() {
            shizukuAlive = ShizukuClipboardBridge.isBinderAlive()
            shizukuAuthorized = ShizukuClipboardBridge.isAuthorized()
        }

        val permListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            refreshShizuku()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ClipSyncService.notifyShizukuStateChanged()
                Toast.makeText(context, "Shizuku 零闪烁后台通道已启用", Toast.LENGTH_SHORT).show()
            }
        }
        val binderReceived = Shizuku.OnBinderReceivedListener {
            refreshShizuku()
            ClipSyncService.notifyShizukuStateChanged()
        }
        val binderDead = Shizuku.OnBinderDeadListener {
            refreshShizuku()
            ClipSyncService.notifyShizukuStateChanged()
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityEnabled = isAccessibilityServiceEnabled(context)
                refreshShizuku()
            }
        }

        val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
            if (key == "manual_ip") {
                manualIp = sp.getString("manual_ip", "") ?: ""
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        Shizuku.addRequestPermissionResultListener(permListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            Shizuku.removeRequestPermissionResultListener(permListener)
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun persistAndSyncService(
        newToken: String = token,
        newIp: String = manualIp,
        newMeshIp: String = meshIp,
        newBtMac: String = btMac,
        newFluidCloud: Boolean = fluidCloud,
        newRelayEnabled: Boolean = relayEnabled,
        newRelayUrl: String = relayUrl,
        newRelayPassphrase: String = relayPassphrase,
        forceStart: Boolean = false
    ) {
        val cleanToken = newToken.trim()
        val cleanIp = newIp.trim()
        val cleanMeshIp = newMeshIp.trim()
        val cleanBt = newBtMac.trim()
        val cleanRelayUrl = CloudRelayClient.normalizeUrl(newRelayUrl)
        val cleanRelayPass = newRelayPassphrase.trim()
        prefs.edit()
            .putString("token", cleanToken)
            .putString("manual_ip", cleanIp)
            .putString("mesh_ip", cleanMeshIp)
            .putString("bt_mac", cleanBt)
            .putBoolean("fluid_cloud", newFluidCloud)
            .putBoolean("relay_enabled", newRelayEnabled)
            .putString("relay_url", cleanRelayUrl)
            .putString("relay_passphrase", cleanRelayPass)
            .apply()

        if (forceStart || syncState.running) {
            val intent = Intent(context, ClipSyncService::class.java).apply {
                putExtra(ClipSyncService.EXTRA_TOKEN, cleanToken)
                putExtra(ClipSyncService.EXTRA_MANUAL_IP, cleanIp)
                putExtra(ClipSyncService.EXTRA_MESH_IP, cleanMeshIp)
                putExtra(ClipSyncService.EXTRA_BT_MAC, cleanBt)
                putExtra(ClipSyncService.EXTRA_FLUID_CLOUD, newFluidCloud)
                putExtra(ClipSyncService.EXTRA_RELAY_ENABLED, newRelayEnabled)
                putExtra(ClipSyncService.EXTRA_RELAY_URL, cleanRelayUrl)
                putExtra(ClipSyncService.EXTRA_RELAY_PASSPHRASE, cleanRelayPass)
            }
            context.startForegroundService(intent)
        }
    }

    val heroState = when {
        !syncState.running -> HeroVisualState.IDLE
        else -> when (syncState.channel) {
            TransportChannel.USB -> HeroVisualState.USB
            TransportChannel.LAN -> HeroVisualState.WIFI
            TransportChannel.MESH -> HeroVisualState.MESH
            TransportChannel.CLOUD_RELAY -> HeroVisualState.CLOUD
            TransportChannel.BLUETOOTH -> HeroVisualState.BLUETOOTH
            else -> HeroVisualState.IDLE
        }
    }

    val heroTitle = when {
        !syncState.running -> "未启动"
        heroState == HeroVisualState.USB -> "USB 有线连接"
        heroState == HeroVisualState.WIFI -> "Wi-Fi 局域网连接"
        heroState == HeroVisualState.MESH -> "虚拟组网连接"
        heroState == HeroVisualState.CLOUD -> "云端加密中转"
        heroState == HeroVisualState.BLUETOOTH -> "蓝牙兜底"
        else -> "待连接"
    }

    val targetCardColor = when (heroState) {
        HeroVisualState.USB -> if (isDark) Color(0xFF0E2920) else Color(0xFFE7F7EE)
        HeroVisualState.WIFI -> if (isDark) Color(0xFF102038) else Color(0xFFEAF2FF)
        HeroVisualState.MESH -> if (isDark) Color(0xFF1A1B38) else Color(0xFFEEF0FF)
        HeroVisualState.CLOUD -> if (isDark) Color(0xFF281E12) else Color(0xFFFFF4E6)
        HeroVisualState.BLUETOOTH -> if (isDark) Color(0xFF102528) else Color(0xFFEAF5F5)
        HeroVisualState.IDLE -> MaterialTheme.colorScheme.surface
    }
    val targetDotColor = when (heroState) {
        HeroVisualState.USB -> if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D)
        HeroVisualState.WIFI -> if (isDark) Color(0xFF4D8DFF) else Color(0xFF0A59F7)
        HeroVisualState.MESH -> if (isDark) Color(0xFF818CF8) else Color(0xFF4F46E5)
        HeroVisualState.CLOUD -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
        HeroVisualState.BLUETOOTH -> if (isDark) Color(0xFF26C6DA) else Color(0xFF0097A7)
        HeroVisualState.IDLE -> if (isDark) Color(0xFF6B7280) else Color(0xFFA1A6B3)
    }

    val animatedCardColor by animateColorAsState(
        targetValue = targetCardColor,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "heroCardColor"
    )
    val animatedDotColor by animateColorAsState(
        targetValue = targetDotColor,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "heroDotColor"
    )

    val pairingSummary = when {
        token.isBlank() -> "未配置"
        manualIp.isNotBlank() -> manualIp
        meshIp.isNotBlank() -> meshIp
        else -> "已配置 · 多通道"
    }

    val (channelBadgeText, channelBadgeBg, channelBadgeFg) = when {
        shizukuAuthorized -> Triple(
            "Shizuku 已生效",
            if (isDark) Color(0xFF112A1E) else Color(0xFFE7F7EE),
            if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D)
        )
        accessibilityEnabled -> Triple(
            "无障碍兜底",
            if (isDark) Color(0xFF132542) else Color(0xFFEAF2FF),
            if (isDark) Color(0xFF60A5FA) else Color(0xFF0A59F7)
        )
        else -> Triple(
            "待配置",
            if (isDark) Color(0xFF23252B) else Color(0xFFF1F3F6),
            MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "ClipBridge",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(Modifier.height(2.dp))

            // 1. 核心状态主卡片（Hero Card）
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = animatedCardColor),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(animatedDotColor)
                            )
                            Text(
                                text = heroTitle,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(
                            checked = syncState.running,
                            onCheckedChange = { turnOn ->
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (turnOn) {
                                    persistAndSyncService(forceStart = true)
                                } else {
                                    context.stopService(Intent(context, ClipSyncService::class.java))
                                }
                            }
                        )
                    }

                    Spacer(Modifier.height(6.dp))

                    Text(
                        text = syncState.detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )

                    AnimatedVisibility(
                        visible = syncState.running,
                        enter = fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                            expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
                        exit = fadeOut(spring(stiffness = Spring.StiffnessMediumLow)) +
                            shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow))
                    ) {
                        Column {
                            Spacer(Modifier.height(16.dp))
                            FilledTonalButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    ClipSyncService.triggerClipboardPush(isManual = true)
                                },
                                shape = RoundedCornerShape(50),
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "立即推送当前剪切板",
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            // 2. 单张分组设置卡片（ColorOS 设置页风格）
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // 行 1：电脑配对
                    SettingsRow(
                        title = "电脑配对",
                        onClick = { showPairingSheet = true }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = pairingSummary,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            ChevronText()
                        }
                    }

                    SettingsDivider()

                    // 行 3：传输管理（暂停 / 继续 / 取消 / 断点续传）
                    val activeCount = transferTasks.count { it.status == TransferStatus.ACTIVE }
                    val pausedCount = transferTasks.count { it.status == TransferStatus.PAUSED }
                    val transferSummary = when {
                        activeCount > 0 && pausedCount > 0 -> "进行中 $activeCount · 暂停 $pausedCount"
                        activeCount > 0 -> "进行中 $activeCount"
                        pausedCount > 0 -> "已暂停 $pausedCount（可续传）"
                        transferTasks.isNotEmpty() -> "${transferTasks.size} 条记录"
                        else -> "暂无任务"
                    }
                    SettingsRow(
                        title = "传输管理",
                        onClick = { showTransferSheet = true }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = transferSummary,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (activeCount > 0 || pausedCount > 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            ChevronText()
                        }
                    }

                    SettingsDivider()

                    // 行 4：后台同步通道
                    SettingsRow(
                        title = "后台同步通道",
                        onClick = { showChannelSheet = true }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = channelBadgeBg
                            ) {
                                Text(
                                    text = channelBadgeText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = channelBadgeFg,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            ChevronText()
                        }
                    }

                    SettingsDivider()

                    // 行 3：文件保存位置
                    SettingsRow(
                        title = "文件保存位置",
                        onClick = { openSaveDirectory(context) }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Download/ClipBridge",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            ChevronText()
                        }
                    }

                    SettingsDivider()

                    // 行 4：流体云胶囊
                    SettingsSwitchRow(
                        title = "流体云胶囊",
                        checked = fluidCloud,
                        onCheckedChange = { enabled ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            fluidCloud = enabled
                            persistAndSyncService(newFluidCloud = enabled)
                        }
                    )

                    SettingsDivider()

                    // 行 4：隐藏最近任务卡片
                    SettingsSwitchRow(
                        title = "隐藏最近任务卡片",
                        checked = hideRecents,
                        onCheckedChange = { enabled ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            hideRecents = enabled
                            prefs.edit().putBoolean("hide_recents", enabled).apply()
                            applyExcludeFromRecents(context, enabled)
                        }
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    // 底部弹窗 1：电脑配对与多通道设置（USB / Wi-Fi / 虚拟组网 / 云端中转 / 蓝牙）
    if (showTransferSheet) {
        TransferManagerSheet(
            tasks = transferTasks,
            onDismiss = { showTransferSheet = false },
            onPause = { ClipSyncService.pauseTransfer(it) },
            onResume = { ClipSyncService.resumeTransfer(it) },
            onCancel = { ClipSyncService.cancelTransfer(it) },
            onRemove = { ClipSyncService.removeTransfer(it) },
            onClearCompleted = { ClipSyncService.clearCompletedTransfers() }
        )
    }

    if (showPairingSheet) {
        var draftToken by remember(token) { mutableStateOf(token) }
        var draftIp by remember(manualIp) { mutableStateOf(manualIp) }
        var draftMeshIp by remember(meshIp) { mutableStateOf(meshIp) }
        var draftBtMac by remember(btMac) { mutableStateOf(btMac) }
        var draftRelayEnabled by remember(relayEnabled) { mutableStateOf(relayEnabled) }
        var draftRelayUrl by remember(relayUrl) { mutableStateOf(relayUrl) }
        var draftRelayPass by remember(relayPassphrase) { mutableStateOf(relayPassphrase) }

        fun saveAndClosePairing() {
            val cleanToken = draftToken.trim()
            val cleanIp = draftIp.trim()
            val cleanMesh = draftMeshIp.trim()
            val cleanBt = draftBtMac.trim()
            val cleanRelayUrl = CloudRelayClient.normalizeUrl(draftRelayUrl)
            val cleanRelayPass = draftRelayPass.trim()

            val changed = cleanToken != token.trim() ||
                cleanIp != manualIp.trim() ||
                cleanMesh != meshIp.trim() ||
                cleanBt != btMac.trim() ||
                draftRelayEnabled != relayEnabled ||
                cleanRelayUrl != relayUrl.trim() ||
                cleanRelayPass != relayPassphrase.trim()

            token = cleanToken
            manualIp = cleanIp
            meshIp = cleanMesh
            btMac = cleanBt
            relayEnabled = draftRelayEnabled
            relayUrl = cleanRelayUrl
            relayPassphrase = cleanRelayPass

            if (changed) {
                persistAndSyncService(
                    newToken = token,
                    newIp = manualIp,
                    newMeshIp = meshIp,
                    newBtMac = btMac,
                    newRelayEnabled = relayEnabled,
                    newRelayUrl = relayUrl,
                    newRelayPassphrase = relayPassphrase
                )
            } else {
                prefs.edit()
                    .putString("token", token)
                    .putString("manual_ip", manualIp)
                    .putString("mesh_ip", meshIp)
                    .putString("bt_mac", btMac)
                    .putBoolean("relay_enabled", relayEnabled)
                    .putString("relay_url", relayUrl)
                    .putString("relay_passphrase", relayPassphrase)
                    .apply()
            }
            showPairingSheet = false
        }

        val pairingSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { saveAndClosePairing() },
            sheetState = pairingSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "电脑配对与通道设置",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                OutlinedTextField(
                    value = draftToken,
                    onValueChange = { draftToken = it },
                    label = { Text("6 位配对码") },
                    placeholder = { Text("右键 Win11 托盘图标查看") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = draftIp,
                    onValueChange = { draftIp = it },
                    label = { Text("局域网 IP（可选）") },
                    placeholder = { Text("留空则自动发现") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = draftMeshIp,
                    onValueChange = { draftMeshIp = it },
                    label = { Text("虚拟组网 IP（Tailscale / ZeroTier）") },
                    placeholder = { Text("如 100.88.x.x，留空不启用") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "启用云端加密中转",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "无直连时自动切入（AES-256-GCM）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draftRelayEnabled,
                        onCheckedChange = { draftRelayEnabled = it }
                    )
                }

                if (draftRelayEnabled) {
                    OutlinedTextField(
                        value = draftRelayUrl,
                        onValueChange = { draftRelayUrl = it },
                        label = { Text("云端中转地址") },
                        placeholder = { Text(CloudRelayClient.DEFAULT_RELAY_URL) },
                        supportingText = { Text("默认免注册公共节点限 2MB 图；自定义私服支持 10MB 图") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = draftRelayPass,
                        onValueChange = { draftRelayPass = it },
                        label = { Text("云端加密口令（可选）") },
                        placeholder = { Text("留空则使用配对码派生") },
                        supportingText = { Text("建议设置自定义口令（与 Win11 端一致）提升安全性") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                OutlinedTextField(
                    value = draftBtMac,
                    onValueChange = { draftBtMac = it },
                    label = { Text("电脑蓝牙 MAC（可选）") },
                    placeholder = { Text("纯离线时自动经典蓝牙兜底") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                FilledTonalButton(
                    onClick = {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            permLauncher.launch(
                                arrayOf(
                                    Manifest.permission.BLUETOOTH_CONNECT,
                                    Manifest.permission.BLUETOOTH_SCAN
                                )
                            )
                            Toast.makeText(context, "请先授予蓝牙连接权限后再试", Toast.LENGTH_SHORT).show()
                            return@FilledTonalButton
                        }
                        bondedDevices = BluetoothSppClient.getBondedDevices(context)
                        showBtDialog = true
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("从已配对蓝牙选择", maxLines = 1, softWrap = false)
                }

                Button(
                    onClick = { saveAndClosePairing() },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("完成", maxLines = 1, softWrap = false)
                }
            }
        }
    }

    // 底部弹窗 2：后台同步通道管理（Shizuku + 无障碍）
    if (showChannelSheet) {
        val channelSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showChannelSheet = false },
            sheetState = channelSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = "后台同步通道",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                // Shizuku 通道项
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Shizuku 零闪烁直读",
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = when {
                                    shizukuAuthorized -> "已生效"
                                    shizukuAlive -> "待授权"
                                    else -> "未启动"
                                },
                                fontSize = 13.sp,
                                color = if (shizukuAuthorized) {
                                    if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        if (!shizukuAuthorized) {
                            FilledTonalButton(
                                onClick = {
                                    if (ShizukuClipboardBridge.isBinderAlive()) {
                                        try {
                                            Shizuku.requestPermission(1001)
                                        } catch (_: Throwable) {
                                            Toast.makeText(context, "请求 Shizuku 授权失败，请检查 Shizuku 状态", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        val launchIntent = context.packageManager
                                            .getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                        if (launchIntent != null) {
                                            context.startActivity(launchIntent)
                                        } else {
                                            Toast.makeText(context, "未检测到 Shizuku 应用", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (shizukuAlive) "授权 Shizuku" else "打开 Shizuku 激活",
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // 无障碍兜底项
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "无障碍兜底同步",
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (accessibilityEnabled) "已开启" else "未开启",
                                fontSize = 13.sp,
                                color = if (accessibilityEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (accessibilityEnabled) "查看无障碍设置" else "前往开启无障碍",
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }

    if (showBtDialog) {
        BondedBluetoothDialog(
            devices = bondedDevices,
            onSelect = { address ->
                btMac = address
                persistAndSyncService(newBtMac = address)
                showBtDialog = false
            },
            onDismiss = { showBtDialog = false }
        )
    }
}

@Composable
private fun SettingsRow(
    title: String,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false
        )
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 20.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
private fun ChevronText() {
    Text(
        text = "›",
        fontSize = 20.sp,
        fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    )
}

@SuppressLint("MissingPermission")
@Composable
private fun BondedBluetoothDialog(
    devices: List<BluetoothDevice>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择已配对的电脑") },
        text = {
            if (devices.isEmpty()) {
                Text("未找到已配对的蓝牙设备，请先在系统设置中与 Win11 电脑完成蓝牙配对。")
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    devices.forEach { device ->
                        val name = device.name?.takeIf { it.isNotBlank() } ?: "未知蓝牙设备"
                        ListItem(
                            headlineContent = { Text(name) },
                            supportingContent = { Text(device.address) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(device.address) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

private fun openSaveDirectory(context: Context) {
    val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FClipBridge")
    val docIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(docUri, "vnd.android.document/directory")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(docIntent)
        return
    } catch (_: Exception) {
    }

    try {
        val dlIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(dlIntent)
    } catch (_: Exception) {
        Toast.makeText(context, "请在系统「文件管理」中查看 Download/ClipBridge", Toast.LENGTH_SHORT).show()
    }
}

private fun applyExcludeFromRecents(context: Context, exclude: Boolean) {
    try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        am.appTasks.forEach { it.setExcludeFromRecents(exclude) }
    } catch (_: Exception) {
    }
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val expected = ComponentName(context, ClipboardAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}
