package com.clipbridge.x8.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.clipbridge.x8.MainActivity
import com.clipbridge.x8.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ClipSyncTileService : TileService() {

    companion object {
        fun requestUpdate(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ClipSyncTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTile(ClipSyncService.state.value)
        collectJob?.cancel()
        collectJob = scope.launch {
            ClipSyncService.state.collect { syncState ->
                updateTile(syncState)
            }
        }
    }

    override fun onStopListening() {
        collectJob?.cancel()
        collectJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { toggleSync() }
        } else {
            toggleSync()
        }
    }

    override fun onDestroy() {
        collectJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun toggleSync() {
        if (ClipSyncService.isRunning()) {
            stopService(Intent(this, ClipSyncService::class.java))
            applyTileVisual(active = false, subtitle = "未启动")
            return
        }

        try {
            startForegroundService(Intent(this, ClipSyncService::class.java))
            applyTileVisual(active = true, subtitle = "待连接")
        } catch (_: Exception) {
            // 若系统策略拦截后台直接拉起前台服务，立即回滚磁贴状态并跳主页兜底
            applyTileVisual(active = false, subtitle = "未启动")
            try {
                val mainIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val pi = PendingIntent.getActivity(
                    this,
                    2001,
                    mainIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } catch (_: Exception) {
            }
        }
    }

    private fun updateTile(syncState: SyncUiState) {
        val actuallyRunning = ClipSyncService.isRunning() && syncState.running
        if (actuallyRunning) {
            applyTileVisual(active = true, subtitle = syncState.modeLabel.ifBlank { "运行中" })
        } else {
            applyTileVisual(active = false, subtitle = "未启动")
        }
    }

    private fun applyTileVisual(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.label = "ClipBridge"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_clip_copy)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = subtitle
        tile.updateTile()
    }
}
