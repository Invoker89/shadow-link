package com.shadow.linknet

/**
 * Правила списка импортированных профилей — чистая логика без Android.
 *
 * Здесь три решения, которые должны быть одинаковы везде: когда замер устарел,
 * в каком порядке показывать профили по задержке и какие профили исключены из
 * выбора. Всё остальное (кэш, сеть, экран) живёт рядом и опирается на эти функции.
 */
object ImportedProfileRules {

    /** Кэш замера старше этого возраста перемеряется при открытии списка. */
    const val STALE_AFTER_MS = 60L * 60L * 1000L

    /** Срок одного замера; по истечении профиль помечается как не ответивший. */
    const val PROBE_TIMEOUT_MS = 3000L

    /** Сколько замеров идёт одновременно. */
    const val MAX_PARALLEL_PROBES = 8

    /** Минимальный интервал между пересортировками списка во время замеров. */
    const val SORT_INTERVAL_MS = 1000L

    /** Замер сделан, узел не ответил вовсе. */
    const val TIMED_OUT = -1

    /**
     * Замер для этого профиля не делается: UDP-узел по IP-адресу, DNS-время здесь не
     * означает задержку до узла. Показывается как «—», как и отсутствие замера.
     */
    const val NOT_MEASURABLE = -2

    /** Сколько последних замеров профиля помним для оценки стабильности. */
    const val SAMPLE_WINDOW = 8

    /** Штраф к оценке за один таймаут в окне: недоступный узел хуже просто медленного. */
    const val TIMEOUT_PENALTY_MS = 150L

    /** Сводка по окну замеров профиля: средняя, лучшая и разброс. */
    data class PingStats(
        val successes: Int,
        val total: Int,
        val avgMs: Int,
        val bestMs: Int,
        val jitterMs: Int,
    ) {
        val successRate: Double get() = if (total <= 0) 0.0 else successes.toDouble() / total
    }

    /**
     * Добавляет результат замера в окно истории профиля. Неизмеримые профили
     * (UDP по IP) не засоряют окно, таймауты сохраняются как неудачные замеры.
     */
    fun appendSample(samples: List<Int>, pingMs: Int): List<Int> {
        if (pingMs == NOT_MEASURABLE) return samples
        val out = ArrayList<Int>(SAMPLE_WINDOW + 1)
        val start = (samples.size + 1 - SAMPLE_WINDOW).coerceAtLeast(0)
        for (i in start until samples.size) {
            val value = samples[i]
            if (value != NOT_MEASURABLE) out += value
        }
        out += pingMs
        return if (out.size > SAMPLE_WINDOW) out.subList(out.size - SAMPLE_WINDOW, out.size) else out
    }

    /**
     * Статистика по последним замерам. Если истории ещё нет (старая запись
     * хранит только последний замер), используется [fallbackPing].
     */
    fun stats(samples: List<Int>, fallbackPing: Int? = null): PingStats? {
        val source = when {
            samples.isNotEmpty() -> samples
            fallbackPing != null -> listOf(fallbackPing)
            else -> emptyList()
        }
        val measured = source.filter { it != NOT_MEASURABLE }
        if (measured.isEmpty()) return null
        val valid = measured.filter { it >= 0 }
        if (valid.isEmpty()) return PingStats(0, measured.size, 0, 0, 0)
        val avg = valid.average()
        val jitter = valid.map { kotlin.math.abs(it - avg) }.average()
        return PingStats(
            successes = valid.size,
            total = measured.size,
            avgMs = avg.toInt(),
            bestMs = valid.min(),
            jitterMs = jitter.toInt(),
        )
    }

