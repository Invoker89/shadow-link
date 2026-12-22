package io.github.romanvht.byedpi.services

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.utility.ShadowLinkMode
import io.github.romanvht.byedpi.utility.YouTubeTunnelHelper

/**
 * Плитка «YouTube через туннель»: один тап по плитке переключает Shadow Link
 * на Link NET (если ещё не включён), поднимает туннель и открывает YouTube.
 * Если VPN-разрешение ещё не выдано — открывает приложение, где его можно дать.
 */
@RequiresApi(Build.VERSION_CODES.N)
class YouTubeTunnelTileService : TileService() {
    private var receiverRegistered = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.shadow.linknet.VPN_STATE") updateTile()
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!receiverRegistered) {
            val filter = IntentFilter("com.shadow.linknet.VPN_STATE")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(stateReceiver, filter)
            }
            receiverRegistered = true
        }
        updateTile()
    }

    override fun onStopListening() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(stateReceiver) }
            receiverRegistered = false
        }
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val active = ShadowLinkMode.isTunnel(this) && YouTubeTunnelHelper.isLinkNetActive(this)
        if (active) {
            openYouTubeFromTile()
            return
        }
        if (YouTubeTunnelHelper.canStartTunnel(this)) {
            YouTubeTunnelHelper.startTunnelDelayed(this, "Плитка YouTube")
            openYouTubeFromTile()
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(MainActivity.EXTRA_SHORTCUT, MainActivity.SHORTCUT_YOUTUBE)
            }
            startActivityFromTile(intent)
        }
        updateTile()
    }

    private fun openYouTubeFromTile() {
        startActivityFromTile(YouTubeTunnelHelper.buildYouTubeIntent(this))
    }

    private fun startActivityFromTile(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                7001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val active = ShadowLinkMode.isTunnel(this) && YouTubeTunnelHelper.isLinkNetActive(this)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.quick_tile_youtube)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (active) R.string.quick_tile_youtube_active else R.string.quick_tile_youtube_hint
            )
        }
        tile.updateTile()
    }
}
