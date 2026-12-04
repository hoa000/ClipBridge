package com.clipbridge.x8

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.clipbridge.x8.service.ClipSyncService

/**
 * 透明无界面分享中转入口：
 * - 分享文件（单文件/多文件）：仅走 Wi-Fi 流式上传到 Win11 并自动写入电脑 Ctrl+V；
 * - 分享纯文字/网址：走 Wi-Fi 或蓝牙同步到 Win11 剪切板。
 * 全程状态实时通过流体云反馈，Activity 随即关闭不打断当前页面。
 */
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractSharedUris(intent)
        if (uris.isNotEmpty()) {
            if (!ClipSyncService.isRunning()) {
                val reason = "同步服务未启动，请先打开 ClipBridge 同步开关"
                ClipSyncService.notifyShareFailed(reason)
                Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            if (!ClipSyncService.isAnyConnected()) {
                val reason = "未连接到 Win11 电脑（局域网与蓝牙均未连接）"
                ClipSyncService.notifyShareFailed(reason)
                Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                finish()
                return
            }

            val clipData = ClipData.newRawUri("ClipBridgeFiles", uris.first())
            for (i in 1 until uris.size) {
                clipData.addItem(ClipData.Item(uris[i]))
            }

            val serviceIntent = Intent(this, ClipSyncService::class.java).apply {
                action = ClipSyncService.ACTION_SEND_FILES
                this.clipData = clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startService(serviceIntent)
            finish()
            return
        }

        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
        if (sharedText != null) {
            if (!ClipSyncService.isRunning()) {
                val reason = "同步服务未启动，请先打开 ClipBridge 同步开关"
                ClipSyncService.notifyShareFailed(reason)
                Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            if (!ClipSyncService.isAnyConnected()) {
                val reason = "未连接到 Win11 电脑（局域网与蓝牙均未连接）"
                ClipSyncService.notifyShareFailed(reason)
                Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                finish()
                return
            }

            val serviceIntent = Intent(this, ClipSyncService::class.java).apply {
                action = ClipSyncService.ACTION_SEND_SHARED_TEXT
                putExtra(ClipSyncService.EXTRA_SHARED_TEXT, sharedText)
            }
            startService(serviceIntent)
            finish()
            return
        }

        Toast.makeText(this, "未识别到可分享的文件或文字", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = LinkedHashSet<Uri>()

        when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { result.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    ?.filterNotNull()
                    ?.let { result.addAll(it) }
            }
        }

        if (result.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { result.add(it) }
                }
            }
        }

        return result.toList()
    }
}
