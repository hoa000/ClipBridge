package com.clipbridge.x8.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import com.clipbridge.x8.ClipboardReadActivity
import com.clipbridge.x8.MainActivity
import com.clipbridge.x8.R
import com.clipbridge.x8.clipboard.ShizukuClipboardBridge

/**
 * ColorOS 17 原生流体云（Android 16+ Live Updates）通知封装
 * - 全状态统一使用圆圈同步图标与等宽 3 字胶囊文案（已连接/待连接/已推送/未推送/已分享/未分享/已接收/已跳过）；
 * - 传输文件时仅展示百分比数字（传 XX%），不挂载进度条组件。
 */
class FluidCloudNotifier(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var lastUpdateTs: Long = 0L
    private var lastProgressTs: Long = 0L
    private var lastProgressPct: Int = -1

    companion object {
        private val LEGACY_CHANNEL_IDS = listOf("clipbridge_live_status", "clipbridge_live_v2", "clipbridge_live_v3")
        const val CHANNEL_ID = "clipbridge_live_v4"
        const val ALERT_CHANNEL_ID = "clipbridge_live_alert_v1"
        const val NOTIFICATION_ID = 10086
    }

    init {
        LEGACY_CHANNEL_IDS.forEach { oldId ->
            try {
                nm.deleteNotificationChannel(oldId)
            } catch (_: Exception) {
            }
        }
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ClipBridge 流体云同步",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "展示 Win11 与 Find X8 的实时连接、推送与文件传输状态"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "ClipBridge 异常与失败提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "分享或传输失败时在流体云弹出展开具体原因"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(alertChannel)
    }

    fun buildNotification(
        capsuleText: String,
        detailText: String,
        enableFluidCloud: Boolean,
        alert: Boolean = false,
        activeTransferId: String? = null,
        pausedTransferId: String? = null
    ): Notification {
        val openMainIntent = Intent(context, MainActivity::class.java)
        val mainPi = PendingIntent.getActivity(
            context, 0, openMainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cleanTitleTag = capsuleText.trim('\u2007', ' ')
        val titleText = "ClipBridge · $cleanTitleTag"
        val channelId = if (alert) ALERT_CHANNEL_ID else CHANNEL_ID
        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_clip_copy)
            .setContentTitle(titleText)
            .setOngoing(true)
            .setOnlyAlertOnce(!alert)
            .setContentIntent(mainPi)

        if (!activeTransferId.isNullOrBlank()) {
            val pausePi = PendingIntent.getService(
                context,
                11,
                Intent(context, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_PAUSE_TRANSFER
                    putExtra(ClipSyncService.EXTRA_TRANSFER_ID, activeTransferId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                context,
                12,
                Intent(context, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_CANCEL_TRANSFER
                    putExtra(ClipSyncService.EXTRA_TRANSFER_ID, activeTransferId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_media_pause),
                    "暂停",
                    pausePi
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    "取消",
                    cancelPi
                ).build()
            )
        } else if (!pausedTransferId.isNullOrBlank()) {
            val resumePi = PendingIntent.getService(
                context,
                13,
                Intent(context, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_RESUME_TRANSFER
                    putExtra(ClipSyncService.EXTRA_TRANSFER_ID, pausedTransferId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                context,
                14,
                Intent(context, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_CANCEL_TRANSFER
                    putExtra(ClipSyncService.EXTRA_TRANSFER_ID, pausedTransferId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_media_play),
                    "继续",
                    resumePi
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    "取消",
                    cancelPi
                ).build()
            )
        } else {
            val pushPi = if (ShizukuClipboardBridge.isAuthorized()) {
                val pushServiceIntent = Intent(context, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_PUSH_CLIPBOARD
                }
                PendingIntent.getService(
                    context, 1, pushServiceIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                val pushClipIntent = Intent(context, ClipboardReadActivity::class.java).apply {
                    putExtra(ClipboardReadActivity.EXTRA_TRIGGER_SOURCE, ClipboardReadActivity.SOURCE_MANUAL)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                }
                PendingIntent.getActivity(
                    context, 1, pushClipIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val pushAction = Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_menu_send),
                "推送剪切板",
                pushPi
            ).build()
            builder.addAction(pushAction)
        }

        if (detailText.isNotBlank()) {
            builder.setContentText(detailText)
            if (alert) {
                builder.setStyle(Notification.BigTextStyle().bigText(detailText))
            }
        }

        // Android 16+ / ColorOS 17 原生 Live Updates 实况流体云胶囊
        if (enableFluidCloud && Build.VERSION.SDK_INT >= 36) {
            val extras = Bundle().apply {
                putBoolean("android.requestPromotedOngoing", true)
            }
            builder.addExtras(extras)
            try {
                builder.setRequestPromotedOngoing(true)
                builder.setShortCriticalText(capsuleText.take(5))
            } catch (_: Throwable) {
                // 降级为普通前台通知，不影响保活
            }
        }

        return builder.build()
    }

    fun update(
        capsuleText: String,
        detailText: String,
        enableFluidCloud: Boolean,
        force: Boolean = false,
        alert: Boolean = false,
        pausedTransferId: String? = null
    ) {
        val now = System.currentTimeMillis()
        if (!force && !alert && now - lastUpdateTs < 5000L) return
        lastUpdateTs = now
        nm.notify(
            NOTIFICATION_ID,
            buildNotification(
                capsuleText,
                detailText,
                enableFluidCloud,
                alert = alert,
                pausedTransferId = pausedTransferId
            )
        )
    }

    /**
     * 传输数字进度刷新：按 200ms 时间节流（另放行起止 0%/100% 与 force），保持极简胶囊数字展示。
     */
    @Synchronized
    fun updateProgress(
        capsuleText: String,
        detailText: String,
        progress: Int,
        enableFluidCloud: Boolean,
        force: Boolean = false,
        activeTransferId: String? = null
    ): Boolean {
        val clamped = progress.coerceIn(0, 100)
        val now = System.currentTimeMillis()
        val changed = clamped != lastProgressPct
        val shouldEmit = force ||
            lastProgressPct < 0 ||
            (changed && (clamped == 100 || (now - lastProgressTs >= 200L)))

        if (!shouldEmit) return false

        lastProgressTs = now
        lastProgressPct = clamped
        nm.notify(
            NOTIFICATION_ID,
            buildNotification(
                capsuleText = capsuleText,
                detailText = detailText,
                enableFluidCloud = enableFluidCloud,
                activeTransferId = activeTransferId
            )
        )
        return true
    }

    @Synchronized
    fun resetProgress() {
        lastProgressTs = 0L
        lastProgressPct = -1
    }

    fun cancel() {
        nm.cancel(NOTIFICATION_ID)
    }
}
