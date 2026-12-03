package com.clipbridge.x8.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.clipbridge.x8.ClipboardReadActivity
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge

/**
 * 轻量无障碍监听服务：仅监听系统复制提示 Toast 与点击「复制/Copy」动作，
 * 触发时以独立空任务栈 + 显式零动画的透明焦点页读取剪切板并推送至 Win11。
 */
class ClipboardAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastTriggerTs = 0L

    companion object {
        private val COPY_KEYWORDS = listOf(
            "已复制", "复制成功", "复制到剪贴板", "复制到剪切板",
            "copied", "copy to clipboard"
        )
        private val CLICK_COPY_EXACT = setOf("复制", "拷贝", "copy", "复制链接", "复制文本", "复制全文")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !ClipSyncService.isRunning()) return
        if (event.packageName?.toString() == packageName) return

        val shouldTrigger = when (event.eventType) {
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val text = event.text.joinToString(" ").lowercase()
                COPY_KEYWORDS.any { text.contains(it) }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val text = buildString {
                    append(event.text.joinToString(" "))
                    event.contentDescription?.let { append(' ').append(it) }
                }.trim().lowercase()
                text in CLICK_COPY_EXACT || text.startsWith("复制") || text == "copy"
            }
            else -> false
        }

        if (!shouldTrigger) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerTs < 1200L) return
        lastTriggerTs = now

        handler.postDelayed({
            if (!ClipSyncService.isRunning()) return@postDelayed
            if (ShizukuClipboardBridge.isAuthorized()) {
                ClipSyncService.triggerShizukuClipboardPush(isManual = false)
                return@postDelayed
            }
            try {
                val intent = Intent(this, ClipboardReadActivity::class.java).apply {
                    putExtra(ClipboardReadActivity.EXTRA_TRIGGER_SOURCE, ClipboardReadActivity.SOURCE_AUTO)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        }, 180L)
    }

    override fun onInterrupt() = Unit
}