    /**
     * Оценка для «умной» сортировки: меньше — лучше. Учитывает среднюю
     * задержку, разброс (стабильность) и долю таймаутов в окне. Профили без
     * валидных замеров и полностью недоступные уходят в конец списка.
     */
    fun smartScore(samples: List<Int>, fallbackPing: Int? = null): Long {
        val s = stats(samples, fallbackPing) ?: return Long.MAX_VALUE
        if (s.successes == 0) return Long.MAX_VALUE - 1
        val fails = s.total - s.successes
        return s.avgMs.toLong() + s.jitterMs + fails * TIMEOUT_PENALTY_MS
    }

    /** Сортировка по «умной» оценке; при равенстве — по последнему замеру. */
    fun <T> sortBySmartLatency(
        items: List<T>,
        samplesOf: (T) -> List<Int>,
        pingOf: (T) -> Int?,
    ): List<T> = items.sortedWith(
        compareBy<T>(
            { smartScore(samplesOf(it), pingOf(it)) },
            { latencyKey(pingOf(it)) },
        )
    )

    /**
     * Нужен ли новый замер. Нет записи, нет времени или время в будущем (часы
     * перевели) — замер нужен. Ровно час — ещё свежо: «старше часа» значит строго больше.
     */
    fun isStale(measuredAt: Long?, now: Long): Boolean {
        if (measuredAt == null || measuredAt <= 0L) return true
        val age = now - measuredAt
        return age < 0L || age > STALE_AFTER_MS
    }

    /**
     * Порядок по задержке: сначала известные от меньшей к большей, затем не ответившие
     * по таймауту, затем без замера. При равной задержке порядок исходного списка
     * сохраняется (sortedBy устойчив), поэтому строки не прыгают без причины.
     */
    fun <T> sortByLatency(items: List<T>, pingOf: (T) -> Int?): List<T> =
        items.sortedBy { item -> latencyKey(pingOf(item)) }

    internal fun latencyKey(ping: Int?): Long = when {
        ping == null || ping == NOT_MEASURABLE -> Long.MAX_VALUE
        ping == TIMED_OUT -> Long.MAX_VALUE - 1
        ping < 0 -> Long.MAX_VALUE
        else -> ping.toLong()
    }

    /**
     * Исключает отключённые профили из любой выборки для подключения.
     *
     * Единственная точка, где отключение применяется: списки, которые читают
     * подключение, перебор и адаптация, пропускают результат через неё. Список для
     * показа (где отключённые видны серыми) её не использует.
     */
    fun <T> withoutDisabled(items: List<T>, idOf: (T) -> String, disabledIds: Set<String>): List<T> =
        if (disabledIds.isEmpty()) items else items.filterNot { idOf(it).trim() in disabledIds }

    /**
     * Число для заголовка списка: до тысячи — как есть, дальше — «1.2к» (одна цифра
     * после точки, не больше 9.9к), от 10к — целые тысячи «12к». [thousandSuffix] —
     * подпись тысяч из каталога: «к» по-русски, «k» по-английски.
     */
    fun formatCount(count: Int, thousandSuffix: String): String {
        if (count < 1000) return count.toString()
        if (count < 10_000) {
            val tenths = count / 100
            val whole = tenths / 10
            val fraction = tenths % 10
            return if (fraction == 0) "$whole$thousandSuffix" else "$whole.$fraction$thousandSuffix"
        }
        return "${(count + 500) / 1000}$thousandSuffix"
    }
}

/**
 * Троттлинг по времени: [delayUntilAllowed] говорит, сколько ждать до следующего
 * запуска, [markRan] фиксирует запуск. Время передаётся снаружи, поэтому тестируется.
 */
class ThrottleGate(private val intervalMs: Long) {
    private var lastRunAt: Long? = null

    /** 0 — можно запускать сейчас; иначе миллисекунды до разрешённого момента. */
    fun delayUntilAllowed(now: Long): Long {
        val last = lastRunAt ?: return 0L
        // Часы могли уйти назад: тогда ждём не больше интервала, а не вечность.
        return (intervalMs - (now - last)).coerceIn(0L, intervalMs)
    }

    fun markRan(now: Long) {
        lastRunAt = now
    }
}
