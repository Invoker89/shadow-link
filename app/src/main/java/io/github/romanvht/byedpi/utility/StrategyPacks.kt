package io.github.romanvht.byedpi.utility

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Наборы стратегий для «Подбора». Пользователь выбирает любую комбинацию
 * галочками: Zapret2, Основной, Резерв, OpenCode.
 */
object StrategyPacks {
    const val PREF_KEYS = "byedpi_proxytest_packs"
    const val PREF_LEGACY = "byedpi_proxytest_pack"

    const val ZAPRET2 = "zapret2"
    const val BASE = "base"
    const val RESERVE = "reserve"
    const val OPENCODE = "opencode"

    val ALL = listOf(ZAPRET2, BASE, RESERVE, OPENCODE)

    /** Возвращает выбранные наборы; при первом запуске мигрирует старую одиночную настройку. */
    fun selected(prefs: SharedPreferences): Set<String> {
        val stored = prefs.getStringSet(PREF_KEYS, null)
        if (stored != null) {
            val valid = stored.filter { it in ALL }.toSet()
            if (valid.isNotEmpty()) return valid
        }
        val legacy = prefs.getString(PREF_LEGACY, BASE) ?: BASE
        val migrated = when (legacy) {
            ZAPRET2 -> setOf(ZAPRET2)
            RESERVE -> setOf(RESERVE)
            OPENCODE -> setOf(OPENCODE)
            "all" -> setOf(ZAPRET2, BASE, RESERVE)
            else -> setOf(BASE)
        }
        prefs.edit().putStringSet(PREF_KEYS, migrated).apply()
        return migrated
    }

    fun save(prefs: SharedPreferences, values: Set<String>) {
        val valid = values.filter { it in ALL }.toSet().ifEmpty { setOf(BASE) }
        prefs.edit().putStringSet(PREF_KEYS, valid).apply()
    }

    /** Ассеты стратегий в порядке показа: Zapret2 → Основной → Резерв → OpenCode. */
    fun assetNames(values: Set<String>): List<String> {
        val assets = ArrayList<String>()
        if (ZAPRET2 in values) assets.add("zapret2_strategies.list")
        if (BASE in values) assets.add("proxytest_strategies.list")
        if (RESERVE in values) {
            assets.add("proxytest_strategies_extra.list")
            assets.add("proxytest_strategies_legacy.list")
        }
        if (OPENCODE in values) assets.add("opencode_strategies.list")
        return assets
    }
}
