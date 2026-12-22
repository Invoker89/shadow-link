package io.github.romanvht.byedpi.utility

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.ewenloy.tgws.TgWsProxyService
import io.github.romanvht.byedpi.services.ServiceManager

/**
 * Режим объединённого приложения Shadow Link:
 *  - DPI (Shadow NET): движок ciadpi + DoH + TG WS;
 *  - Туннель (Link NET): VPN-туннель Link NET.
 *
 * Хранится в default SharedPreferences приложения (файл `<package>_preferences`),
 * тот же файл читает мост ShadowLinkBridge в модуле :linknet.
 */
object ShadowLinkMode {
    const val MODE_DPI = "dpi"
    const val MODE_TUNNEL = "tunnel"
    const val PREF_MODE = "shadow_link_mode"

    private const val LINKNET_MAIN_ACTIVITY = "com.shadow.linknet.MainActivity"
    private const val LINKNET_VPN_SERVICE = "com.shadow.linknet.LinkNetVpnService"
    private const val HOST_MAIN_ACTIVITY = "io.github.romanvht.byedpi.activities.MainActivity"

    fun get(context: Context): String {
        val value = context.getPreferences().getString(PREF_MODE, MODE_DPI)
        return if (value == MODE_TUNNEL) MODE_TUNNEL else MODE_DPI
    }

    fun isTunnel(context: Context): Boolean = get(context) == MODE_TUNNEL

    fun set(context: Context, mode: String) {
        context.getPreferences().edit(commit = true) {
            putString(PREF_MODE, if (mode == MODE_TUNNEL) MODE_TUNNEL else MODE_DPI)
        }
    }

    /** Подготовить режим туннеля: сохранить режим, погасить DPI и TG WS. */
    fun prepareTunnelMode(context: Context) {
        set(context, MODE_TUNNEL)
        // В один момент времени может работать только один VPN приложения.
        runCatching { ServiceManager.stop() }
        // TG WS — локальный прокси для DPI-режима; в туннеле он не нужен и его
        // уведомление конфликтовало бы с уведомлением туннеля.
        stopTgWsForTunnel(context)
    }

    /** Переключиться в режим туннеля и открыть экран Link NET. */
    fun openTunnel(context: Context) {
        prepareTunnelMode(context)
        val intent = Intent().setClassName(context.packageName, LINKNET_MAIN_ACTIVITY).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** Останавливает TG WS на время туннеля, сохраняя настройку для DPI-режима. */
    private fun stopTgWsForTunnel(context: Context) {
        val prefs = context.getPreferences()
        if (!prefs.getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)) return
        runCatching {
            val ext = EwenloyTgWsServiceExtension()
            ext.initialize(context.applicationContext, prefs)
            ext.stop(clearPreference = false)
        }
    }

    /** Возвращает TG WS в DPI-режиме, если он был включён в настройках. */
    fun startTgWsIfEnabled(context: Context) {
        if (isTunnel(context)) return
        if (TgWsProxyService.isRunning.value) return
        val prefs = context.getPreferences()
        if (!prefs.getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)) return
        runCatching {
            val ext = EwenloyTgWsServiceExtension()
            ext.initialize(context.applicationContext, prefs)
            ext.start(prefs)
        }
    }

    /** Остановить VPN-сервис Link NET (штатная команда STOP_VPN). */
    fun stopLinkNetVpn(context: Context) {
        runCatching {
            context.startService(
                Intent().setClassName(context.packageName, LINKNET_VPN_SERVICE)
                    .setAction("STOP_VPN")
            )
        }
    }

    /**
     * Вернуться из Link NET в DPI-режим: переключает pref и поднимает главный
     * экран Shadow Link. VPN Link NET к этому моменту уже остановлен из его UI.
     */
    fun switchBackToDpi(context: Context) {
        set(context, MODE_DPI)
        val intent = Intent().setClassName(context.packageName, HOST_MAIN_ACTIVITY).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
