package io.github.romanvht.byedpi.services

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.receiver.ServiceActionReceiver
import io.github.romanvht.byedpi.utility.ShadowLinkMode
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import java.io.File
import org.json.JSONObject

@RequiresApi(Build.VERSION_CODES.N)
class QuickTileService : TileService() {

    private val tunnelTileReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == "com.shadow.linknet.VPN_STATE") updateStatus()
        }
    }
    private var tunnelReceiverRegistered = false

    companion object {
        private const val TAG = "QuickTileService"
        private var instance: QuickTileService? = null
        @Volatile private var lastClickMs = 0L
        private const val DEBOUNCE_MS = 2000L

        fun updateTile() {
            instance?.updateStatus()
        }

        // Что переключает плитка: bbd (по умолчанию), tgws или both
        const val QUICK_TILE_MODE_KEY = "quick_tile_mode"
        const val QUICK_TILE_BBD = "bbd"
        const val QUICK_TILE_TG_WS = "tgws"
        const val QUICK_TILE_BOTH = "both"
    }

    private var appTile: Tile? = null
    private val tgWsExt = EwenloyTgWsServiceExtension()

    override fun onStartListening() {
        super.onStartListening()
        instance = this
        appTile = qsTile

        ServiceManager.refresh(this)
        tgWsExt.initialize(this, getPreferences())
        if (!tunnelReceiverRegistered) {
            val filter = android.content.IntentFilter("com.shadow.linknet.VPN_STATE")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(tunnelTileReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(tunnelTileReceiver, filter)
            }
            tunnelReceiverRegistered = true
        }
        updateStatus()
    }

    override fun onStopListening() {
        super.onStopListening()
        if (tunnelReceiverRegistered) {
            runCatching { unregisterReceiver(tunnelTileReceiver) }
            tunnelReceiverRegistered = false
        }
        instance = null
        appTile = null
    }

    override fun onClick() {
        super.onClick()
        ServiceManager.refresh(this)

        val now = System.currentTimeMillis()
        if (now - lastClickMs < DEBOUNCE_MS) {
            Log.d(TAG, "Tile click debounced")
            return
        }
        lastClickMs = now

        handleClick()
    }

    private fun handleClick() {
        if (ShadowLinkMode.isTunnel(this)) {
            toggleTunnel()
            return
        }
        when (tileMode()) {
            QUICK_TILE_TG_WS -> toggleTgWs()
            QUICK_TILE_BOTH -> toggleBoth()
            else -> toggleBbd()
        }
    }

    private fun toggleTunnel() {
        val state = readTunnelState()
        if (state == "CONNECTED" || state == "CONNECTING") {
            com.shadow.linknet.LinkNetTunnelControl.stop(this, "Плитка Shadow Link")
        } else {
            com.shadow.linknet.LinkNetTunnelControl.start(this, "Плитка Shadow Link")
        }
        updateStatus()
    }

    private fun readTunnelState(): String {
        val file = File(filesDir, "service_state.json")
        if (!file.exists()) return "STOPPED"
        return runCatching {
            JSONObject(file.readText()).optString("state", "STOPPED")
        }.getOrDefault("STOPPED").ifBlank { "STOPPED" }
    }

    private fun tileMode(): String =
        getPreferences().getString(QUICK_TILE_MODE_KEY, QUICK_TILE_BBD)?.lowercase() ?: QUICK_TILE_BBD

    private fun tgWsEnabled(): Boolean =
        getPreferences().getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)

    private fun tgWsRunning(): Boolean = tgWsEnabled() && tgWsExt.isRunning()

    private fun toggleBbd() {
        when (appStatus.first) {
            AppStatus.Halted -> startService(getPreferences().mode())
            AppStatus.Running -> stopService()
        }
    }

    // Повторяет кнопку TG WS в приложении: сначала настройка, затем сервис
    private fun toggleTgWs() {
        val turnOn = !tgWsRunning()
        setTgWsPreference(turnOn)
        sendTgWsAction(turnOn)
    }

    // Тап поднимает сразу ByeDPI и TG WS, второй тап останавливает оба
    private fun toggleBoth() {
        val bbdRunning = appStatus.first == AppStatus.Running
        val turnOn = !(bbdRunning && tgWsRunning())

        if (turnOn) {
            if (!bbdRunning) startService(getPreferences().mode())
            setTgWsPreference(true)
            sendTgWsAction(true)
        } else {
            if (bbdRunning) stopService()
            setTgWsPreference(false)
            sendTgWsAction(false)
        }
    }

    private fun setTgWsPreference(enabled: Boolean) {
        getPreferences().edit()
            .putBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, enabled)
            .apply()
    }

    // TG WS стартует через тот же receiver, что и ByeDPI: путь проверен на Android 12+
    private fun sendTgWsAction(start: Boolean) {
        sendBroadcast(Intent(this, ServiceActionReceiver::class.java)
            .setAction(if (start) TG_WS_START_ACTION else TG_WS_STOP_ACTION))
    }

    private fun startService(mode: Mode) {
        if (mode == Mode.VPN && VpnService.prepare(this) != null) {
            return
        }
        sendBroadcast(Intent(this, ServiceActionReceiver::class.java).setAction(START_ACTION)
            .putExtra(ServiceActionReceiver.EXTRA_MODE, mode.name))
    }

    private fun stopService() {
        sendBroadcast(Intent(this, ServiceActionReceiver::class.java).setAction(STOP_ACTION)
            .putExtra(ServiceActionReceiver.EXTRA_MODE, appStatus.second.name))
        setState(Tile.STATE_INACTIVE)
    }

    private fun updateStatus() {
        if (ShadowLinkMode.isTunnel(this)) {
            val state = readTunnelState()
            setState(
                if (state == "CONNECTED" || state == "CONNECTING") Tile.STATE_ACTIVE
                else Tile.STATE_INACTIVE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appTile?.subtitle = tunnelSubtitle(state)
            }
            return
        }
        val running = when (tileMode()) {
            QUICK_TILE_TG_WS -> tgWsRunning()
            QUICK_TILE_BOTH -> appStatus.first == AppStatus.Running && tgWsRunning()
            else -> appStatus.first == AppStatus.Running
        }
        setState(if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE)
        updateTileLabel(running)
    }

    /** Подпись плитки: режим + состояние (или страна/адрес для туннеля). */
    private fun updateTileLabel(running: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val target = when (tileMode()) {
            QUICK_TILE_TG_WS -> getString(R.string.quick_tile_label_tgws)
            QUICK_TILE_BOTH -> getString(R.string.quick_tile_label_both)
            else -> getString(R.string.quick_tile_label_dpi)
        }
        val status = getString(
            if (running) R.string.quick_tile_state_running else R.string.quick_tile_state_off
        )
        appTile?.subtitle = getString(R.string.quick_tile_subtitle_format, target, status)
    }

    private fun tunnelSubtitle(state: String): String {
        val label = getString(R.string.quick_tile_label_tunnel)
        return when (state) {
            "CONNECTED" -> {
                val snapshot = readTunnelSnapshot()
                val headline = com.shadow.linknet.CountryPresentation.connectedHeadline(
                    this,
                    snapshot?.optString("country").orEmpty(),
                    snapshot?.optString("ipv4").orEmpty()
                        .ifBlank { snapshot?.optString("ipv6").orEmpty() },
                )
                headline.ifBlank {
                    getString(
                        R.string.quick_tile_subtitle_format,
                        label,
                        getString(R.string.quick_tile_state_running),
                    )
                }
            }
            "CONNECTING" -> getString(
                R.string.quick_tile_subtitle_format,
                label,
                getString(R.string.quick_tile_state_connecting),
            )
            else -> getString(
                R.string.quick_tile_subtitle_format,
                label,
                getString(R.string.quick_tile_state_off),
            )
        }
    }

    private fun readTunnelSnapshot(): JSONObject? {
        val file = File(filesDir, "tunnel_ui_snapshot.json")
        if (!file.exists()) return null
        return runCatching { JSONObject(file.readText()) }.getOrNull()
    }

    private fun setState(state: Int) {
        appTile?.apply {
            this.state = state
            updateTile()
        }
    }
}
