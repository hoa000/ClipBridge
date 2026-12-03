package com.clipbridge.x8

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge
import com.clipbridge.x8.service.ClipSyncService
import com.clipbridge.x8.service.ClipboardAccessibilityService
import com.clipbridge.x8.transport.BluetoothSppClient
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipBridgeScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("clipbridge", Context.MODE_PRIVATE) }
    val syncState by ClipSyncService.state.collectAsState()

    var token by remember { mutableStateOf(prefs.getString("token", "") ?: "") }
    var manualIp by remember { mutableStateOf(prefs.getString("manual_ip", "") ?: "") }
    var btMac by remember { mutableStateOf(prefs.getString("bt_mac", "") ?: "") }
    var fluidCloud by remember { mutableStateOf(prefs.getBoolean("fluid_cloud", true)) }
    var hideRecents by remember { mutableStateOf(prefs.getBoolean("hide_recents", false)) }
    var showBtDialog by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }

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

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("ClipBridge · Find X8") })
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
            // 状态卡片（ColorOS 圆角卡片风格）
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(syncState.modeLabel, style = MaterialTheme.typography.headlineSmall)
                            Text(syncState.detail, style = MaterialTheme.typography.bodyMedium)
                        }
                        Switch(
                            checked = syncState.running,
                            onCheckedChange = { turnOn ->
                                prefs.edit()
                                    .putString("token", token.trim())
                                    .putString("manual_ip", manualIp.trim())
                                    .putString("bt_mac", btMac.trim())
                                    .putBoolean("fluid_cloud", fluidCloud)
                                    .apply()
                                val intent = Intent(context, ClipSyncService::class.java).apply {
                                    putExtra(ClipSyncService.EXTRA_TOKEN, token.trim())
                                    putExtra(ClipSyncService.EXTRA_MANUAL_IP, manualIp.trim())
                                    putExtra(ClipSyncService.EXTRA_BT_MAC, btMac.trim())
                                    putExtra(ClipSyncService.EXTRA_FLUID_CLOUD, fluidCloud)
                                }
                                if (turnOn) context.startForegroundService(intent)
                                else context.stopService(intent)
                            }
                        )
                    }
                }
            }

            // 连接参数卡片
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Win11 配对设置", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        label = { Text("6 位配对码（右键 Win11 托盘查看）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = { manualIp = it },
                        label = { Text("电脑局域网 IP（留空则自动发现）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = btMac,
                        onValueChange = { btMac = it },
                        label = { Text("电脑蓝牙 MAC（可选，Wi-Fi 断开自动兜底）") },
                        singleLine = true,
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
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("从已配对设备选择")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("联动 ColorOS 17 流体云胶囊")
                        Switch(checked = fluidCloud, onCheckedChange = { fluidCloud = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("隐藏最近任务后台卡片")
                        Switch(
                            checked = hideRecents,
                            onCheckedChange = { enabled ->
                                hideRecents = enabled
                                prefs.edit().putBoolean("hide_recents", enabled).apply()
                                applyExcludeFromRecents(context, enabled)
                            }
                        )
                    }
                }
            }

            // Shizuku 零闪烁后台通道 + 无障碍兜底状态
            val lifecycleOwner = LocalLifecycleOwner.current
            var accessibilityEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
            var shizukuAlive by remember { mutableStateOf(ShizukuClipboardBridge.isBinderAlive()) }
            var shizukuAuthorized by remember { mutableStateOf(ShizukuClipboardBridge.isAuthorized()) }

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

                Shizuku.addRequestPermissionResultListener(permListener)
                Shizuku.addBinderReceivedListenerSticky(binderReceived)
                Shizuku.addBinderDeadListener(binderDead)
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    Shizuku.removeRequestPermissionResultListener(permListener)
                    Shizuku.removeBinderReceivedListener(binderReceived)
                    Shizuku.removeBinderDeadListener(binderDead)
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val shizukuTitle = when {
                        shizukuAuthorized -> "Shizuku 零闪烁通道（已生效）"
                        shizukuAlive -> "Shizuku 零闪烁通道（待授权）"
                        else -> "Shizuku 零闪烁通道（未启动）"
                    }
                    Text(shizukuTitle, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "优先通过 Shizuku 在后台直读剪切板，全应用自动同步且完全无闪烁；若 Shizuku 未启动则自动回退到无障碍与流体云按钮。",
                        style = MaterialTheme.typography.bodySmall
                    )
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
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (shizukuAlive) "授权 Shizuku 零闪烁后台同步" else "打开 Shizuku 激活服务")
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (accessibilityEnabled) "无障碍兜底同步（已开启）" else "无障碍兜底同步（未开启）",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "当 Shizuku 未启动时自动启用兜底：监听复制动作并支持在流体云点击「推送剪切板」一键补发。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    FilledTonalButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (accessibilityEnabled) "查看无障碍设置" else "前往开启无障碍兜底")
                    }
                    OutlinedButton(
                        onClick = {
                            if (!ClipSyncService.isRunning()) {
                                Toast.makeText(context, "请先打开顶部同步开关", Toast.LENGTH_SHORT).show()
                            } else {
                                ClipSyncService.triggerClipboardPush(isManual = true)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("立即推送当前剪切板")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    if (showBtDialog) {
        BondedBluetoothDialog(
            devices = bondedDevices,
            onSelect = { address ->
                btMac = address
                prefs.edit().putString("bt_mac", address).apply()
                showBtDialog = false
            },
            onDismiss = { showBtDialog = false }
        )
    }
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
