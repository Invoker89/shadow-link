package io.github.romanvht.byedpi

import com.shadow.linknet.ImportedProfileRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая логика «умных узлов» импортированных профилей Link NET:
 * окно последних замеров, статистика, оценка стабильности и сортировка.
 *
 * Тесты лежат в `:app`, потому что тестовый набор `:linknet` (`linknet/src/test`)
 * устарел после переименования пакетов и пока не компилируется.
 */
class SmartNodesRulesTest {

    @Test
    fun `окно замеров хранит последние восемь результатов и пропускает неизмеримые`() {
        var samples = emptyList<Int>()
        for (i in 1..12) samples = ImportedProfileRules.appendSample(samples, i * 10)
        assertEquals((50..120 step 10).toList(), samples)
        assertEquals(samples, ImportedProfileRules.appendSample(samples, ImportedProfileRules.NOT_MEASURABLE))
    }

    @Test
    fun `таймаут остаётся в окне как неудачный замер`() {
        val samples = ImportedProfileRules.appendSample(listOf(40, 45), ImportedProfileRules.TIMED_OUT)
        assertEquals(listOf(40, 45, ImportedProfileRules.TIMED_OUT), samples)
        val stats = ImportedProfileRules.stats(samples)!!
        assertEquals(2, stats.successes)
        assertEquals(3, stats.total)
        assertEquals(42, stats.avgMs)
    }

    @Test
    fun `статистика считает среднюю, лучшую и разброс по валидным замерам`() {
        val stats = ImportedProfileRules.stats(listOf(40, 60, ImportedProfileRules.TIMED_OUT))!!
        assertEquals(2, stats.successes)
        assertEquals(3, stats.total)
        assertEquals(50, stats.avgMs)
        assertEquals(40, stats.bestMs)
        assertEquals(10, stats.jitterMs)
        assertEquals(null, ImportedProfileRules.stats(listOf(ImportedProfileRules.NOT_MEASURABLE)))
        val timeoutOnly = ImportedProfileRules.stats(listOf(ImportedProfileRules.TIMED_OUT))!!
        assertEquals(0, timeoutOnly.successes)
        assertEquals(1, timeoutOnly.total)
    }

    @Test
    fun `старая запись без окна оценивается по последнему замеру`() {
        assertEquals(45L, ImportedProfileRules.smartScore(emptyList(), 45))
        assertEquals(Long.MAX_VALUE, ImportedProfileRules.smartScore(emptyList(), null))
        assertEquals(Long.MAX_VALUE - 1, ImportedProfileRules.smartScore(emptyList(), ImportedProfileRules.TIMED_OUT))
    }

    @Test
    fun `умная сортировка предпочитает стабильный узел нестабильному и опускает таймауты`() {
        data class Item(val name: String, val samples: List<Int>, val ping: Int?)
        val items = listOf(
            Item("unmeasured", emptyList(), null),
            Item("timeout", listOf(ImportedProfileRules.TIMED_OUT, ImportedProfileRules.TIMED_OUT), ImportedProfileRules.TIMED_OUT),
            Item("jumpy", listOf(30, 120), 120),
            Item("steady", listOf(60, 62), 62),
            Item("flaky", listOf(40, 40, ImportedProfileRules.TIMED_OUT), ImportedProfileRules.TIMED_OUT),
        )
        val sorted = ImportedProfileRules.sortBySmartLatency(items, { it.samples }, { it.ping }).map { it.name }
        assertEquals(listOf("steady", "jumpy", "flaky", "timeout", "unmeasured"), sorted)
    }

    @Test
    fun `обычная сортировка по задержке по-прежнему ставит известные впереди таймаутов`() {
        val sorted = ImportedProfileRules.sortByLatency(listOf("unmeasured" to null, "slow" to 250, "timeout" to -1, "fast" to 40)) { it.second }
        assertEquals(listOf("fast", "slow", "timeout", "unmeasured"), sorted.map { it.first })
        assertTrue(ImportedProfileRules.isStale(null, 1_000L))
        assertFalse(ImportedProfileRules.isStale(1_000L, 2_000L))
    }
}
