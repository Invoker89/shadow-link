package io.github.romanvht.byedpi.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.PAUSE_ACTION
import io.github.romanvht.byedpi.data.RESTART_ACTION
import io.github.romanvht.byedpi.data.RESUME_ACTION
import io.github.romanvht.byedpi.data.START_ACTION
import io.github.romanvht.byedpi.data.STOP_ACTION
import io.github.romanvht.byedpi.data.TG_WS_START_ACTION
import io.github.romanvht.byedpi.data.TG_WS_STOP_ACTION
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.StrategyAutopilot
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.ShadowLinkMode
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ServiceActionReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "ServiceActionReceiver"
        const val EXTRA_MODE = "mode"
        const val EXTRA_PID = "pid"
        const val ACTION_NETWORK_CHANGED = "io.github.romanvht.byedpi.action.NETWORK_CHANGED"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        if (action == ACTION_NETWORK_CHANGED) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    val appCtx = context.applicationContext
                    val changed = NetworkProfileUtils.applyForCurrentNetwork(appCtx)
                    if (changed) {
                        if (ShadowLinkMode.isTunnel(appCtx)) {
                            val tunnelState = readLinkNetState(appCtx)
                            if (tunnelState == "CONNECTED" || tunnelState == "CONNECTING") {
                                runCatching {
                                    com.shadow.linknet.LinkNetTunnelControl.reapply(
                                        appCtx,
                                        "Смена сети",
                                    )
                                }.onFailure { error ->
                                    Log.e(TAG, "Failed to reapply Link NET profile", error)
                                }
                            }
                        } else if (appStatus.first == AppStatus.Running) {
                            val mode = appCtx.getPreferences().mode()
                            if (mode != Mode.VPN || android.net.VpnService.prepare(appCtx) == null) {
                                ServiceManager.restart(appCtx, mode)
                            }
                        }
                    }
                    // Сбрасываем счётчик отказов автопилота и, если включено,
                    // планируем автоматический «Подбор» только при смене типа
                    // сети (Wi-Fi ↔ мобильная), а не на каждый onAvailable.
                    StrategyAutopilot.onNetworkChanged(appCtx)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to apply network profile", e)
                } finally {
                    pending.finish()
                }
            }
            return
        }

        // TG WS с плитки быстрых настроек: тот же receiver и путь запуска, что у ByeDPI
        if (action == TG_WS_START_ACTION || action == TG_WS_STOP_ACTION) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    val appCtx = context.applicationContext
                    val preferences = appCtx.getPreferences()
                    val tgWs = EwenloyTgWsServiceExtension().apply { initialize(appCtx, preferences) }
                    if (action == TG_WS_START_ACTION) tgWs.start(preferences) else tgWs.stop()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to handle TG WS action: $action", e)
                } finally {
                    pending.finish()
                }
            }
            return
        }

        if (action != START_ACTION && action != RESTART_ACTION && action != RESUME_ACTION &&
            action != STOP_ACTION && action != PAUSE_ACTION) {
            return
        }
        val modeName = intent.getStringExtra(EXTRA_MODE)
        val mode = Mode.entries.firstOrNull { it.name == modeName } ?: return
        val pending = goAsync()

        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                ServiceManager.handleAction(context.applicationContext, action, mode, intent.getIntExtra(EXTRA_PID, 0))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to handle service action: $action", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun readLinkNetState(context: Context): String {
        val file = java.io.File(context.filesDir, "service_state.json")
        if (!file.exists()) return "STOPPED"
        return runCatching {
            org.json.JSONObject(file.readText()).optString("state", "STOPPED")
        }.getOrDefault("STOPPED").ifBlank { "STOPPED" }
    }
}
