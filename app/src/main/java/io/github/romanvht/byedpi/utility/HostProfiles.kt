package io.github.romanvht.byedpi.utility

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * Профили по доменам (hostlist-профили) для DPI-режима.
 *
 * Каждый профиль — отдельная группа ciadpi с условием `-H ":host1 host2"`:
 * для совпавшего SNI/Host применяется команда профиля, для остальных хостов —
 * основная стратегия. Группы собираются в порядке списка (первое совпадение
 * выигрывает), поэтому команда профиля обязана быть одной группой без `-A`.
 */
object HostProfiles {
    data class Rule(val hosts: List<String>, val command: String)

    const val PREF_ENABLED = "host_profiles_enabled"
    const val PREF_RULES = "host_profiles_json"

    /** Домены OpenCode Mobile / Rune / OpenTunnel (суффиксное совпадение покрывает поддомены). */
    const val OPENCODE_PRESET_HOSTS = "opentunnel.xyz opencode.ai rune.ai iroh.link"

    /**
     * Одна группа для профиля OpenCode Android: split/disorder без fake-пакета.
     * Fake TLS с TTL 6 для близкого сервера OpenTunnel (168.220.93.252) мог
     * доходить до сервера и ломать рукопожатие (SSLHandshakeException).
     */
    const val OPENCODE_PRESET_COMMAND =
        "-Kt -r1+sl -d1 -d0+sl --disorder-ttl 2"

    /**
     * Добавляет готовый профиль под OpenCode Android. Возвращает false, если
     * какой-то из его доменов уже присутствует в правилах (не перезаписываем
     * пользовательскую настройку).
     */
    fun addOpenCodePreset(rules: MutableList<Rule>): Boolean {
        val hosts = splitHosts(OPENCODE_PRESET_HOSTS)
        if (hosts.isEmpty()) return false
        if (rules.any { rule -> rule.hosts.any { it in hosts } }) return false
        rules.add(Rule(hosts, OPENCODE_PRESET_COMMAND))
        return true
    }

    private val HOST_REGEX = Regex("^[a-z0-9.-]+$")

    fun load(context: Context): MutableList<Rule> {
        val raw = context.getPreferences().getString(PREF_RULES, "[]").orEmpty()
        val result = mutableListOf<Rule>()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return result
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val hosts = splitHosts(obj.optString("hosts"))
            val command = obj.optString("command").trim()
            if (hosts.isNotEmpty() && command.isNotEmpty()) {
                result.add(Rule(hosts, command))
            }
        }
        return result
    }

    fun save(context: Context, rules: List<Rule>) {
        val array = JSONArray()
        rules.forEach { rule ->
            array.put(
                JSONObject()
                    .put("hosts", rule.hosts.joinToString(" "))
                    .put("command", rule.command.trim())
            )
        }
        context.getPreferences().edit(commit = true) {
            putString(PREF_RULES, array.toString())
        }
    }

    fun isEnabled(context: Context): Boolean =
        context.getPreferences().getBoolean(PREF_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getPreferences().edit(commit = true) { putBoolean(PREF_ENABLED, enabled) }
    }

    /** Разбирает ввод пользователя в список доменов; невалидные токены отбрасываются. */
    fun splitHosts(raw: String): List<String> {
        return raw.split(Regex("[,\\s;]+"))
            .map { it.trim().lowercase().trimStart('.') }
            .filter { it.isNotEmpty() && it.length <= 253 && HOST_REGEX.matches(it) }
            .distinct()
    }

    /** Возвращает текст ошибки для команды профиля или null, если она допустима. */
    fun validateCommand(command: String): String? {
        val tokens = shellSplit(command.trim())
        if (tokens.isEmpty()) return "empty"
        if (tokens.any { it == "--auto" || it.startsWith("--auto=") || it == "-A" || it.startsWith("-A") }) {
            return "group_marker"
        }
        return null
    }

    /**
     * Собирает итоговую команду ciadpi: включённые профили идут первыми
     * группами с `-H`, затем `-A n` и исходная основная стратегия.
     */
    fun composeCommand(context: Context, baseCommand: String): String {
        if (!isEnabled(context)) return baseCommand
        val rules = load(context).filter {
            it.hosts.isNotEmpty() && it.command.isNotBlank() && validateCommand(it.command) == null
        }
        if (rules.isEmpty()) return baseCommand
        val builder = StringBuilder()
        rules.forEach { rule ->
            val hosts = rule.hosts.joinToString(" ")
            builder.append("-H \":").append(hosts).append("\" ")
                .append(rule.command.trim())
                .append(" -A n ")
        }
        builder.append(baseCommand.trim())
        return builder.toString()
    }

    fun summary(context: Context): String {
        val rules = load(context)
        if (rules.isEmpty()) return context.getString(R.string.host_profiles_state_empty)
        if (!isEnabled(context)) {
            return context.getString(R.string.host_profiles_state_off, rules.size)
        }
        val hosts = rules.flatMap { it.hosts }.distinct().joinToString(", ")
        val short = if (hosts.length > 64) hosts.take(61) + "…" else hosts
        return context.getString(R.string.host_profiles_state_on, rules.size, short)
    }
}
