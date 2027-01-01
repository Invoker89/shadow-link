package io.github.romanvht.byedpi.data

data class TestState(
    val runId: Long = 0,
    val isLoaded: Boolean = false,
    val isRunning: Boolean = false,
    val isStopping: Boolean = false,
    val currentStrategy: Int = 0,
    val strategies: List<StrategyResult> = emptyList(),
    val failed: Boolean = false,
    val wasInterrupted: Boolean = false,
    val autoApply: Boolean = false,
    val appliedCommand: String? = null,
    /** Строка-пояснение к текущему/последнему прогону (например, про IP-блок). */
    val notice: String? = null,
    /** Перепроверка лучших стратегий: текущий номер (1..total), 0 = не идёт. */
    val verificationCurrent: Int = 0,
    val verificationTotal: Int = 0,
    /** Блок доводки Blockcheck2: текущая (1..total), 0 = не идёт. */
    val tuningCurrent: Int = 0,
    val tuningTotal: Int = 0,
    /** Размер быстрой группы команд в текущем запуске (0 — обычный режим). */
    val quickLimit: Int = 0,
    /** Время старта запуска (System.currentTimeMillis) для оценки оставшегося времени. */
    val runStartedAtMs: Long = 0L,
)
