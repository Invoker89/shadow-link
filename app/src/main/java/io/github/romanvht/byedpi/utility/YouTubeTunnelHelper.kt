package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import org.json.JSONObject

/**
 * Гибридный сценарий для сетей, где DPI-обход больше не тянет YouTube:
 * один тап переключает режим на Link NET, поднимает туннель и открывает YouTube.
 * Работает из плитки быстрых настроек, ярлыка и главного экрана.
 */
object YouTubeTunnelHelper {
    const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    private const val STATE_FILE = "service_state.json"
    private const val START_DELAY_MS = 400L

    fun buildYouTubeIntent(context: Context): Intent {
        val launch = context.packageManager.getLaunchIntentForPackage(YOUTUBE_PACKAGE)
        return (launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://m.youtube.com/")))
            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    }

    fun openYouTube(context: Context): Boolean = runCatching {
        context.startActivity(buildYouTubeIntent(context))
    }.isSuccess

    fun readLinkNetState(context: Context): String {
        val file = File(context.filesDir, STATE_FILE)
        if (!file.exists()) return "STOPPED"
        return runCatching {
            JSONObject(file.readText()).optString("state", "STOPPED")
        }.getOrDefault("STOPPED").ifBlank { "STOPPED" }
    }

    fun isLinkNetActive(context: Context): Boolean {
        val state = readLinkNetState(context)
        return state == "CONNECTED" || state == "CONNECTING"
    }

    fun canStartTunnel(context: Context): Boolean =
        runCatching { android.net.VpnService.prepare(context) == null }.getOrDefault(false)

    /**
     * Останавливает DPI/TG WS, ждёт короткую паузу (чтобы старый VPN отпустил
     * интерфейс) и запускает Link NET. [onAfterStart] вызывается сразу после
     * команды запуска — например, чтобы открыть YouTube.
     */
    fun startTunnelDelayed(
        context: Context,
        reason: String,
        onAfterStart: (() -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        ShadowLinkMode.prepareTunnelMode(appContext)
        if (!canStartTunnel(appContext)) return
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching {
                com.shadow.linknet.LinkNetTunnelControl.start(appContext, reason)
            }
            onAfterStart?.invoke()
        }, START_DELAY_MS)
    }
}
