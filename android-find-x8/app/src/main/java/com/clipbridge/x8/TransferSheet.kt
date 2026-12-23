package com.clipbridge.x8

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clipbridge.x8.service.TransferDirection
import com.clipbridge.x8.service.TransferStatus
import com.clipbridge.x8.service.TransferTask

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferManagerSheet(
    tasks: List<TransferTask>,
    onDismiss: () -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearCompleted: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "传输管理",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (tasks.any {
                        it.status == TransferStatus.COMPLETED ||
                            it.status == TransferStatus.CANCELLED ||
                            it.status == TransferStatus.FAILED
                    }
                ) {
                    TextButton(onClick = onClearCompleted) {
                        Text("清理已完成")
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (tasks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "暂无传输任务\n发送或接收文件时会在这里显示进度与断点续传",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(tasks, key = { it.transferId }) { task ->
                        TransferTaskCard(
                            task = task,
                            onPause = { onPause(task.transferId) },
                            onResume = { onResume(task.transferId) },
                            onCancel = { onCancel(task.transferId) },
                            onRemove = { onRemove(task.transferId) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferTaskCard(
    task: TransferTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit
) {
    val dirLabel = if (task.direction == TransferDirection.SEND) "发送" else "接收"
    val statusLabel = when (task.status) {
        TransferStatus.ACTIVE -> "传输中"
        TransferStatus.PAUSED -> "已暂停"
        TransferStatus.COMPLETED -> "已完成"
        TransferStatus.CANCELLED -> "已取消"
        TransferStatus.FAILED -> "失败"
    }
    val statusColor = when (task.status) {
        TransferStatus.ACTIVE -> MaterialTheme.colorScheme.primary
        TransferStatus.PAUSED -> MaterialTheme.colorScheme.tertiary
        TransferStatus.COMPLETED -> MaterialTheme.colorScheme.secondary
        TransferStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
        TransferStatus.FAILED -> MaterialTheme.colorScheme.error
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "[$dirLabel · ${task.channelLabel}] ${task.fileName}",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor
                )
            }

            if (task.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { (task.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            } else if (task.status == TransferStatus.ACTIVE) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }

            val sizeDesc = if (task.totalBytes > 0L) {
                "${formatBytes(task.transferredBytes)} / ${formatBytes(task.totalBytes)} (${task.percent}%)"
            } else {
                formatBytes(task.transferredBytes)
            }
            val metaText = if (!task.message.isNullOrBlank()) "$sizeDesc · ${task.message}" else sizeDesc
            Text(
                text = metaText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (task.status) {
                    TransferStatus.ACTIVE -> {
                        TextButton(onClick = onPause) { Text("暂停") }
                        TextButton(onClick = onCancel) {
                            Text("取消", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TransferStatus.PAUSED,
                    TransferStatus.FAILED -> {
                        FilledTonalButton(
                            onClick = onResume,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
                        ) { Text("继续") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = onCancel) {
                            Text("取消并删除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TransferStatus.COMPLETED,
                    TransferStatus.CANCELLED -> {
                        TextButton(onClick = onRemove) { Text("移除") }
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
