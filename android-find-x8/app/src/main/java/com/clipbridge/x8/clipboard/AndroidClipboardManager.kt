package com.clipbridge.x8.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import java.io.File

sealed class ClipReadResult {
    data class FrameReady(val frame: ClipFrame) : ClipReadResult()
    data object SensitiveSkipped : ClipReadResult()
    data object UnchangedOrEcho : ClipReadResult()
    data object ImageTooLarge : ClipReadResult()
    data object Empty : ClipReadResult()
}

class AndroidClipboardManager(
    private val context: Context,
    private val onLocalClip: (ClipFrame) -> Unit,
    private val onSensitiveSkipped: () -> Unit = {}
) {
    private val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private var lastRemoteHash: String? = null
    private var lastRemoteTs: Long = 0L
    private var lastLocalHash: String? = null

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        when (val result = readPrimaryClip(allowDuplicate = false)) {
            is ClipReadResult.FrameReady -> onLocalClip(result.frame)
            ClipReadResult.SensitiveSkipped -> onSensitiveSkipped()
            else -> Unit
        }
    }

    fun start() {
        cm.addPrimaryClipChangedListener(listener)
    }

    fun stop() {
        cm.removePrimaryClipChangedListener(listener)
    }

    /**
     * 服务启动时静默记录当前剪切板哈希作为基线，避免把开开关前已有的旧内容误推给电脑。
     */
    fun seedBaselineIfEmpty() {
        if (lastLocalHash != null) return
        val clip = ShizukuClipboardBridge.readPrimaryClip() ?: try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        } ?: return

        when (val result = parseClipData(clip, allowDuplicate = false)) {
            is ClipReadResult.FrameReady -> {
                lastLocalHash = result.frame.hashHex
            }
            else -> Unit
        }
    }

    /**
     * 读取系统剪切板：若 Shizuku 已授权则优先走零闪烁后台 IClipboard Binder；否则读取当前焦点窗口剪切板。
     * @param allowDuplicate 手动点击「推送剪切板」时允许重复推送相同内容；自动触发时去重防抖。
     */
    fun readPrimaryClip(allowDuplicate: Boolean): ClipReadResult {
        val clip = ShizukuClipboardBridge.readPrimaryClip() ?: try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        } ?: return ClipReadResult.Empty

        return parseClipData(clip, allowDuplicate)
    }

    fun readViaShizukuOnly(allowDuplicate: Boolean): ClipReadResult {
        val clip = ShizukuClipboardBridge.readPrimaryClip() ?: return ClipReadResult.Empty
        return parseClipData(clip, allowDuplicate)
    }

    private fun parseClipData(clip: ClipData, allowDuplicate: Boolean): ClipReadResult {
        if (clip.itemCount == 0) return ClipReadResult.Empty

        // 自动跳过密码管理器标记的敏感内容
        val isSensitive = clip.description.extras?.getBoolean(
            ClipDescription.EXTRA_IS_SENSITIVE, false
        ) == true
        if (isSensitive) return ClipReadResult.SensitiveSkipped

        val item = clip.getItemAt(0)
        val frame: ClipFrame = when {
            item.uri != null && isImageClip(clip.description, item.uri) -> {
                val bytes = readImageBytes(item.uri) ?: return ClipReadResult.ImageTooLarge
                ClipFrame.createImage(bytes)
            }
            !item.text.isNullOrEmpty() -> {
                ClipFrame.createText(item.text.toString())
            }
            else -> return ClipReadResult.Empty
        }

        val now = System.currentTimeMillis()
        if (!allowDuplicate) {
            if (frame.hashHex == lastRemoteHash && now - lastRemoteTs < 5000L) {
                return ClipReadResult.UnchangedOrEcho
            }
            if (frame.hashHex == lastLocalHash) {
                return ClipReadResult.UnchangedOrEcho
            }
        }

        lastLocalHash = frame.hashHex
        return ClipReadResult.FrameReady(frame)
    }

    fun applyRemoteFrame(frame: ClipFrame) {
        lastRemoteHash = frame.hashHex
        lastRemoteTs = System.currentTimeMillis()
        lastLocalHash = frame.hashHex

        when (frame.type) {
            FrameType.TEXT -> {
                val text = frame.payload.toString(Charsets.UTF_8)
                cm.setPrimaryClip(ClipData.newPlainText("ClipBridge", text))
            }
            FrameType.IMAGE -> {
                // 落盘到缓存目录并通过 FileProvider 写 URI，规避 Binder 1MB 上限
                val dir = File(context.cacheDir, "clipboard").apply { mkdirs() }
                val file = File(dir, "remote_clip.png")
                file.writeBytes(frame.payload)
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                cm.setPrimaryClip(ClipData.newUri(context.contentResolver, "ClipBridgeImage", uri))
            }
            else -> Unit
        }
    }

    private fun isImageClip(desc: ClipDescription, uri: Uri): Boolean {
        if (desc.hasMimeType("image/*")) return true
        val mime = context.contentResolver.getType(uri)
        return mime?.startsWith("image/") == true
    }

    private fun readImageBytes(uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size in 1..ClipFrame.MAX_PAYLOAD_BYTES) bytes else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
