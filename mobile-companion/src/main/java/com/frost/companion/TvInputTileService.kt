package com.frost.companion

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class TvInputTileService : TileService() {

    companion object {
        fun requestTileSync(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, TvInputTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { collapseAndOpenRemotePanel() }
        } else {
            collapseAndOpenRemotePanel()
        }
    }

    private fun collapseAndOpenRemotePanel() {
        val intent = Intent(this, RemoteControlActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                301,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val connected = TvCompanionService.instance?.isTvConnected == true

        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_tv_input)
        tile.label = "TV 滑动遥控"
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (connected) "已连接 · 触控与打字" else "点击唤醒重连"
        }
        tile.updateTile()
    }
}
