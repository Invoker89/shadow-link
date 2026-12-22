package com.shadow.linknet

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.edit

/**
 * Мост из UI Link NET в объединённое приложение Shadow Link.
 *
 * Модуль :linknet — библиотека, поэтому классы хоста (Shadow NET) здесь
 * недоступны по имени; переход идёт по имени класса внутри того же APK.
 * Ключ режима лежит в default SharedPreferences хоста (файл
 * `<packageName>_preferences`), который читает и записывает ShadowLinkMode.
 */
object ShadowLinkBridge {
    const val PREF_MODE = "shadow_link_mode"
    const val MODE_DPI = "dpi"
    private const val HOST_MAIN_ACTIVITY = "io.github.romanvht.byedpi.activities.MainActivity"

    /** Переключить режим на DPI и открыть главный экран Shadow Link. */
    fun switchBackToDpi(context: Context) {
        val prefs = context.getSharedPreferences(
            context.packageName + "_preferences",
            Context.MODE_PRIVATE,
        )
        prefs.edit(commit = true) { putString(PREF_MODE, MODE_DPI) }
        val intent = Intent().setClassName(context.packageName, HOST_MAIN_ACTIVITY).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        if (context is Activity) context.finish()
    }
}
