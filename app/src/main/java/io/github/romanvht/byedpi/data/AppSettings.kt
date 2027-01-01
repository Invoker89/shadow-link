package io.github.romanvht.byedpi.data

data class AppSettings(
    val app: String,
    val version: String,
    val history: List<Command>?,
    val apps: List<String>?,
    val domainLists: List<DomainList>?,
    val settings: Map<String, Any?>?,
    val linknetPrefs: Map<String, Any?>? = null,
    /** Файлы профилей/правил Link NET (exit_region, DNS, VLESS, Proton, WARP, ...). */
    val linknetFiles: Map<String, String>? = null,
    /** История замеров «умных узлов»: окно последних пингов импортированных профилей. */
    val linknetPingPrefs: Map<String, Any?>? = null
)
