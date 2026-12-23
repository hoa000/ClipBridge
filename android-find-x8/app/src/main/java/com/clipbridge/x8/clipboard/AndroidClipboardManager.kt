package com.clipbridge.x8.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import java.io.ByteArrayOutputStream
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
    private val prefs = context.getSharedPreferences("clipbridge", Context.MODE_PRIVATE)
    private val lock = Any()
    private var lastRemoteHash: String? = null
    private var lastRemoteTs: Long = 0L
    private var lastLocalHash: String? = prefs.getString("last_local_clip_hash", null)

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
        synchronized(lock) {
            if (lastLocalHash != null) return
        }
        val clip = ShizukuClipboardBridge.readPrimaryClip() ?: try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        } ?: return

        when (val result = parseClipData(clip, allowDuplicate = false)) {
            is ClipReadResult.FrameReady -> {
                synchronized(lock) {
                    setLastLocalHashLocked(result.frame.hashHex)
                }
            }
            else -> Unit
        }
    }

    /**
     * 亮屏/解锁保护期内静默同步当前剪切板哈希为基线，不触发推送。
     */
    fun refreshBaselineSilent() {
        val clip = ShizukuClipboardBridge.readPrimaryClip() ?: try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        } ?: return

        parseClipData(clip, allowDuplicate = false)
    }

    private fun setLastLocalHashLocked(hash: String) {
        lastLocalHash = hash
        prefs.edit().putString("last_local_clip_hash", hash).apply()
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

        val item0 = clip.getItemAt(0)
        val frame: ClipFrame = if (item0.uri != null && isImageClip(clip.description, item0.uri)) {
            val bytes = readImageBytes(item0.uri) ?: return ClipReadResult.ImageTooLarge
            ClipFrame.createImage(bytes)
        } else {
            val fullText = extractFullText(clip)
            if (fullText.isEmpty()) return ClipReadResult.Empty
            ClipFrame.createText(fullText)
        }

        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!allowDuplicate) {
                if (frame.hashHex == lastRemoteHash && now - lastRemoteTs < 5000L) {
                    return ClipReadResult.UnchangedOrEcho
                }
                if (frame.hashHex == lastLocalHash) {
                    return ClipReadResult.UnchangedOrEcho
                }
            }

            setLastLocalHashLocked(frame.hashHex)
        }
        return ClipReadResult.FrameReady(frame)
    }

    fun applyRemoteFrame(frame: ClipFrame): Boolean {
        synchronized(lock) {
            lastRemoteHash = frame.hashHex
            lastRemoteTs = System.currentTimeMillis()
        }

        var written = false
        var expectedImageUri: Uri? = null
        when (frame.type) {
            FrameType.TEXT -> {
                val text = frame.payload.toString(Charsets.UTF_8)
                val clip = ClipData.newPlainText("ClipBridge", text)
                // 优先走 Shizuku 后台直写，规避 ColorOS 17 后台静默拦截 setPrimaryClip
                written = ShizukuClipboardBridge.writePrimaryClip(clip)
                if (!written) {
                    try {
                        cm.setPrimaryClip(clip)
                        written = true
                    } catch (_: Exception) {
                    }
                }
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
                expectedImageUri = uri
                val clip = ClipData.newUri(context.contentResolver, "ClipBridgeImage", uri)
                if (ShizukuClipboardBridge.isAuthorized()) {
                    try {
                        context.grantUriPermission(
                            "com.android.shell",
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Exception) {
                    }
                    written = ShizukuClipboardBridge.writePrimaryClip(clip)
                }
                if (!written) {
                    try {
                        cm.setPrimaryClip(clip)
                        written = true
                    } catch (_: Exception) {
                    }
                }
            }
            else -> return false
        }

        if (!written) return false

        val verified = verifyClipboardMatches(frame, expectedImageUri)
        if (verified) {
            synchronized(lock) {
                setLastLocalHashLocked(frame.hashHex)
            }
        }
        return verified
    }

    private fun verifyClipboardMatches(frame: ClipFrame, expectedImageUri: Uri?): Boolean {
        if (!ShizukuClipboardBridge.isAuthorized()) return true
        val readBack = ShizukuClipboardBridge.readPrimaryClip() ?: return false
        if (readBack.itemCount == 0) return false
        return when (frame.type) {
            FrameType.TEXT -> {
                val actualText = extractFullText(readBack)
                actualText.isNotEmpty() && ClipFrame.createText(actualText).hashHex == frame.hashHex
            }
            FrameType.IMAGE -> {
                val item0 = readBack.getItemAt(0) ?: return false
                val actualUri = item0.uri ?: return false
                if (expectedImageUri != null && actualUri == expectedImageUri) {
                    true
                } else if (isImageClip(readBack.description, actualUri)) {
                    val bytes = readImageBytes(actualUri) ?: return false
                    ClipFrame.createImage(bytes).hashHex == frame.hashHex
                } else {
                    false
                }
            }
            else -> false
        }
    }

    private fun extractFullText(clip: ClipData): String {
        val isTextMime = clip.description.hasMimeType("text/*")
        val sb = StringBuilder()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val part: CharSequence? = when {
                !item.text.isNullOrEmpty() -> item.text
                item.uri != null && isTextMime -> try {
                    item.coerceToText(context)
                } catch (_: Exception) {
                    null
                }
                else -> null
            }
            if (!part.isNullOrEmpty()) {
                sb.append(part)
            }
        }
        return sb.toString()
    }

    private fun isImageClip(desc: ClipDescription, uri: Uri): Boolean {
        if (desc.hasMimeType("image/*")) return true
        val mime = context.contentResolver.getType(uri)
        return mime?.startsWith("image/") == true
    }

    private fun readImageBytes(uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > ClipFrame.MAX_PAYLOAD_BYTES) return null
                    out.write(buffer, 0, read)
                }
                if (total > 0) out.toByteArray() else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
