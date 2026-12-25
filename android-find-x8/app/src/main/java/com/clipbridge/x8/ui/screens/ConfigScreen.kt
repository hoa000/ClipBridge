package com.clipbridge.x8.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clipbridge.x8.transport.CloudRelayClient
import com.clipbridge.x8.ui.flclash.DashboardBlock
import com.clipbridge.x8.ui.flclash.DashboardCard
import com.clipbridge.x8.ui.flclash.DashboardCardHeader
import com.clipbridge.x8.ui.flclash.DashboardChip
import com.clipbridge.x8.ui.flclash.DashboardChipTone
import com.clipbridge.x8.ui.flclash.DashboardSwitchRow
import com.clipbridge.x8.ui.theme.AppAccentTheme

@Composable
fun ConfigScreen(
    token: String,
    manualIp: String,
    meshIp: String,
    btMac: String,
    relayEnabled: Boolean,
    relayUrl: String,
    relayPassphrase: String,
    shizukuAlive: Boolean,
    shizukuAuthorized: Boolean,
    accessibilityEnabled: Boolean,
    accentTheme: AppAccentTheme,
    onAccentThemeChanged: (AppAccentTheme) -> Unit,
    onSaveConnection: (
        newToken: String,
        newIp: String,
        newMeshIp: String,
        newBtMac: String,
        newRelayEnabled: Boolean,
        newRelayUrl: String,
        newRelayPassphrase: String
    ) -> Unit,
    onPickBondedBluetooth: () -> Unit,
    onActionShizuku: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    topContentPadding: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    var draftToken by remember(token) { mutableStateOf(token) }
    var draftIp by remember(manualIp) { mutableStateOf(manualIp) }
    var draftMeshIp by remember(meshIp) { mutableStateOf(meshIp) }
    var draftBtMac by remember(btMac) { mutableStateOf(btMac) }
    var draftRelayEnabled by remember(relayEnabled) { mutableStateOf(relayEnabled) }
    var draftRelayUrl by remember(relayUrl) { mutableStateOf(relayUrl) }
    var draftRelayPass by remember(relayPassphrase) { mutableStateOf(relayPassphrase) }

    val hasChanges = draftToken.trim() != token.trim() ||
        draftIp.trim() != manualIp.trim() ||
        draftMeshIp.trim() != meshIp.trim() ||
        draftBtMac.trim() != btMac.trim() ||
        draftRelayEnabled != relayEnabled ||
        CloudRelayClient.normalizeUrl(draftRelayUrl) != relayUrl.trim() ||
        draftRelayPass.trim() != relayPassphrase.trim()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(topContentPadding + 4.dp))

        // 1. 电脑配对与直连通道
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Computer,
                title = "电脑配对与直连",
                trailing = {
                    if (hasChanges) {
                        DashboardChip(
                            label = "未保存",
                            tone = DashboardChipTone.WARN,
                            showDot = true
                        )
                    } else if (token.isNotBlank()) {
                        DashboardChip(
                            label = "已配置",
                            tone = DashboardChipTone.OK
                        )
                    }
                }
            )
            Spacer(Modifier.height(14.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            }
        }

        // 2. 云端加密中转
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Cloud,
                title = "云端加密中转"
            )
            Spacer(Modifier.height(12.dp))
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
                Column(
                    modifier = Modifier.padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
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

        // 3. 蓝牙离线兜底
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Bluetooth,
                title = "蓝牙离线兜底"
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
        }

        // 保存按钮
        Button(
            onClick = {
                onSaveConnection(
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
            contentPadding = PaddingValues(vertical = 14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (hasChanges) "保存并应用配置" else "配置已同步",
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }

        // 4. 后台同步通道（Shizuku + 无障碍）
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Memory,
                title = "后台同步通道"
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Shizuku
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

                // 无障碍兜底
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

        // 5. 外观与主题配色
        DashboardCard {
            val haptic = LocalHapticFeedback.current
            DashboardCardHeader(
                icon = Icons.Rounded.Palette,
                title = "外观配色",
                trailing = {
                    DashboardChip(
                        label = accentTheme.label,
                        tone = DashboardChipTone.PRIMARY
                    )
                }
            )
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppAccentTheme.entries.forEach { preset ->
                    val selected = preset == accentTheme
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                if (!selected) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onAccentThemeChanged(preset)
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .border(
                                    width = if (selected) 2.dp else 0.dp,
                                    color = if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                                    shape = CircleShape
                                )
                                .padding(if (selected) 3.dp else 0.dp)
                                .clip(CircleShape)
                                .background(
                                    if (preset == AppAccentTheme.DYNAMIC) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        preset.swatch
                                    }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                selected -> Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = preset.label,
                                    tint = if (preset == AppAccentTheme.DYNAMIC) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        Color.White
                                    },
                                    modifier = Modifier.size(18.dp)
                                )
                                preset == AppAccentTheme.DYNAMIC -> Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = preset.label,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Text(
                            text = preset.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(92.dp))
    }
}
