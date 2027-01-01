package io.github.romanvht.byedpi.utility

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * Профили по доменам (hostlist-профили) для DPI-режима.
 *
 * Каждый профиль — отдельная группа ciadpi с хостлистом `-H ":host1 host2"`:
 * для совпавшего SNI/Host применяется команда профиля, для остальных —
 * основная стратегия. Группы собираются в порядке списка (первое совпадение
 * выигрывает), поэтому профиль должен задавать ровно одну группу без `-A`.
 */
object HostProfiles {
    data class Rule(val hosts: List<String>, val command: String)

    /**
     * Пресет сервиса. Хосты хранятся строкой и разбираются при добавлении,
     * чтобы порядок инициализации объекта не зависел от [HOST_REGEX].
     */
    data class Preset(
        val id: String,
        val titleRes: Int,
        val hostsText: String,
        val command: String,
    ) {
        val hosts: List<String> get() = splitHosts(hostsText)
    }

    const val PREF_ENABLED = "host_profiles_enabled"
    const val PREF_RULES = "host_profiles_json"

    const val EXPORT_FORMAT = "shadow-link-host-profiles"
    const val EXPORT_VERSION = 1

    /** Домены OpenCode Mobile / Rune / OpenTunnel (эмпирически собранный обход). */
    const val OPENCODE_PRESET_HOSTS = "opentunnel.xyz opencode.ai rune.ai iroh.link"

    /**
     * Команда обхода для профиля OpenCode Android: split/disorder без fake-пакета.
     * Fake TLS с TTL 6 приводит к срыву TLS-рукопожатия до OpenTunnel (168.220.93.252)
     * и возврату на подменённый адрес.
     */
    const val OPENCODE_PRESET_COMMAND =
        "-Kt -r1+sl -d1 -d0+sl --disorder-ttl 2"

    private val HOST_REGEX = Regex("^[a-z0-9.-]+$")

    private val OPENCODE_PRESET = Preset(
        id = "opencode",
        titleRes = R.string.host_profile_preset_opencode,
        hostsText = OPENCODE_PRESET_HOSTS,
        command = OPENCODE_PRESET_COMMAND,
    )

    /**
     * Готовые наборы доменов и стартовые команды для популярных сервисов.
     * Команду можно изменить в профиле после добавления; пресет — отправная
     * точка, а не гарантия обхода для конкретного оператора.
     */
    val PRESETS: List<Preset> = listOf(
        OPENCODE_PRESET,
        Preset(
            id = "chatgpt",
            titleRes = R.string.host_profile_preset_chatgpt,
            hostsText = "chatgpt.com chat.openai.com api.openai.com auth.openai.com " +
                "cdn.oaistatic.com oaistatic.com oaiusercontent.com",
            command = "-Kt -d1 -s3+s",
        ),
        Preset(
            id = "claude",
            titleRes = R.string.host_profile_preset_claude,
            hostsText = "claude.ai anthropic.com api.anthropic.com console.anthropic.com " +
                "cdn.anthropic.com",
            command = "-Kt -r1+sl -d1 -s3+s",
        ),
        Preset(
            id = "discord",
            titleRes = R.string.host_profile_preset_discord,
            hostsText = "discord.com discord.gg discordapp.com discordcdn.com " +
                "discord.media discordapp.net",
            command = "-Kt -o1 -r1+sl -s0+sl -d0+sl",
        ),
        Preset(
            id = "youtube",
            titleRes = R.string.host_profile_preset_youtube,
            hostsText = "youtube.com youtu.be youtube-nocookie.com googlevideo.com " +
                "youtubei.googleapis.com ytimg.com ggpht.com",
            command = "-Kt -d1 -d2+sd -d2+sl -d-3+se --disorder-ttl 2",
        ),
        Preset(
            id = "telegram",
            titleRes = R.string.host_profile_preset_telegram,
            hostsText = "telegram.org t.me telegram.me web.telegram.org api.telegram.org " +
                "cdn-telegram.org telegram-cdn.org telesco.pe",
            command = "-Kt -r1+sl -s0+sl -d0+sl",
        ),
    )

