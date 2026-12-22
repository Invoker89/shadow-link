package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.edit
import java.io.File

/**
 * Профиль сети (Wi-Fi / мобильная): хранит отдельные настройки DPI
 * (byedpi_cmd_args), DNS (dns_ip), DoH, режим и параметры туннеля Link NET.
 * Переключение типа сети применяет нужный профиль без ручных действий.
 */
object NetworkProfileUtils {
    const val PREF_ENABLED = "network_profiles_enabled"
    private const val PREF_LAST_TYPE = "net_profile_last_type"
    private const val PREF_OVERRIDE_TYPE = "net_profile_override_type"
    private const val KEY_CMD = "byedpi_cmd_args"
    private const val KEY_DNS = "dns_ip"
    private const val KEY_DOH_ENABLED = "doh_enabled"
    private const val KEY_DOH_PROVIDER = "doh_provider"

    private const val LINKNET_PREFS = "nova_warp_config"
    private val LINKNET_STRING_KEYS = listOf(
        "imported_protocol_preference",
        "traffic_mask_mode",
        "traffic_mask_host",
        "sni_mask_mode",
        "main_background_mode",
        "dns_settings_json",
        "vless_config_link",
        "vless_profile_links",
        "domain_bypass_zones",
        "domain_bypass_custom",
    )
    private val LINKNET_BOOL_KEYS = listOf(
        "auto_reconnect",
        "auto_app_update",
        "russian_direct_apps_enabled",
        "domain_bypass_enabled",
    )
    private val LINKNET_INT_KEYS = listOf(
        "tunnel_mtu",
        "split_mode",
    )
    private val LINKNET_SET_KEYS = listOf(
        "split_apps",
        "direct_apps",
        "direct_apps_excluded",
        "dns_exclusive_restore_apps",
    )
    private val LINKNET_FILES = LinkNetDataFiles.PROFILE_FILES

