package com.clipbridge.x8

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.DownloadManager
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge
import com.clipbridge.x8.service.ClipSyncService
import com.clipbridge.x8.service.ClipboardAccessibilityService
import com.clipbridge.x8.service.TransferDirection
import com.clipbridge.x8.service.TransferStatus
import com.clipbridge.x8.service.TransferTask
import com.clipbridge.x8.transport.BluetoothSppClient
import com.clipbridge.x8.transport.CloudRelayClient
import com.clipbridge.x8.transport.TransportChannel
import com.clipbridge.x8.ui.flclash.DashboardBlock
import com.clipbridge.x8.ui.flclash.DashboardChip
import com.clipbridge.x8.ui.flclash.DashboardChipTone
import com.clipbridge.x8.ui.flclash.DashboardSwitchRow
import com.clipbridge.x8.ui.flclash.DockDestination
import com.clipbridge.x8.ui.flclash.FloatingNavigationDock
import com.clipbridge.x8.ui.screens.ConfigScreen
import com.clipbridge.x8.ui.screens.DashboardScreen
import com.clipbridge.x8.ui.theme.AppAccentTheme
import com.clipbridge.x8.ui.theme.ColorOSTheme
import com.clipbridge.x8.ui.theme.LocalDashboardColors
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val hideRecents = getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
            .getBoolean("hide_recents", false)
        applyExcludeFromRecents(this, hideRecents)
        setContent {
            val prefs = remember { getSharedPreferences("clipbridge", Context.MODE_PRIVATE) }
            var accentTheme by remember {
                mutableStateOf(AppAccentTheme.fromKey(prefs.getString("accent_theme", null)))
            }
            ColorOSTheme(accentTheme = accentTheme) {
                ClipBridgeScreen(
                    accentTheme = accentTheme,
                    onAccentThemeChanged = { newTheme ->
                        accentTheme = newTheme
                        prefs.edit().putString("accent_theme", newTheme.key).apply()
                    }
                )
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipBridgeScreen(
    accentTheme: AppAccentTheme,
    onAccentThemeChanged: (AppAccentTheme) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("clipbridge", Context.MODE_PRIVATE) }
    val syncState by ClipSyncService.state.collectAsState()
    val transferTasks by ClipSyncService.transfers.collectAsState()
    val dashboardColors = LocalDashboardColors.current

    var selectedTab by remember { mutableIntStateOf(0) }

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

    var showBtDialog by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }
    var activeChannelSheet by remember { mutableStateOf<TransportChannel?>(null) }
    var showPairingSheet by remember { mutableStateOf(false) }
    var showBackendChannelSheet by remember { mutableStateOf(false) }
    val hazeState = remember { HazeState() }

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

    val pairingSummary = when {
        token.isBlank() -> "未配置"
        manualIp.isNotBlank() -> manualIp
        meshIp.isNotBlank() -> meshIp
        else -> "自动发现"
    }

    val backendChannelLabel = when {
        shizukuAuthorized -> "Shizuku"
        accessibilityEnabled -> "无障碍"
        else -> "待配置"
    }

    val hasActiveTransfer = transferTasks.any {
        it.status == TransferStatus.ACTIVE || it.status == TransferStatus.PAUSED
    }

    val dockDestinations = remember(hasActiveTransfer) {
        listOf(
            DockDestination(
                label = "仪表盘",
                icon = Icons.Outlined.Dashboard,
                selectedIcon = Icons.Rounded.Dashboard
            ),
            DockDestination(
                label = "传输",
                icon = Icons.Outlined.SwapVert,
                selectedIcon = Icons.Rounded.SwapVert,
                showBadgeDot = hasActiveTransfer
            ),
            DockDestination(
                label = "配置",
                icon = Icons.Outlined.Tune,
                selectedIcon = Icons.Rounded.Tune
            )
        )
    }

    val pageTitle = when (selectedTab) {
        1 -> "传输管理"
        2 -> "连接配置"
        else -> "ClipBridge"
    }

    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val headerContentHeight = 60.dp
    val topContentPadding = statusBarTop + headerContentHeight

    val headerHazeStyle = HazeStyle(
        backgroundColor = dashboardColors.page,
        tint = HazeTint(dashboardColors.page.copy(alpha = 0.42f)),
        blurRadius = 12.dp,
        noiseFactor = 0.01f
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(dashboardColors.page)
    ) {
        Crossfade(
            targetState = selectedTab,
            animationSpec = tween(220),
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(state = hazeState),
            label = "pageCrossfade"
        ) { tab ->
            when (tab) {
                0 -> DashboardScreen(
                    syncState = syncState,
                    transferTasks = transferTasks,
                    pairingSummary = pairingSummary,
                    backendChannelLabel = backendChannelLabel,
                    manualIp = manualIp,
                    meshIp = meshIp,
                    relayEnabled = relayEnabled,
                    btMac = btMac,
                    fluidCloud = fluidCloud,
                    hideRecents = hideRecents,
                    onToggleService = { turnOn ->
                        if (turnOn) {
                            persistAndSyncService(forceStart = true)
                        } else {
                            context.stopService(Intent(context, ClipSyncService::class.java))
                        }
                    },
                    onPushClipboard = {
                        if (syncState.running) {
                            ClipSyncService.triggerClipboardPush(isManual = true)
                        } else {
                            Toast.makeText(context, "请先启动同步服务", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onFluidCloudChanged = { enabled ->
                        fluidCloud = enabled
                        persistAndSyncService(newFluidCloud = enabled)
                    },
                    onHideRecentsChanged = { enabled ->
                        hideRecents = enabled
                        prefs.edit().putBoolean("hide_recents", enabled).apply()
                        applyExcludeFromRecents(context, enabled)
                    },
                    onChannelClick = { channel -> activeChannelSheet = channel },
                    onOpenPairingSheet = { showPairingSheet = true },
                    onOpenBackendChannelSheet = { showBackendChannelSheet = true },
                    onOpenTransfersTab = { selectedTab = 1 },
                    onOpenSaveDir = { openSaveDirectory(context) },
                    topContentPadding = topContentPadding
                )

                1 -> TransfersScreen(
                    tasks = transferTasks,
                    onOpenTask = { task -> openTransferTask(context, task) },
                    onPause = { ClipSyncService.pauseTransfer(it) },
                    onResume = { ClipSyncService.resumeTransfer(it) },
                    onCancel = { ClipSyncService.cancelTransfer(it) },
                    onRemove = { ClipSyncService.removeTransfer(it) },
                    onClearCompleted = { ClipSyncService.clearCompletedTransfers() },
                    topContentPadding = topContentPadding
                )

                else -> ConfigScreen(
                    token = token,
                    manualIp = manualIp,
                    meshIp = meshIp,
                    btMac = btMac,
                    relayEnabled = relayEnabled,
                    relayUrl = relayUrl,
                    relayPassphrase = relayPassphrase,
                    shizukuAlive = shizukuAlive,
                    shizukuAuthorized = shizukuAuthorized,
                    accessibilityEnabled = accessibilityEnabled,
                    accentTheme = accentTheme,
                    onAccentThemeChanged = onAccentThemeChanged,
                    onSaveConnection = { newToken, newIp, newMeshIp, newBtMac, newRelayEnabled, newRelayUrl, newRelayPass ->
                        token = newToken.trim()
                        manualIp = newIp.trim()
                        meshIp = newMeshIp.trim()
                        btMac = newBtMac.trim()
                        relayEnabled = newRelayEnabled
                        relayUrl = CloudRelayClient.normalizeUrl(newRelayUrl)
                        relayPassphrase = newRelayPass.trim()
                        persistAndSyncService(
                            newToken = token,
                            newIp = manualIp,
                            newMeshIp = meshIp,
                            newBtMac = btMac,
                            newRelayEnabled = relayEnabled,
                            newRelayUrl = relayUrl,
                            newRelayPassphrase = relayPassphrase
                        )
                        Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
                    },
                    onPickBondedBluetooth = {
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
                        } else {
                            bondedDevices = BluetoothSppClient.getBondedDevices(context)
                            showBtDialog = true
                        }
                    },
                    onActionShizuku = {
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
                    onOpenAccessibilitySettings = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    topContentPadding = topContentPadding
                )
            }
        }

        // 顶部渐进式模糊标题栏（Progressive Blur TopBar）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .hazeEffect(state = hazeState, style = headerHazeStyle) {
                    progressive = HazeProgressive.verticalGradient(
                        startIntensity = 1f,
                        endIntensity = 0f
                    )
                }
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            dashboardColors.page.copy(alpha = 0.80f),
                            dashboardColors.page.copy(alpha = 0.38f),
                            Color.Transparent
                        )
                    )
                )
                .statusBarsPadding()
        ) {
            Text(
                text = pageTitle,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)
            )
        }

        // FlClash 风格液态玻璃悬浮底部胶囊导航栏
        FloatingNavigationDock(
            destinations = dockDestinations,
            selectedIndex = selectedTab,
            onSelected = { selectedTab = it },
            hazeState = hazeState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    if (showPairingSheet) {
        QuickPairingBottomSheet(
            token = token,
            manualIp = manualIp,
            meshIp = meshIp,
            onDismiss = { showPairingSheet = false },
            onSave = { newToken, newIp, newMeshIp ->
                token = newToken.trim()
                manualIp = newIp.trim()
                meshIp = newMeshIp.trim()
                persistAndSyncService(
                    newToken = token,
                    newIp = manualIp,
                    newMeshIp = meshIp
                )
                Toast.makeText(context, "已保存并应用", Toast.LENGTH_SHORT).show()
                showPairingSheet = false
            }
        )
    }

    if (showBackendChannelSheet) {
        BackendChannelBottomSheet(
            shizukuAlive = shizukuAlive,
            shizukuAuthorized = shizukuAuthorized,
            accessibilityEnabled = accessibilityEnabled,
            onDismiss = { showBackendChannelSheet = false },
            onActionShizuku = {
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
            onOpenAccessibilitySettings = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        )
    }

    activeChannelSheet?.let { channel ->
        ChannelConfigBottomSheet(
            channel = channel,
            token = token,
            manualIp = manualIp,
            meshIp = meshIp,
            btMac = btMac,
            relayEnabled = relayEnabled,
            relayUrl = relayUrl,
            relayPassphrase = relayPassphrase,
            onDismiss = { activeChannelSheet = null },
            onSave = { newToken, newIp, newMeshIp, newBtMac, newRelayEnabled, newRelayUrl, newRelayPass ->
                token = newToken.trim()
                manualIp = newIp.trim()
                meshIp = newMeshIp.trim()
                btMac = newBtMac.trim()
                relayEnabled = newRelayEnabled
                relayUrl = CloudRelayClient.normalizeUrl(newRelayUrl)
                relayPassphrase = newRelayPass.trim()
                persistAndSyncService(
                    newToken = token,
                    newIp = manualIp,
                    newMeshIp = meshIp,
                    newBtMac = btMac,
                    newRelayEnabled = relayEnabled,
                    newRelayUrl = relayUrl,
                    newRelayPassphrase = relayPassphrase
                )
                Toast.makeText(context, "已保存并应用", Toast.LENGTH_SHORT).show()
                activeChannelSheet = null
            },
            onPickBondedBluetooth = {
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
                } else {
                    bondedDevices = BluetoothSppClient.getBondedDevices(context)
                    showBtDialog = true
                }
            }
        )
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

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("MissingPermission")
@Composable
private fun BondedBluetoothDialog(
    devices: List<BluetoothDevice>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val dashboardColors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = dashboardColors.card,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "选择已配对的电脑",
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface
            )

            if (devices.isEmpty()) {
                DashboardBlock(
                    modifier = Modifier.fillMaxWidth(),
                    padding = PaddingValues(16.dp)
                ) {
                    Text(
                        text = "未找到已配对的蓝牙设备，请先在系统设置中与 Win11 电脑完成蓝牙配对。",
                        fontSize = 13.sp,
                        color = cs.onSurfaceVariant
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    devices.forEach { device ->
                        val name = device.name?.takeIf { it.isNotBlank() } ?: "未知蓝牙设备"
                        DashboardBlock(
                            modifier = Modifier.fillMaxWidth(),
                            padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            onClick = { onSelect(device.address) }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Bluetooth,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = name,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = device.address,
                                        fontSize = 12.sp,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            FilledTonalButton(
                onClick = onDismiss,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("关闭")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickPairingBottomSheet(
    token: String,
    manualIp: String,
    meshIp: String,
    onDismiss: () -> Unit,
    onSave: (newToken: String, newIp: String, newMeshIp: String) -> Unit
) {
    val dashboardColors = LocalDashboardColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draftToken by remember(token) { mutableStateOf(token) }
    var draftIp by remember(manualIp) { mutableStateOf(manualIp) }
    var draftMeshIp by remember(meshIp) { mutableStateOf(meshIp) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = dashboardColors.card,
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
                text = "电脑配对设置",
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
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = draftIp,
                onValueChange = { draftIp = it },
                label = { Text("局域网 IP（可选）") },
                placeholder = { Text("留空则自动发现") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = draftMeshIp,
                onValueChange = { draftMeshIp = it },
                label = { Text("虚拟组网 IP（Tailscale / ZeroTier）") },
                placeholder = { Text("如 100.88.x.x，留空不启用") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = { onSave(draftToken, draftIp, draftMeshIp) },
                shape = CircleShape,
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("保存并应用", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackendChannelBottomSheet(
    shizukuAlive: Boolean,
    shizukuAuthorized: Boolean,
    accessibilityEnabled: Boolean,
    onDismiss: () -> Unit,
    onActionShizuku: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit
) {
    val dashboardColors = LocalDashboardColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = dashboardColors.card,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "后台同步通道",
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            DashboardBlock(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Memory,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Shizuku 零闪烁直读",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        DashboardChip(
                            label = when {
                                shizukuAuthorized -> "已生效"
                                shizukuAlive -> "待授权"
                                else -> "未启动"
                            },
                            tone = when {
                                shizukuAuthorized -> DashboardChipTone.OK
                                shizukuAlive -> DashboardChipTone.WARN
                                else -> DashboardChipTone.IDLE
                            },
                            showDot = shizukuAuthorized
                        )
                    }
                    if (!shizukuAuthorized) {
                        FilledTonalButton(
                            onClick = onActionShizuku,
                            shape = CircleShape,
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

            DashboardBlock(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AccessibilityNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "无障碍兜底同步",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        DashboardChip(
                            label = if (accessibilityEnabled) "已开启" else "未开启",
                            tone = if (accessibilityEnabled) DashboardChipTone.PRIMARY else DashboardChipTone.IDLE,
                            showDot = accessibilityEnabled
                        )
                    }
                    FilledTonalButton(
                        onClick = onOpenAccessibilitySettings,
                        shape = CircleShape,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelConfigBottomSheet(
    channel: TransportChannel,
    token: String,
    manualIp: String,
    meshIp: String,
    btMac: String,
    relayEnabled: Boolean,
    relayUrl: String,
    relayPassphrase: String,
    onDismiss: () -> Unit,
    onSave: (
        newToken: String,
        newIp: String,
        newMeshIp: String,
        newBtMac: String,
        newRelayEnabled: Boolean,
        newRelayUrl: String,
        newRelayPassphrase: String
    ) -> Unit,
    onPickBondedBluetooth: () -> Unit
) {
    val dashboardColors = LocalDashboardColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var draftToken by remember(token, channel) { mutableStateOf(token) }
    var draftIp by remember(manualIp, channel) { mutableStateOf(manualIp) }
    var draftMeshIp by remember(meshIp, channel) { mutableStateOf(meshIp) }
    var draftBtMac by remember(btMac, channel) { mutableStateOf(btMac) }
    var draftRelayEnabled by remember(relayEnabled, channel) { mutableStateOf(relayEnabled) }
    var draftRelayUrl by remember(relayUrl, channel) { mutableStateOf(relayUrl) }
    var draftRelayPass by remember(relayPassphrase, channel) { mutableStateOf(relayPassphrase) }

    val title = when (channel) {
        TransportChannel.USB -> "USB 有线通道设置"
        TransportChannel.LAN, TransportChannel.WIFI_DIRECT -> "局域网通道设置"
        TransportChannel.MESH -> "虚拟组网通道设置"
        TransportChannel.CLOUD_RELAY -> "云端加密中转设置"
        TransportChannel.BLUETOOTH -> "蓝牙离线兜底设置"
        TransportChannel.NONE -> "通道设置"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = dashboardColors.card,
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
                text = title,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            when (channel) {
                TransportChannel.USB -> {
                    DashboardBlock(
                        modifier = Modifier.fillMaxWidth(),
                        padding = PaddingValues(14.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "ADB 反向代理命令",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "adb reverse tcp:45888 tcp:45888",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "连接数据线后，在电脑执行上述命令即可走 USB 极速直连。",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedTextField(
                        value = draftToken,
                        onValueChange = { draftToken = it },
                        label = { Text("6 位配对码") },
                        placeholder = { Text("右键 Win11 托盘图标查看") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                TransportChannel.LAN, TransportChannel.WIFI_DIRECT -> {
                    OutlinedTextField(
                        value = draftToken,
                        onValueChange = { draftToken = it },
                        label = { Text("6 位配对码") },
                        placeholder = { Text("右键 Win11 托盘图标查看") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draftIp,
                        onValueChange = { draftIp = it },
                        label = { Text("局域网 IP（可选）") },
                        placeholder = { Text("留空则自动发现") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                TransportChannel.MESH -> {
                    OutlinedTextField(
                        value = draftMeshIp,
                        onValueChange = { draftMeshIp = it },
                        label = { Text("虚拟组网 IP（Tailscale / ZeroTier）") },
                        placeholder = { Text("如 100.88.x.x，留空不启用") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                TransportChannel.CLOUD_RELAY -> {
                    DashboardSwitchRow(
                        icon = Icons.Rounded.Security,
                        title = "启用端到端加密中转",
                        subtitle = "无直连时自动切入（AES-256-GCM）",
                        checked = draftRelayEnabled,
                        onCheckedChange = { draftRelayEnabled = it }
                    )
                    AnimatedVisibility(
                        visible = draftRelayEnabled,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = draftRelayUrl,
                                onValueChange = { draftRelayUrl = it },
                                label = { Text("云端中转地址") },
                                placeholder = { Text(CloudRelayClient.DEFAULT_RELAY_URL) },
                                supportingText = { Text("默认公共节点限 2MB 图；自定义私服支持 10MB 图") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draftRelayPass,
                                onValueChange = { draftRelayPass = it },
                                label = { Text("云端加密口令（可选）") },
                                placeholder = { Text("留空则使用配对码派生") },
                                supportingText = { Text("建议与 Win11 端设置一致口令提升安全性") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                TransportChannel.BLUETOOTH -> {
                    OutlinedTextField(
                        value = draftBtMac,
                        onValueChange = { draftBtMac = it },
                        label = { Text("电脑蓝牙 MAC（可选）") },
                        placeholder = { Text("纯离线时自动经典蓝牙兜底") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    FilledTonalButton(
                        onClick = onPickBondedBluetooth,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bluetooth,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("从已配对蓝牙选择", maxLines = 1, softWrap = false)
                    }
                }

                TransportChannel.NONE -> Unit
            }

            Button(
                onClick = {
                    onSave(
                        draftToken,
                        draftIp,
                        draftMeshIp,
                        draftBtMac,
                        draftRelayEnabled,
                        draftRelayUrl,
                        draftRelayPass
                    )
                },
                shape = CircleShape,
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("保存并应用", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun openTransferTask(context: Context, task: TransferTask) {
    val isReceive = task.direction == TransferDirection.RECEIVE
    if (task.status != TransferStatus.COMPLETED && (isReceive || task.sourceUri.isNullOrBlank())) {
        Toast.makeText(context, "文件尚未传输完成", Toast.LENGTH_SHORT).show()
        return
    }

    val inferredMime = inferMimeType(task.fileName, task.mimeType)

    // 1. 发送任务优先直接打开 sourceUri
    if (!isReceive && !task.sourceUri.isNullOrBlank()) {
        try {
            val uri = Uri.parse(task.sourceUri)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, inferredMime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            return
        } catch (_: Exception) {
        }
    }

    // 2. 接收任务（或发送任务源 URI 失效）从 MediaStore.Downloads 查询
    val targetUri = queryDownloadedFileUri(context, task.fileName)
    if (targetUri != null) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, inferredMime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            return
        } catch (_: Exception) {
            Toast.makeText(context, "未找到可打开此文件的应用，已打开所在目录", Toast.LENGTH_SHORT).show()
            openSaveDirectory(context)
            return
        }
    }

    Toast.makeText(context, "未找到本地文件，已打开保存目录", Toast.LENGTH_SHORT).show()
    openSaveDirectory(context)
}

private fun queryDownloadedFileUri(context: Context, fileName: String): Uri? {
    val projection = arrayOf(
        MediaStore.Downloads._ID,
        MediaStore.Downloads.DISPLAY_NAME,
        MediaStore.Downloads.RELATIVE_PATH
    )
    val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
    val selectionArgs = arrayOf(fileName)
    val sortOrder = "${MediaStore.Downloads.DATE_ADDED} DESC"
    var fallbackId: Long? = null
    return try {
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val relPath = cursor.getString(pathCol) ?: ""
                if (relPath.contains("ClipBridge", ignoreCase = true)) {
                    return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                }
                if (fallbackId == null) fallbackId = id
            }
            fallbackId?.let {
                ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it)
            }
        }
    } catch (_: Exception) {
        null
    }
}

private fun inferMimeType(fileName: String, fallbackMime: String): String {
    if (fallbackMime.isNotBlank() && fallbackMime != "application/octet-stream") {
        return fallbackMime
    }
    val ext = fileName.substringAfterLast('.', "").lowercase()
    if (ext.isNotEmpty()) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    }
    return fallbackMime.ifBlank { "*/*" }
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
    val component = ComponentName(context, ClipboardAccessibilityService::class.java)
    val expectedFull = component.flattenToString()
    val expectedShort = component.flattenToShortString()

    // 1. 优先检查系统 AccessibilityManager 当前实际绑定运行列表
    try {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val list = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        if (list != null && list.any {
                val id = it.id ?: ""
                id.equals(expectedFull, ignoreCase = true) ||
                    id.equals(expectedShort, ignoreCase = true)
            }
        ) {
            return true
        }
    } catch (_: Exception) {
    }

    // 2. 回退检查 Settings.Secure，同时兼容完整名与短名
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any {
        it.equals(expectedFull, ignoreCase = true) ||
            it.equals(expectedShort, ignoreCase = true)
    }
}