    /**
     * Добавляет профиль OpenCode Android. Возвращает false, если хотя бы один
     * его домен уже занят другим профилем.
     */
    fun addOpenCodePreset(rules: MutableList<Rule>): Boolean = addPreset(rules, OPENCODE_PRESET)

    /** Добавляет пресет сервиса, если ни один его домен не занят. */
    fun addPreset(rules: MutableList<Rule>, preset: Preset): Boolean {
        val hosts = preset.hosts
        if (hosts.isEmpty()) return false
        if (rules.any { rule -> rule.hosts.any { it in hosts } }) return false
        rules.add(Rule(hosts, preset.command))
        return true
    }

    fun load(context: Context): MutableList<Rule> {
        val raw = context.getPreferences().getString(PREF_RULES, "[]").orEmpty()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return mutableListOf()
        return parseRules(array, requireValidCommand = false)
    }

    fun save(context: Context, rules: List<Rule>) {
        val array = rulesToJson(rules)
        context.getPreferences().edit(commit = true) {
            putString(PREF_RULES, array.toString())
        }
    }

    private fun rulesToJson(rules: List<Rule>): JSONArray {
        val array = JSONArray()
        rules.forEach { rule ->
            array.put(
                JSONObject()
                    .put("hosts", rule.hosts.joinToString(" "))
                    .put("command", rule.command.trim())
            )
        }
        return array
    }

    /**
     * JSON для экспорта/бэкапа. Поддерживает и обычный массив правил
     * (как в [PREF_RULES]), и объект с обёрткой `format/version/enabled/rules`.
     */
    fun exportJson(rules: List<Rule>, enabled: Boolean): String {
        return JSONObject()
            .put("format", EXPORT_FORMAT)
            .put("version", EXPORT_VERSION)
            .put("enabled", enabled)
            .put("rules", rulesToJson(rules))
            .toString(2)
    }

    /**
     * Разбирает импортированный JSON: либо массив правил, либо объект с полем
     * `rules`. Некорректные домены и команды с `-A`/`--auto` молча отбрасываются,
     * чтобы один битый профиль не ломал весь импорт.
     */
    fun parseImport(raw: String): List<Rule> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = runCatching {
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("rules")
        }.getOrNull() ?: return emptyList()
        return parseRules(array, requireValidCommand = true).distinctBy { rule ->
            rule.hosts.sorted().joinToString(",") + "|" + rule.command
        }
    }

    private fun parseRules(array: JSONArray, requireValidCommand: Boolean): MutableList<Rule> {
        val result = mutableListOf<Rule>()
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val hosts = when (val rawHosts = obj.opt("hosts")) {
                is JSONArray -> (0 until rawHosts.length()).flatMap { i ->
                    splitHosts(rawHosts.optString(i))
                }.distinct()
                else -> splitHosts(obj.optString("hosts"))
            }
            val command = obj.optString("command").trim()
            if (hosts.isEmpty() || command.isEmpty()) continue
            if (requireValidCommand && validateCommand(command) != null) continue
            result.add(Rule(hosts, command))
        }
        return result
    }

    fun isEnabled(context: Context): Boolean =
        context.getPreferences().getBoolean(PREF_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getPreferences().edit(commit = true) { putBoolean(PREF_ENABLED, enabled) }
    }

    /** Разбирает домены из строки; домены, не прошедшие проверку, отбрасываются. */
    fun splitHosts(raw: String): List<String> {
        return raw.split(Regex("[,\\s;]+"))
            .map { it.trim().lowercase().trimStart('.') }
            .filter { it.isNotEmpty() && it.length <= 253 && HOST_REGEX.matches(it) }
            .distinct()
    }

    /** Возвращает текст ошибки для команды профиля или null, если она корректна. */
    fun validateCommand(command: String): String? {
        val tokens = shellSplit(command.trim())
        if (tokens.isEmpty()) return "empty"
        if (tokens.any { it == "--auto" || it.startsWith("--auto=") || it == "-A" || it.startsWith("-A") }) {
            return "group_marker"
        }
        return null
    }

    /**
     * Собирает итоговую команду ciadpi: сначала профили (`-H`), затем
     * `-A n` и основная стратегия.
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
