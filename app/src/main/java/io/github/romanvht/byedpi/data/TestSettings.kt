package io.github.romanvht.byedpi.data

data class TestSettings(
    val sites: List<String>,
    val commands: List<String>,
    val host: String,
    val port: Int,
    val delaySec: Int,
    val requestsCount: Int,
    val requestTimeout: Long,
    val requestLimit: Int,
    val autoApply: Boolean = false,
    /** Сайты, недоступные напрямую (IP-блок); в подсчёт не входят. */
    val blockedSites: List<String> = emptyList(),
    /** Blockcheck2-режим: классификация сети + доводка лучшей стратегии. */
    val blockcheck: Boolean = false,
    /** Быстрый авто-режим: сначала проверить только сохранённые/текущую стратегии. */
    val quick: Boolean = false,
    /** Сколько первых команд в [commands] относятся к быстрой проверке. */
    val quickCount: Int = 0,
)