    fun currentType(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "wifi"
        fun detect(caps: NetworkCapabilities?): String? = when {
            caps == null -> null
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
            else -> null
        }
        val active = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        detect(active)?.let { return it }
        // В активном VPN-режиме activeNetwork может быть только TRANSPORT_VPN,
        // без Wi‑Fi/Cellular. Ищем реальную нижележащую сеть, иначе на мобильном
        // интернете ошибочно выбирался бы профиль Wi‑Fi.
        val networks = runCatching { cm.allNetworks }.getOrDefault(emptyArray<android.net.Network>())
        for (network in networks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                detect(caps)?.let { return it }
            }
        }
        return "wifi"
    }

    /** Нормализует тип сети: только "wifi" или "mobile". */
    private fun normalizeType(type: String): String = if (type == "mobile") "mobile" else "wifi"

    /**
     * Активный профиль стратегии: ручной выбор пользователя (Wi‑Fi/Мобильная)
     * или фактический тип сети. Нужен для быстрого переключения без смены сети.
     */
    fun activeType(context: Context): String {
        val prefs = context.getPreferences()
        val override = prefs.getString(PREF_OVERRIDE_TYPE, null)
        return if (override == "wifi" || override == "mobile") override else currentType(context)
    }

    fun profileCommand(context: Context, type: String): String {
        val normalized = normalizeType(type)
        return context.getPreferences().getString("profile_${normalized}_cmd", null).orEmpty()
    }

    /** Сохраняет выбранную стратегию в текущий активный профиль сети. */
    fun saveCurrentCommand(context: Context, command: String) {
        val prefs = context.getPreferences()
        val type = activeType(context)
        prefs.edit(commit = true) {
            putString(KEY_CMD, command)
            putString("profile_${type}_cmd", command)
        }
    }

    /**
     * Быстро переключает активную стратегию между профилями Wi‑Fi и мобильной
     * сети. Если выбран фактический тип сети, ручной override снимается.
     */
    @Synchronized
    fun switchToProfile(context: Context, targetType: String): Boolean {
        val target = normalizeType(targetType)
        val prefs = context.getPreferences()
        val actual = currentType(context)
        val targetCmd = prefs.getString("profile_${target}_cmd", null).orEmpty()
        if (targetCmd.isBlank()) return false
        val prev = activeType(context)
        val current = prefs.getString(KEY_CMD, "").orEmpty()
        prefs.edit(commit = true) {
            if (prev != target && current.isNotBlank()) {
                putString("profile_${prev}_cmd", current)
            }
            putString(KEY_CMD, targetCmd)
            if (target == actual) {
                remove(PREF_OVERRIDE_TYPE)
            } else {
                putString(PREF_OVERRIDE_TYPE, target)
            }
        }
        return true
    }

    /**
     * Применяет профиль текущего типа сети. Возвращает true, если тип сети
     * изменился по сравнению с последним сохранённым и профиль был загружен.
     * Ручной override сохраняется, пока физический тип сети не сменился.
     */
    @Synchronized
    fun applyForCurrentNetwork(context: Context): Boolean {
        val prefs = context.getPreferences()
        if (!prefs.getBoolean(PREF_ENABLED, true)) return false
        val type = currentType(context)
        val last = prefs.getString(PREF_LAST_TYPE, null)
        val override = prefs.getString(PREF_OVERRIDE_TYPE, null)
        if (last == null) {
            // Первый запуск: сохраняем текущую стратегию за фактической сетью.
            saveProfile(context, prefs, type)
            prefs.edit(commit = true) { putString(PREF_LAST_TYPE, type) }
            return false
        }
        // Сеть не менялась — не трогаем ручной quick-switch профиль.
        if (last == type) return false
        // Если был ручной override, его стратегия не должна перезаписать
        // профиль старой физической сети.
        if (override == null) {
            saveProfile(context, prefs, last)
        }
        if (!loadProfile(context, prefs, type)) {
            saveProfile(context, prefs, type)
        }
        prefs.edit(commit = true) {
            putString(PREF_LAST_TYPE, type)
            remove(PREF_OVERRIDE_TYPE)
        }
        return true
    }

    private fun saveProfile(context: Context, prefs: SharedPreferences, type: String) {
        prefs.edit(commit = true) {
            putString("profile_${type}_cmd", prefs.getString(KEY_CMD, ""))
            putString("profile_${type}_dns", prefs.getString(KEY_DNS, ""))
            putBoolean("profile_${type}_doh_en", prefs.getBoolean(KEY_DOH_ENABLED, true))
            putString("profile_${type}_doh_prov", prefs.getString(KEY_DOH_PROVIDER, "auto"))
        }
        saveLinkNetProfile(context, prefs, type)
    }

    private fun loadProfile(context: Context, prefs: SharedPreferences, type: String): Boolean {
        val cmd = prefs.getString("profile_${type}_cmd", null)
        val dns = prefs.getString("profile_${type}_dns", null)
        val hasDoh = prefs.contains("profile_${type}_doh_en")
        val hasLinkNet = loadLinkNetProfile(context, prefs, type)
        if (cmd.isNullOrEmpty() && dns.isNullOrEmpty() && !hasDoh && !hasLinkNet) {
            return false
        }
        prefs.edit(commit = true) {
            if (!cmd.isNullOrEmpty()) putString(KEY_CMD, cmd)
            if (!dns.isNullOrEmpty()) putString(KEY_DNS, dns)
            if (hasDoh) {
                putBoolean(KEY_DOH_ENABLED, prefs.getBoolean("profile_${type}_doh_en", true))
                prefs.getString("profile_${type}_doh_prov", null)?.takeIf { it.isNotBlank() }?.let { putString(KEY_DOH_PROVIDER, it) }
            }
        }
        return true
    }

    private fun saveLinkNetProfile(context: Context, prefs: SharedPreferences, type: String) {
        val lnPrefs = context.getSharedPreferences(LINKNET_PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        LINKNET_STRING_KEYS.forEach { key ->
            val value = lnPrefs.getString(key, null)
            if (value != null) editor.putString("ln_profile_${type}_s_$key", value)
            else editor.remove("ln_profile_${type}_s_$key")
        }
        LINKNET_BOOL_KEYS.forEach { key ->
            if (lnPrefs.contains(key)) editor.putBoolean("ln_profile_${type}_b_$key", lnPrefs.getBoolean(key, false))
            else editor.remove("ln_profile_${type}_b_$key")
        }
        LINKNET_INT_KEYS.forEach { key ->
            if (lnPrefs.contains(key)) {
                editor.putInt("ln_profile_${type}_i_$key", lnPrefs.getInt(key, 0))
            } else {
                editor.remove("ln_profile_${type}_i_$key")
            }
        }
        LINKNET_SET_KEYS.forEach { key ->
            val value = runCatching { lnPrefs.getStringSet(key, null) }.getOrNull()
            if (value != null) editor.putStringSet("ln_profile_${type}_set_$key", value.toSet())
            else editor.remove("ln_profile_${type}_set_$key")
        }
        LINKNET_FILES.forEach { name ->
            val file = File(context.filesDir, name)
            if (file.exists()) editor.putString("ln_profile_${type}_f_$name", file.readText())
            else editor.remove("ln_profile_${type}_f_$name")
        }
        editor.commit()
    }

    private fun loadLinkNetProfile(context: Context, prefs: SharedPreferences, type: String): Boolean {
        val lnPrefs = context.getSharedPreferences(LINKNET_PREFS, Context.MODE_PRIVATE)
        var found = false
        val editor = lnPrefs.edit()
        LINKNET_STRING_KEYS.forEach { key ->
            val value = prefs.getString("ln_profile_${type}_s_$key", null)
            if (value != null) {
                editor.putString(key, value)
                found = true
            }
        }
        LINKNET_BOOL_KEYS.forEach { key ->
            val fullKey = "ln_profile_${type}_b_$key"
            if (prefs.contains(fullKey)) {
                editor.putBoolean(key, prefs.getBoolean(fullKey, false))
                found = true
            }
        }
        LINKNET_INT_KEYS.forEach { key ->
            val fullKey = "ln_profile_${type}_i_$key"
            if (prefs.contains(fullKey)) {
                editor.putInt(key, prefs.getInt(fullKey, 0))
                found = true
            }
        }
        LINKNET_SET_KEYS.forEach { key ->
            val fullKey = "ln_profile_${type}_set_$key"
            if (prefs.contains(fullKey)) {
                val value = prefs.getStringSet(fullKey, emptySet()) ?: emptySet()
                editor.putStringSet(key, value.toSet())
                found = true
            }
        }
        if (found) editor.commit()
        LINKNET_FILES.forEach { name ->
            val fullKey = "ln_profile_${type}_f_$name"
            if (prefs.contains(fullKey)) {
                val content = prefs.getString(fullKey, null)
                if (content != null) {
                    runCatching { File(context.filesDir, name).writeText(content) }
                    found = true
                }
            }
        }
        return found
    }
}
