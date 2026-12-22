package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.activities.ToggleActivity

object ShortcutUtils {

    fun update(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            val shortcutManager = context.getSystemService(ShortcutManager::class.java)
            val shortcuts = mutableListOf<ShortcutInfo>()

            val toggleIntent = Intent(context, ToggleActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }

            val toggleShortcut = ShortcutInfo.Builder(context, "toggle_service")
                .setShortLabel(context.getString(R.string.toggle_connect))
                .setLongLabel(context.getString(R.string.toggle_connect))
                .setIcon(Icon.createWithResource(context, R.drawable.ic_toggle))
                .setIntent(toggleIntent)
                .build()

            shortcuts.add(toggleShortcut)

            fun modeShortcut(id: String, labelRes: Int, extra: String, iconRes: Int, requestCode: Int) {
                val intent = Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    putExtra(MainActivity.EXTRA_SHORTCUT, extra)
                }
                shortcuts.add(
                    ShortcutInfo.Builder(context, id)
                        .setShortLabel(context.getString(labelRes))
                        .setLongLabel(context.getString(labelRes))
                        .setIcon(Icon.createWithResource(context, iconRes))
                        .setIntent(intent)
                        .build()
                )
            }

            modeShortcut(
                "mode_dpi",
                R.string.shortcut_dpi,
                MainActivity.SHORTCUT_DPI,
                R.mipmap.ic_launcher,
                20,
            )
            modeShortcut(
                "mode_tunnel",
                R.string.shortcut_tunnel,
                MainActivity.SHORTCUT_TUNNEL,
                R.mipmap.ic_launcher,
                21,
            )
            modeShortcut(
                "shortcut_youtube",
                R.string.shortcut_youtube,
                MainActivity.SHORTCUT_YOUTUBE,
                R.drawable.ic_youtube_tunnel,
                23,
            )

            if (context.getPreferences().getCmdEnable()) {
                val history = HistoryUtils(context)
                val pinned = history.getHistory().filter { it.pinned }.take(1)

                pinned.forEachIndexed { index, strategy ->
                    val strategyIntent = Intent(context, ToggleActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        putExtra("strategy", strategy.text)
                    }

                    val fullLabel = strategy.name?.takeIf { it.isNotBlank() } ?: strategy.text
                    val shortLabel = if (fullLabel.length > 15) fullLabel.take(15) + "..." else fullLabel
                    val longLabel = if (fullLabel.length > 30) fullLabel.take(30) + "..." else fullLabel

                    val commandShortcut = ShortcutInfo.Builder(context, "strategy_$index")
                        .setShortLabel(shortLabel)
                        .setLongLabel(longLabel)
                        .setIcon(Icon.createWithResource(context, R.drawable.ic_pin))
                        .setIntent(strategyIntent)
                        .build()

                    shortcuts.add(commandShortcut)
                }
            }

            val maxShortcuts = shortcutManager.maxShortcutCountPerActivity.coerceAtLeast(1)
            shortcutManager.dynamicShortcuts = shortcuts.take(maxShortcuts)
        }
    }

}
