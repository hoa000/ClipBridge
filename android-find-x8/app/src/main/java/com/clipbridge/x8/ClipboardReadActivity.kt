package com.clipbridge.x8

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import com.clipbridge.x8.service.ClipSyncService

/**
 * 1x1 透明无感读取剪切板中转 Activity（独立空任务栈）：
 * 仅用于获取极短窗口焦点读取系统剪切板，绝不拉起 MainActivity，读完立即关闭。
 */
class ClipboardReadActivity : Activity() {
    companion object {
        const val EXTRA_TRIGGER_SOURCE = "trigger_source"
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_AUTO = "auto"
    }

    private var handled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        if (!handled) {
            handled = true
            finishSilently()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        window.apply {
            setGravity(Gravity.TOP or Gravity.START)
            setLayout(1, 1)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            )
            attributes = attributes.apply {
                x = 0
                y = 0
                alpha = 0f
                dimAmount = 0f
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 600L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            mainHandler.removeCallbacks(timeoutRunnable)
            val source = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: SOURCE_MANUAL
            ClipSyncService.triggerClipboardPush(isManual = source == SOURCE_MANUAL)
            finishSilently()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }

    private fun finishSilently() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }
}
