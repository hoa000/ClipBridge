package com.clipbridge.x8

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.clipbridge.x8.service.TransferDirection
import com.clipbridge.x8.service.TransferStatus
import com.clipbridge.x8.service.TransferTask
import com.clipbridge.x8.ui.flclash.DashboardBlock
import com.clipbridge.x8.ui.flclash.DashboardCard
import com.clipbridge.x8.ui.flclash.DashboardCardHeader
import com.clipbridge.x8.ui.flclash.DashboardChip
import com.clipbridge.x8.ui.flclash.DashboardChipTone
import com.clipbridge.x8.ui.theme.LocalDashboardColors

/**
 * 独立传输管理页面（FlClash 卡片列表风格）。
 */
@Composable
fun TransfersScreen(
    tasks: List<TransferTask>,
    onOpenTask: (TransferTask) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearCompleted: () -> Unit,
    topContentPadding: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    val activeCount = tasks.count { it.status == TransferStatus.ACTIVE }
    val pausedCount = tasks.count { it.status == TransferStatus.PAUSED }
    val finishedCount = tasks.count {
        it.status == TransferStatus.COMPLETED ||
            it.status == TransferStatus.CANCELLED ||
            it.status == TransferStatus.FAILED
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = topContentPadding + 4.dp,
            bottom = 104.dp
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 顶部概览卡片
        item(key = "summary") {
            DashboardCard {
                DashboardCardHeader(
                    icon = Icons.Rounded.SwapVert,
                    title = "任务概览",
                    trailing = {
                        if (finishedCount > 0) {
                            TextButton(
                                onClick = onClearCompleted,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteSweep,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("清理", fontSize = 12.sp)
                            }
                        }
                    }
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TransferStatBlock(
                        label = "进行中",
                        count = activeCount,
                        tone = if (activeCount > 0) DashboardChipTone.PRIMARY else DashboardChipTone.IDLE,
                        modifier = Modifier.weight(1f)
                    )
                    TransferStatBlock(
                        label = "已暂停",
                        count = pausedCount,
                        tone = if (pausedCount > 0) DashboardChipTone.WARN else DashboardChipTone.IDLE,
                        modifier = Modifier.weight(1f)
                    )
                    TransferStatBlock(
                        label = "已结束",
                        count = finishedCount,
                        tone = DashboardChipTone.IDLE,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        if (tasks.isEmpty()) {
            item(key = "empty") {
                val colors = LocalDashboardColors.current
                val cs = MaterialTheme.colorScheme
                DashboardCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(colors.tone),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapVert,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Text(
                            text = "暂无传输任务",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        Text(
                            text = "发送或接收文件时会在这里显示实时进度\n支持暂停、取消与断点续传",
                            fontSize = 13.sp,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else {
            items(tasks, key = { it.transferId }) { task ->
                DashboardCard(
                    padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    onClick = { onOpenTask(task) }
                ) {
                    TransferTaskContent(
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

@Composable
private fun TransferStatBlock(
    label: String,
    count: Int,
    tone: DashboardChipTone,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (tone) {
        DashboardChipTone.PRIMARY -> cs.primaryContainer to cs.onPrimaryContainer
        DashboardChipTone.WARN -> colors.warnFill to colors.onWarnFill
        DashboardChipTone.OK -> colors.okFill to colors.onOkFill
        DashboardChipTone.ERROR -> colors.errorFill to colors.onErrorFill
        DashboardChipTone.IDLE -> colors.tone to cs.onSurface
    }
    DashboardBlock(
        modifier = modifier,
        radius = 16.dp,
        color = bg,
        padding = PaddingValues(vertical = 10.dp, horizontal = 12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = count.toString(),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = fg,
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
            )
            Text(
                text = label,
                fontSize = 11.sp,
                color = if (tone == DashboardChipTone.IDLE) cs.onSurfaceVariant else fg.copy(alpha = 0.85f)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferManagerSheet(
    tasks: List<TransferTask>,
    onDismiss: () -> Unit,
    onOpenTask: (TransferTask) -> Unit = {},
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
        containerColor = LocalDashboardColors.current.card,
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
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
                        DashboardBlock(
                            modifier = Modifier.fillMaxWidth(),
                            padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            onClick = { onOpenTask(task) }
                        ) {
                            TransferTaskContent(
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
}

@Composable
private fun TransferTaskContent(
    task: TransferTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val isSend = task.direction == TransferDirection.SEND
    val dirLabel = if (isSend) "发送" else "接收"
    val (statusLabel, chipTone) = when (task.status) {
        TransferStatus.ACTIVE -> "传输中" to DashboardChipTone.PRIMARY
        TransferStatus.PAUSED -> "已暂停" to DashboardChipTone.WARN
        TransferStatus.COMPLETED -> "已完成" to DashboardChipTone.OK
        TransferStatus.CANCELLED -> "已取消" to DashboardChipTone.IDLE
        TransferStatus.FAILED -> "失败" to DashboardChipTone.ERROR
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TransferFilePreview(task = task)

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = task.fileName,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "$dirLabel · ${task.channelLabel}",
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    DashboardChip(
                        label = statusLabel,
                        tone = chipTone,
                        showDot = task.status == TransferStatus.ACTIVE
                    )
                }
            }
        }

        if (task.status == TransferStatus.ACTIVE || task.status == TransferStatus.PAUSED) {
            if (task.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { (task.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    trackColor = colors.track
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    trackColor = colors.track
                )
            }
        }

        val sizeDesc = if (task.totalBytes > 0L) {
            "${formatBytes(task.transferredBytes)} / ${formatBytes(task.totalBytes)} (${task.percent}%)"
        } else {
            formatBytes(task.transferredBytes)
        }
        val metaText = if (!task.message.isNullOrBlank()) "$sizeDesc · ${task.message}" else sizeDesc

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = metaText,
                fontSize = 11.sp,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                when (task.status) {
                    TransferStatus.ACTIVE -> {
                        TextButton(
                            onClick = onPause,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("暂停", fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = onCancel,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = null, tint = cs.error, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("取消", fontSize = 12.sp, color = cs.error)
                        }
                    }
                    TransferStatus.PAUSED,
                    TransferStatus.FAILED -> {
                        FilledTonalButton(
                            onClick = onResume,
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("继续", fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = onCancel,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("取消", fontSize = 12.sp, color = cs.error)
                        }
                    }
                    TransferStatus.COMPLETED,
                    TransferStatus.CANCELLED -> {
                        TextButton(
                            onClick = onRemove,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text("移除", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferFilePreview(task: TransferTask) {
    val context = LocalContext.current
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val isSend = task.direction == TransferDirection.SEND
    val ext = task.fileName.substringAfterLast('.', "").lowercase()
    val isImage = task.mimeType.startsWith("image/", ignoreCase = true) ||
        ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")

    val thumbnail by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = task.transferId,
        key2 = task.status
    ) {
        if (!isImage) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            loadTaskThumbnail(context, task, targetSizePx = 144)
        }
    }

    val (icon, bg, fg) = rememberFileIconStyle(ext, task.mimeType, isSend, colors, cs)

    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        val bmp = thumbnail
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = task.fileName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(24.dp)
            )
        }

        // 右下角微型方向角标
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(2.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(if (isSend) cs.primary else colors.ok),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isSend) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                contentDescription = null,
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size(10.dp)
            )
        }
    }
}

private fun rememberFileIconStyle(
    ext: String,
    mimeType: String,
    isSend: Boolean,
    colors: com.clipbridge.x8.ui.theme.DashboardColors,
    cs: androidx.compose.material3.ColorScheme
): Triple<ImageVector, androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> {
    return when {
        mimeType.startsWith("image/", ignoreCase = true) ||
            ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp") ->
            Triple(Icons.Rounded.Image, cs.primaryContainer, cs.onPrimaryContainer)
        mimeType.startsWith("video/", ignoreCase = true) ||
            ext in setOf("mp4", "mkv", "mov", "avi", "webm") ->
            Triple(Icons.Rounded.Movie, colors.warnFill, colors.onWarnFill)
        mimeType.startsWith("audio/", ignoreCase = true) ||
            ext in setOf("mp3", "wav", "flac", "aac", "m4a", "ogg") ->
            Triple(Icons.Rounded.AudioFile, cs.secondaryContainer, cs.onSecondaryContainer)
        ext == "apk" ->
            Triple(Icons.Rounded.Android, colors.okFill, colors.onOkFill)
        ext in setOf("zip", "rar", "7z", "tar", "gz") ->
            Triple(Icons.Rounded.FolderZip, colors.tone, cs.onSurfaceVariant)
        mimeType.contains("pdf", ignoreCase = true) ||
            ext in setOf("pdf", "doc", "docx", "txt", "md", "xls", "xlsx", "ppt", "pptx") ->
            Triple(Icons.Rounded.Description, cs.primaryContainer, cs.onPrimaryContainer)
        else -> Triple(
            Icons.Rounded.InsertDriveFile,
            if (isSend) cs.primaryContainer else colors.okFill,
            if (isSend) cs.onPrimaryContainer else colors.onOkFill
        )
    }
}

private fun loadTaskThumbnail(
    context: Context,
    task: TransferTask,
    targetSizePx: Int
): ImageBitmap? {
    val isReceive = task.direction == TransferDirection.RECEIVE
    val candidateUri: Uri? = if (!isReceive && !task.sourceUri.isNullOrBlank()) {
        Uri.parse(task.sourceUri)
    } else if (task.status == TransferStatus.COMPLETED) {
        findDownloadUriForThumbnail(context, task.fileName)
    } else {
        null
    }
    val uri = candidateUri ?: return null

    return try {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, boundsOpts)
        }
        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        if (maxDim <= 0) return null
        var sampleSize = 1
        while (maxDim / (sampleSize * 2) >= targetSizePx) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)?.asImageBitmap()
        }
    } catch (_: Exception) {
        null
    }
}

private fun findDownloadUriForThumbnail(context: Context, fileName: String): Uri? {
    val projection = arrayOf(
        MediaStore.Downloads._ID,
        MediaStore.Downloads.RELATIVE_PATH
    )
    var fallbackId: Long? = null
    return try {
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf(fileName),
            "${MediaStore.Downloads.DATE_ADDED} DESC"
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
            fallbackId?.let { ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it) }
        }
    } catch (_: Exception) {
        null
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
