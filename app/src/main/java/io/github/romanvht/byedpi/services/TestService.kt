package io.github.romanvht.byedpi.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.core.DohProvider
import io.github.romanvht.byedpi.core.LocalDohServer
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File

class TestService : Service() {

    companion object {
        private const val TAG = "TestService"
        private const val CHANNEL = "Proxy test"
        private const val RESULTS_FILE = "proxy_test_results.json"
        private const val NOTIFICATION_ID = 4
        private const val PREF_AUTO_APPLY = "byedpi_proxytest_autoapply"
        private const val AUTO_TARGETS_ASSET = "auto_targets.sites"
        private const val EXTRA_STRATEGIES_ASSET = "proxytest_strategies_extra.list"
        private const val LEGACY_STRATEGIES_ASSET = "proxytest_strategies_legacy.list"
        private const val ZAPRET2_STRATEGIES_ASSET = "zapret2_strategies.list"
        private const val LARGE_STREAM_URL =
            "https://mirror.yandex.ru/debian/ls-lR.gz"
        private const val HISTORY_CANDIDATES = 8
        private const val QUICK_HISTORY_CANDIDATES = 3
        private const val QUICK_MAX_CANDIDATES = 4
        private const val HISTORY_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000L
        private val mutableState = MutableStateFlow(TestState())
        private val resultsLock = Any()
        val state: StateFlow<TestState> = mutableState.asStateFlow()
        val isRunning: Boolean
            get() = state.value.isRunning

        @Volatile
        private var singleRunRequested = false

        @Volatile
        private var quickRunRequested = false


        /**
         * @param auto автоподбор с применением лучшей стратегии.
         * @param quick быстрый авто-режим: сначала проверить сохранённые для этой
         *        сети стратегии и текущую; при сильном результате не гонять весь
         *        список, иначе автоматически продолжить полный перебор.
         */
        fun start(
            context: Context,
            auto: Boolean = false,
            single: Boolean = false,
            quick: Boolean = false,
        ) {
            if (isRunning) return
            singleRunRequested = single && !auto
            quickRunRequested = quick && auto
            ServiceManager.refresh(context)
            val previous = state.value
            val autoApply = auto || context.getPreferences().getBoolean(PREF_AUTO_APPLY, false)
            mutableState.value = previous.copy(
                runId = previous.runId + 1,
                isRunning = true,
                isStopping = false,
                currentStrategy = 0,
                failed = false,
                wasInterrupted = false,
                notice = null,
                autoApply = autoApply,
                appliedCommand = null,
                quickLimit = 0,
                runStartedAtMs = System.currentTimeMillis(),
            )
            try {
                ContextCompat.startForegroundService(context, Intent(context, TestService::class.java).setAction(START_ACTION))
            } catch (e: Exception) {
                mutableState.value = previous.copy(failed = true)
                Log.e(TAG, "Failed to start proxy tests", e)
            }
        }

        fun stop() {
            if (!isRunning) return
            mutableState.value = state.value.copy(isStopping = true)
        }

        suspend fun awaitStopped() {
            state.first { !it.isRunning }
        }

        suspend fun loadResults(context: Context) {
            val previous = state.value
            if (previous.isLoaded || previous.isRunning) return
            val app = context.applicationContext
            val loaded = withContext(Dispatchers.IO) {
                val results = try {
                    synchronized(resultsLock) {
                        AtomicFile(File(app.filesDir, RESULTS_FILE)).openRead().bufferedReader().use { reader ->
                            val type = object : TypeToken<List<StrategyResult>>() {}.type
                            Gson().fromJson<List<StrategyResult>>(reader, type) ?: emptyList()
                        }
                    }
                } catch (_: Exception) {
                    emptyList()
                }
                previous.copy(
                    isLoaded = true,
                    strategies = results,
                    wasInterrupted = app.getPreferences().getBoolean("is_test_running", false),
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (mutableState.compareAndSet(previous, loaded)) {
                    app.getPreferences().edit { putBoolean("is_test_running", false) }
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val engineMutex = Mutex()
    private var engine: NativeEngine? = null
    private var testJob: Job? = null
    private var lastStartId = 0
    private var destroyed = false
    private var notifiedStrategy = -1
    private var notifiedCompleted = -1
    private var activeVerificationCurrent = 0
    private var activeVerificationTotal = 0
    private var activeTuningCurrent = 0
    private var activeTuningTotal = 0
    private var videoResolveAttempts = 0
    private var videoIdIndex = 0
    private var videoProbeHadValidResponse = false
    private var videoProbeDetail = ""
    @Volatile
    private var discoveredGgcHost: String? = null
    private var ggcDiscoveryAttempts = 0

    /**
     * Заменяет первую пустую строку rr*.googlevideo.com в результатах на
     * реально проверенный видео-хост и засчитывает его только после успешной
     * Range-загрузки. Обычный GET https://rr*.googlevideo.com/ отдаёт не-2xx,
     * поэтому без этого «гугл видео» никогда не появлялись в «Подборе».
     */
    private fun recordVideoSiteResult(
        strategy: StrategyResult,
        videoHost: String,
        ok: Boolean,
        durationMs: Long,
        requestsCount: Int,
    ) {
        val host = videoHost.trim().lowercase().removePrefix("www.")
        if (host.isEmpty()) return
        if (strategy.siteResults.any { it.site.equals(host, ignoreCase = true) && it.successCount > 0 }) return
        var idx = strategy.siteResults.indexOfFirst { it.site.equals(host, ignoreCase = true) }
        if (idx < 0) {
            idx = strategy.siteResults.indexOfFirst {
                val s = it.site.lowercase()
                s.startsWith("rr") && s.endsWith(".googlevideo.com") && it.successCount == 0
            }
        }
        if (idx < 0) {
            idx = strategy.siteResults.indexOfFirst {
                it.site.lowercase().endsWith(".googlevideo.com") && it.successCount == 0
            }
        }
        if (idx < 0) {
            val total = requestsCount.coerceAtLeast(1)
            val success = if (ok) total else 0
            strategy.siteResults.add(
                SiteResult(host, success, total, if (ok) durationMs.coerceAtLeast(1L) else 0L),
            )
            strategy.successCount += success
            return
        }
        val old = strategy.siteResults[idx]
        val total = old.totalCount.coerceAtLeast(requestsCount).coerceAtLeast(1)
        val success = if (ok) total else 0
        val delta = success - old.successCount
        strategy.siteResults[idx] = old.copy(
            site = host,
            successCount = success,
            totalCount = total,
            avgTimeMs = if (ok) durationMs.coerceAtLeast(1L) else 0L,
            ttfbMs = 0L,
        )
        strategy.successCount = (strategy.successCount + delta).coerceAtLeast(0)
    }

    private fun isYouTubeSite(site: String): Boolean {
        val lower = site.lowercase()
        // Только основные YouTube/googlevideo-домены: картинки (ytimg/ggpht)
        // и googleapis могут открываться даже когда само видео не работает.
        return lower.contains("youtube") || lower.contains("googlevideo")
    }

    private fun StrategyResult.youtubeSuccessCount(): Int =
        siteResults.sumOf { if (isYouTubeSite(it.site)) it.successCount else 0 }

    private fun StrategyResult.youtubeFullSites(): Int =
        siteResults.count {
            isYouTubeSite(it.site) && it.totalCount > 0 && it.successCount == it.totalCount
        }

    /**
     * YouTube-приложение не может даже открыть главную/ленту, если не проходит
     * youtubei.googleapis.com (InnerTube API). Видео-проба ходит на
     * www.youtube.com/youtubei/v1/player, поэтому стратегия может успешно
     * скачать googlevideo-поток, но полностью сломать API приложения.
     * Если этот хост тестировался и не прошёл — стратегию нельзя выбирать
     * победителем, пока есть альтернатива.
     */
    private fun StrategyResult.youTubeApiFailed(): Boolean {
        val api = siteResults.firstOrNull {
            it.site.equals("youtubei.googleapis.com", ignoreCase = true)
        } ?: return false
        return api.totalCount > 0 && api.successCount == 0
    }

    private fun StrategyResult.youTubeApiOk(): Boolean =
        siteResults.any {
            it.site.equals("youtubei.googleapis.com", ignoreCase = true) && it.successCount > 0
        }

    private fun StrategyResult.youtubeAvgTimeMs(): Long {
        var sum = 0L
        var count = 0
        for (result in siteResults) {
            if (isYouTubeSite(result.site) && result.successCount > 0 && result.avgTimeMs > 0) {
                sum += result.avgTimeMs * result.successCount
                count += result.successCount
            }
        }
        return if (count > 0) sum / count else 0L
    }

    private val bestStrategyComparator = Comparator<StrategyResult> { a, b ->
        // Главная цель «Подбора» — YouTube, поэтому сначала сравниваем
        // основные YouTube/googlevideo-домены. Общий successCount включает
        // Telegram/Instagram/WhatsApp и не должен позволять стратегии без
        // рабочего YouTube обходить стратегию с рабочим YouTube.
        val byYouTubeSuccess = b.youtubeSuccessCount().compareTo(a.youtubeSuccessCount())
        if (byYouTubeSuccess != 0) return@Comparator byYouTubeSuccess
        val byYouTubeFull = b.youtubeFullSites().compareTo(a.youtubeFullSites())
        if (byYouTubeFull != 0) return@Comparator byYouTubeFull
        val bySuccess = b.successCount.compareTo(a.successCount)
        if (bySuccess != 0) return@Comparator bySuccess
        val aFull = a.siteResults.count { it.totalCount > 0 && it.successCount == it.totalCount }
        val bFull = b.siteResults.count { it.totalCount > 0 && it.successCount == it.totalCount }
        val byFull = bFull.compareTo(aFull)
        if (byFull != 0) return@Comparator byFull
        // При равных успехах предпочитаем более быструю стратегию:
        // иначе рабочая, но с небольшой прогрузкой терялась на фоне TTFB.
        val bySpeed = b.speedKbps.compareTo(a.speedKbps)
        if (bySpeed != 0) return@Comparator bySpeed
        val aTime = a.avgTimeMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        val bTime = b.avgTimeMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        aTime.compareTo(bTime)
    }

    private val youtubeStrategyComparator = Comparator<StrategyResult> { a, b ->
        val byYouTube = b.youtubeSuccessCount().compareTo(a.youtubeSuccessCount())
        if (byYouTube != 0) return@Comparator byYouTube
        val byYouTubeFull = b.youtubeFullSites().compareTo(a.youtubeFullSites())
        if (byYouTubeFull != 0) return@Comparator byYouTubeFull
        val bySpeed = b.speedKbps.compareTo(a.speedKbps)
        if (bySpeed != 0) return@Comparator bySpeed
        val aTime = a.youtubeAvgTimeMs().takeIf { it > 0 } ?: Long.MAX_VALUE
        val bTime = b.youtubeAvgTimeMs().takeIf { it > 0 } ?: Long.MAX_VALUE
        aTime.compareTo(bTime)
    }

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.title_test)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START_ACTION -> {
                try {
                    startForeground()
                    if (!isRunning) {
                        @Suppress("DEPRECATION")
                        stopForeground(true)
                        stopSelfResult(startId)
                    } else if (testJob == null) {
                        startTesting()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to show proxy test notification", e)
                    if (testJob == null) {
                        mutableState.value = state.value.copy(isRunning = false, isStopping = false, failed = true)
                        stopSelfResult(startId)
                    } else {
                        stop()
                    }
                }
            }
            STOP_ACTION -> {
                stop()
                if (testJob == null) stopSelfResult(startId)
            }
            else -> if (testJob == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (testJob != null) stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun startTesting() {
        val previous = state.value.copy(isRunning = false, isStopping = false)
        testJob = scope.launch(start = CoroutineStart.LAZY) {
            val testingJob = coroutineContext.job
            var settings: TestSettings? = null
            var currentStrategy: StrategyResult? = null
            var prepared = false
            var failed = false
            var autoApplied: String? = null
            var notice: String? = null
            val wasRunning = appStatus.first == AppStatus.Running
            val strategies = mutableListOf<StrategyResult>()
            videoResolveAttempts = 0
            videoIdIndex = 0
            videoProbeHadValidResponse = false
            videoProbeDetail = ""
            discoveredGgcHost = null
            ggcDiscoveryAttempts = 0
            val stopWatcher = launch {
                try {
                    state.first { it.isStopping }
                    testingJob.cancel()
                } finally {
                    stopEngine()
                }
            }

            try {
                if (state.value.isStopping) {
                    throw CancellationException("Proxy test stopped")
                }
                val options = withContext(Dispatchers.IO) { loadSettings() }
                settings = options
                if (options.sites.isEmpty()) {
                    Toast.makeText(this@TestService, R.string.test_settings_domain_empty, Toast.LENGTH_LONG).show()
                    return@launch
                }
                strategies.addAll(options.commands.map { StrategyResult(command = it) })
                val quickLimit = if (options.quick) options.quickCount.coerceIn(0, strategies.size) else 0
                mutableState.value = state.value.copy(quickLimit = quickLimit)
                prepared = true
                getPreferences().edit(commit = true) { putBoolean("is_test_running", true) }
                publish(strategies, 0)
                ServiceManager.waitStop()
                val configurations = withContext(Dispatchers.IO) {
                    options.commands.map { command ->
                        runCatching { testConfiguration(this@TestService, command, options.host, options.port) }
                    }
                }.toMutableList()

                if (options.blockcheck) {
                    val classifier = withContext(Dispatchers.IO) {
                        runCatching { NetworkBlockClassifier.classify(applicationContext) }.getOrNull()
                    }
                    if (classifier != null) {
                        notice = NetworkBlockClassifier.summary(this@TestService, classifier)
                        mutableState.value = state.value.copy(notice = notice)
                    }
                }

                var testedCount = 0
                var quickDecided = false
                var quickAccepted = false
                val totalPlanned = strategies.size
                var strategyIndex = 0
                while (strategyIndex < strategies.size) {
                    ensureActive()
                    val strategy = strategies[strategyIndex]
                    currentStrategy = strategy
                    strategy.totalRequests = options.sites.size * options.requestsCount
                    publish(strategies, strategyIndex + 1)
                    val configuration = configurations[strategyIndex].getOrNull()
                    if (configuration == null || !checkStrategy(strategy, strategies, configuration, options)) {
                        resetStrategyResult(strategy, options)
                    }
                    strategy.isCompleted = true
                    testedCount += 1
                    strategyIndex += 1
                    publish(strategies)
                    saveResults(strategies)
                    stopEngine()
                    currentStrategy = null

                    if (quickLimit > 0 && !quickDecided && testedCount <= quickLimit) {
                        val quickBest = pickBest(strategies)
                        if (quickBest != null && isQuickAcceptable(quickBest)) {
                            quickDecided = true
                            quickAccepted = true
                            while (strategies.size > testedCount) strategies.removeAt(strategies.lastIndex)
                            while (configurations.size > testedCount) configurations.removeAt(configurations.lastIndex)
                            notice = listOfNotNull(
                                notice,
                                getString(R.string.test_quick_accepted, testedCount, totalPlanned),
                            ).joinToString("\n")
                            mutableState.value = state.value.copy(
                                notice = notice,
                                strategies = snapshot(strategies),
                            )
                            publish(strategies, 0)
                            break
                        }
                        if (testedCount == quickLimit && quickLimit < totalPlanned) {
                            quickDecided = true
                            notice = listOfNotNull(
                                notice,
                                getString(R.string.test_quick_fallback),
                            ).joinToString("\n")
                            mutableState.value = state.value.copy(notice = notice)
                            publish(strategies, 0)
                        }
                    }

                    // Ранний выход для провальной стратегии: скорость уже не меряем
                    // (см. checkStrategy), а паузу перед следующей не держим.
                    if (strategy.successCount > 0) delay(options.delaySec * 500L)
                }

                // Blockcheck2-доводка: генерируем варианты вокруг лучшей стратегии
                // и проверяем их тем же полным критерием, не меняя зачёт.
                // В быстром авто-режиме уже есть сильный результат — доводка не нужна.
                if (options.blockcheck && !quickAccepted) {
                    val best = pickBest(strategies)
                    val tunedCommands = if (best != null) {
                        BlockcheckTuner.generate(
                            best.command,
                            strategies.map { it.command } + options.commands,
                            8,
                        )
                    } else {
                        emptyList()
                    }
                    if (tunedCommands.isNotEmpty()) {
                        val tunedStrategies = tunedCommands.map { StrategyResult(command = it) }
                        strategies.addAll(tunedStrategies)
                        val tunedConfigurations = withContext(Dispatchers.IO) {
                            tunedCommands.map { command ->
                                runCatching { testConfiguration(this@TestService, command, options.host, options.port) }
                            }
                        }
                        tunedConfigurations.forEach { configurations.add(it) }
                        activeTuningTotal = tunedStrategies.size
                        for ((order, strategy) in tunedStrategies.withIndex()) {
                            ensureActive()
                            val index = strategies.indexOfFirst { it === strategy }
                            currentStrategy = strategy
                            strategy.totalRequests = options.sites.size * options.requestsCount
                            activeTuningCurrent = order + 1
                            publish(strategies, index + 1)
                            val configuration = configurations.getOrNull(index)?.getOrNull()
                            if (configuration == null || !checkStrategy(strategy, strategies, configuration, options)) {
                                resetStrategyResult(strategy, options)
                            }
                            strategy.isCompleted = true
                            publish(strategies)
                            saveResults(strategies)
                            stopEngine()
                            currentStrategy = null
                            if (strategy.successCount > 0) delay(options.delaySec * 500L)
                        }
                        activeTuningCurrent = 0
                        activeTuningTotal = 0
                        notice = listOfNotNull(
                            notice,
                            getString(R.string.blockcheck_tuned_notice, tunedStrategies.size),
                        ).joinToString("\n")
                        mutableState.value = state.value.copy(
                            notice = notice,
                            tuningCurrent = 0,
                            tuningTotal = 0,
                        )
                    }
                }

                // Второй проход только для лучших: перепроверяем до десяти стратегий
                // с успехами отдельным полным прогоном и заменяем их результат.
                // Берём топ-5 по сайтам/TTFB, топ-3 по замеренной скорости и топ-3
                // по YouTube/googlevideo-сайтам: иначе стратегия, отлично работающая
                // именно с YouTube, но чуть слабее на остальных доменах, могла не
                // попасть на реальную видео-проверку.
                val indexedCompleted = strategies.withIndex()
                    .filter { (index, strategy) ->
                        strategy.isCompleted && strategy.successCount > 0 &&
                            configurations.getOrNull(index)?.getOrNull() != null
                    }
                val topCandidates = buildList {
                    addAll(
                        indexedCompleted
                            .sortedWith { a, b -> bestStrategyComparator.compare(a.value, b.value) }
                            .take(5)
                    )
                    addAll(
                        indexedCompleted
                            .filter { it.value.speedKbps > 0 }
                            .sortedWith(
                                compareByDescending<IndexedValue<StrategyResult>> { it.value.speedKbps }
                                    .thenByDescending { it.value.successCount }
                            )
                            .take(3)
                    )
                    addAll(
                        indexedCompleted
                            .filter { it.value.youtubeSuccessCount() > 0 }
                            .sortedWith { a, b -> youtubeStrategyComparator.compare(a.value, b.value) }
                            .take(3)
                    )
                    addAll(
                        indexedCompleted
                            .filter { it.value.videoOk == true }
                            .sortedWith(
                                compareByDescending<IndexedValue<StrategyResult>> { it.value.videoKbps }
                                    .thenByDescending { it.value.youtubeSuccessCount() }
                            )
                            .take(5)
                    )
                }.distinctBy { it.index }.take(10)
                    .let { if (quickAccepted) emptyList<IndexedValue<StrategyResult>>() else it }
                if (topCandidates.size > 1) {
                    for ((order, indexed) in topCandidates.withIndex()) {
                        ensureActive()
                        val strategy = indexed.value
                        val strategyIndex = indexed.index
                        val configuration = configurations[strategyIndex].getOrNull() ?: continue
                        currentStrategy = strategy
                        resetStrategyResult(strategy, options)
                        strategy.totalRequests = options.sites.size * options.requestsCount
                        strategy.speedKbps = 0
                        strategy.quicOk = null
                        strategy.quicVersionNegotiation = false
                        strategy.quicTimeMs = 0L
                        strategy.videoOk = null
                        strategy.videoKbps = 0L
                        strategy.videoBytes = 0L
                        strategy.streamOk = null
                        strategy.streamKbps = 0L
                        strategy.isCompleted = false
                        activeVerificationCurrent = order + 1
                        activeVerificationTotal = topCandidates.size
                        publish(strategies, strategyIndex + 1)
                        if (!checkStrategy(strategy, strategies, configuration, options, probeVideo = true)) {
                            resetStrategyResult(strategy, options)
                        }
                        strategy.isCompleted = true
                        activeVerificationCurrent = 0
                        activeVerificationTotal = 0
                        publish(strategies, 0)
                        saveResults(strategies)
                        stopEngine()
                        currentStrategy = null
                        if (strategy.successCount > 0) delay(options.delaySec * 500L)
                    }
                    activeVerificationCurrent = 0
                    activeVerificationTotal = 0
                }
                if (videoResolveAttempts > 0 && strategies.none { it.isCompleted && it.videoOk == true }) {
                    val detail = videoProbeDetail.ifBlank { "no_stream_url" }
                    notice = listOfNotNull(
                        notice,
                        getString(R.string.blockcheck_video_unavailable_detail, detail),
                    ).joinToString("\n")
                    mutableState.value = state.value.copy(notice = notice)
                }
                if (options.autoApply) {
                    val best = pickBest(strategies)
                    if (best != null) {
                        autoApplied = best.command
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to run proxy tests", e)
                failed = true
            } finally {
                stopWatcher.cancel()
                withContext(NonCancellable) {
                    mutableState.value = state.value.copy(isStopping = true)
                    settings?.let { options ->
                        currentStrategy?.takeIf { !it.isCompleted }?.let {
                            resetStrategyResult(it, options)
                            it.isCompleted = true
                        }
                    }
                    stopEngine()
                    if (prepared) {
                        var saved = true
                        try {
                            saveResults(strategies)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to save proxy test results", e)
                            failed = true
                            saved = false
                        }
                        if (saved && !failed) {
                            recordHistory(strategies, settings)
                        }
                        getPreferences().edit(commit = true) { putBoolean("is_test_running", false) }
                    }
                    testJob = null
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    stopSelfResult(lastStartId)
                    mutableState.value = if (prepared) TestState(
                        runId = previous.runId,
                        isLoaded = true,
                        strategies = snapshot(strategies),
                        failed = failed,
                        autoApply = previous.autoApply,
                        appliedCommand = autoApplied,
                        notice = notice,
                    ) else previous.copy(failed = failed, appliedCommand = autoApplied, notice = notice)
                    autoApplied?.let { command ->
                        applyBestStrategy(command, wasRunning)
                        if (!destroyed) {
                            Toast.makeText(applicationContext, getString(R.string.test_auto_applied, command), Toast.LENGTH_LONG).show()
                        }
                    }
                    // Автоматическому «Подбору» не о чем молчать: если ни одна
                    // стратегия не прошла, возвращаем ранее рабочую, чтобы DPI
                    // не остался выключенным после неудачного сканирования.
                    if (autoApplied == null && wasRunning && previous.autoApply) {
                        runCatching {
                            val mode = getPreferences().mode()
                            if (mode != Mode.VPN || VpnService.prepare(this@TestService) == null) {
                                ServiceManager.restart(this@TestService, mode)
                            }
                        }.onFailure { Log.e(TAG, "Failed to restore DPI after auto test", it) }
                    }
                }
            }
        }
        testJob?.start()
    }

    private val historyRankingComparator = Comparator<StrategyResult> { a, b ->
        fun rankBool(x: Boolean, y: Boolean): Int = when {
            x == y -> 0
            x -> -1
            else -> 1
        }
        rankBool(
            a.videoOk == true && !a.youTubeApiFailed(),
            b.videoOk == true && !b.youTubeApiFailed(),
        ).let { if (it != 0) return@Comparator it }
        rankBool(a.youTubeApiOk(), b.youTubeApiOk()).let { if (it != 0) return@Comparator it }
        b.videoKbps.compareTo(a.videoKbps).let { if (it != 0) return@Comparator it }
        b.streamKbps.compareTo(a.streamKbps).let { if (it != 0) return@Comparator it }
        b.youtubeSuccessCount().compareTo(a.youtubeSuccessCount()).let { if (it != 0) return@Comparator it }
        bestStrategyComparator.compare(a, b)
    }

    private fun historyScore(strategy: StrategyResult): Int {
        var score = strategy.successPercentage
        if (strategy.videoOk == true) score += 50
        if (strategy.streamOk == true) score += 20
        if (strategy.speedKbps > 0) score += minOf(15L, strategy.speedKbps / 100L).toInt()
        if (strategy.videoKbps > 0) score += minOf(15L, strategy.videoKbps / 50L).toInt()
        if (strategy.youTubeApiOk()) score += 10
        return score
    }

    private fun recordHistory(strategies: List<StrategyResult>, settings: TestSettings?) {
        runCatching {
            val completed = strategies.filter {
                it.isCompleted && it.totalRequests > 0 && it.successCount > 0 && it.command.isNotBlank()
            }
            if (completed.isEmpty()) return
            val best = pickBest(strategies)
            val ranked = buildList {
                if (best != null) add(best)
                addAll(completed.filter { it !== best }.sortedWith(historyRankingComparator))
            }.distinctBy { it.command.trim() }.take(HISTORY_CANDIDATES)
            if (ranked.isEmpty()) return
            val now = System.currentTimeMillis()
            val network = NetworkProfileUtils.activeType(applicationContext)
            val sites = settings?.sites?.size ?: 0
            val entries = ranked.mapIndexed { index, strategy ->
                TestHistoryEntry(
                    timeMs = now,
                    network = network,
                    sites = sites,
                    command = strategy.command,
                    success = strategy.successCount,
                    total = strategy.totalRequests,
                    rank = index + 1,
                    score = historyScore(strategy),
                    videoOk = strategy.videoOk,
                    videoKbps = strategy.videoKbps,
                    speedKbps = strategy.speedKbps,
                    quicOk = strategy.quicOk,
                    quicVersionNegotiation = strategy.quicVersionNegotiation,
                    youtubeSuccess = strategy.youtubeSuccessCount(),
                )
            }
            TestHistoryStore.addAll(applicationContext, entries)
        }
    }

    private fun pickBest(strategies: List<StrategyResult>): StrategyResult? {
        val completed = strategies.filter { it.isCompleted && it.totalRequests > 0 && it.successCount > 0 }
        if (completed.isEmpty()) return null
        // Топ-10 прошли реальную Range-загрузку видео с googlevideo. Если есть
        // рабочие по видео — выбираем самый быстрый из них, иначе откатываемся
        // к прежнему ранжированию по сайтам/скорости.
        // Стратегии, провалившие youtubei.googleapis.com (API приложения
        // YouTube), отбрасываем: без него лента/шортсы не откроются, даже если
        // видео-проба через www.youtube.com прошла.
        val videoOk = completed.filter { it.videoOk == true && !it.youTubeApiFailed() }
        if (videoOk.isNotEmpty()) {
            // Наша видео-проба всегда идёт по TCP (HttpURLConnection). Стратегии
            // с включённым QUIC могут выиграть пробу по TCP-кандидату, но в
            // реальном VPN приложение YouTube уйдёт в QUIC и его TCP-API
            // (youtubei.googleapis.com) может рассыпаться по -W-таймауту.
            // Поэтому при наличии видео-рабочих TCP-стратегий (--drop-quic)
            // выбираем самую быструю именно среди них, а QUIC-варианты
            // оставляем только как запасной выбор.
            val tcpFocused = videoOk.filter { it.command.contains("--drop-quic") }
            val pool = tcpFocused.ifEmpty { videoOk }
            return pool.sortedWith(
                compareByDescending<StrategyResult> { it.youTubeApiOk() }
                    .thenByDescending { it.videoKbps }
                    .thenByDescending { it.youtubeFullSites() }
                    .thenByDescending { it.youtubeSuccessCount() }
                    .thenByDescending { it.successCount }
                    .thenByDescending { strategy ->
                        strategy.siteResults.count { it.totalCount > 0 && it.successCount == it.totalCount }
                    }
                    .thenBy { strategy -> strategy.avgTimeMs.takeIf { it > 0 } ?: Long.MAX_VALUE }
            ).firstOrNull()
        }
        // Если видео-поток проверить не удалось (URL не выдались/побились),
        // используем замер крупного потока, но только для стратегий, которые
        // реально проходят основные YouTube/googlevideo-домены и чья видео-
        // проверка осталась неопределённой (videoOk == null). Иначе быстрая
        // загрузка с Яндекс-зеркала могла выбрать стратегию, провалившую
        // YouTube, или стратегию с уже подтверждённым videoOk=false.
        val streamOk = completed.filter {
            it.streamOk == true && it.videoOk == null &&
                it.youtubeSuccessCount() > 0 && !it.youTubeApiFailed()
        }
        if (streamOk.isNotEmpty()) {
            // Даже при недоступной видео-проверке сначала требуем максимум
            // успехов по основным YouTube/googlevideo-доменам и только внутри
            // этого уровня сравниваем скорость Яндекс-зеркала.
            return streamOk.sortedWith(
                compareByDescending<StrategyResult> { it.youtubeSuccessCount() }
                    .thenByDescending { it.youtubeFullSites() }
                    .thenByDescending { it.streamKbps }
                    .thenByDescending { it.successCount }
                    .thenByDescending { strategy ->
                        strategy.siteResults.count { it.totalCount > 0 && it.successCount == it.totalCount }
                    }
                    .thenBy { strategy -> strategy.avgTimeMs.takeIf { it > 0 } ?: Long.MAX_VALUE }
            ).firstOrNull()
        }
        // Подтверждённый провал видео (videoOk=false) не должен выигрывать
        // у стратегий, для которых видео-проверка осталась неопределённой.
        val notFailedVideo = completed.filter { it.videoOk != false && !it.youTubeApiFailed() }
            .ifEmpty { completed.filter { it.videoOk != false } }
            .ifEmpty { completed }
        // Запасной выбор: не выбрасываем стратегии с speedKbps=0 (миниатюра
        // могла не успеть/не скачаться), а сравниваем по YouTube, успехам,
        // полноте сайтов, скорости и только потом по TTFB.
        return notFailedVideo
            .sortedWith(bestStrategyComparator)
            .firstOrNull()
    }

    /**
     * Достаточно ли хорош результат быстрой группы, чтобы не проверять остальные
     * стратегии. Требуем подтверждённое видео (или потоковый тест, если видео-URL
     * не разрешился), высокий процент успешных сайтов и работающий InnerTube API.
     */
    private fun isQuickAcceptable(strategy: StrategyResult): Boolean {
        if (strategy.command.isBlank() || strategy.successCount <= 0 || strategy.totalRequests <= 0) return false
        if (strategy.youTubeApiFailed()) return false
        if (strategy.successPercentage < 80) return false
        if (strategy.videoOk == true) return true
        if (strategy.videoOk == false) return false
        return strategy.streamOk == true
    }

    private suspend fun applyBestStrategy(command: String, wasRunning: Boolean) {
        try {
            NetworkProfileUtils.saveCurrentCommand(this@TestService, command)
            withContext(Dispatchers.IO) { HistoryUtils(this@TestService).addCommand(command) }
            val mode = getPreferences().mode()
            if (wasRunning && (mode != Mode.VPN || VpnService.prepare(this@TestService) == null)) {
                ServiceManager.restart(this@TestService, mode)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply auto-selected strategy", e)
        }
    }

    private fun testHostMapFile(): File = File(filesDir, "proxytest-hostmap.txt")

    private fun extractSiteHost(value: String): String {
        val s = value.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("http://") || s.startsWith("https://")) {
            return runCatching { java.net.URL(s).host }.getOrNull()?.lowercase().orEmpty()
        }
        return s.substringBefore('/').substringBefore('?').substringBefore(':')
            .trim().trimEnd('.').lowercase()
    }

    /**
     * Заполняет --host-map адресами из Google DoH, полученными через сам
     * проверяемый SOCKS-прокси, но raw HTTP/1.1-клиентом LocalDohServer (как
     * в VPN-режиме). Java HttpsURLConnection через SOCKS зависал после
     * TLS-рукопожатия dns.google, карта оставалась пустой, и ciadpi снова
     * резолвил googlevideo через системный DNS (64.233.x / чужие адреса).
     */
    private suspend fun prepareHostMap(doh: LocalDohServer?, sites: List<String>) {
        if (doh == null) {
            withContext(Dispatchers.IO) { runCatching { testHostMapFile().writeText("") } }
            return
        }
        val file = testHostMapFile()
        val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        val hosts = (sites.map(::extractSiteHost) + "redirector.googlevideo.com")
            .filter { it.isNotEmpty() && !ipv4.matches(it) }
            .distinct()
        val preflight = withContext(Dispatchers.IO) {
            runCatching { doh.resolveIpv4("www.youtube.com") }.getOrDefault(emptyList())
        }
        if (preflight.isEmpty()) {
            Log.w(TAG, "Host map preflight failed: no DoH answer through proxy")
            withContext(Dispatchers.IO) { runCatching { file.writeText("") } }
            return
        }
        val resolved = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        resolved["www.youtube.com"] = preflight
        coroutineScope {
            val sem = Semaphore(8)
            hosts.filter { it != "www.youtube.com" }.map { h ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val ips = runCatching { doh.resolveIpv4(h) }.getOrDefault(emptyList())
                        if (ips.isNotEmpty()) resolved[h] = ips
                    }
                }
            }.awaitAll()
        }
        val text = buildString {
            for ((h, ips) in resolved.entries.sortedBy { it.key }) {
                for (ip in ips) append(h).append(' ').append(ip).append('\n')
            }
        }
        Log.d(TAG, "Host map prepared: ${resolved.size}/${hosts.size + 1} hosts")
        withContext(Dispatchers.IO) { runCatching { file.writeText(text) } }
    }

    private fun appendVideoDetail(part: String) {
        val cur = videoProbeDetail.trim()
        val add = part.trim()
        if (add.isEmpty() || cur.contains(add)) return
        videoProbeDetail = (if (cur.isEmpty()) add else "$cur; $add").take(420)
    }

    private suspend fun ensureHostMapped(hostname: String, doh: LocalDohServer?) {
        val h = hostname.trim().lowercase()
        if (h.isEmpty() || doh == null) return
        val v4 = withContext(Dispatchers.IO) {
            runCatching { doh.resolveIpv4(h) }.getOrDefault(emptyList())
        }
        if (v4.isEmpty()) return
        withContext(Dispatchers.IO) {
            runCatching {
                testHostMapFile().appendText(v4.joinToString("") { "$h $it\n" })
            }
        }
    }

    private data class VideoProbeOutcome(
        val passed: VideoSpeedProbe.StreamResult?,
        val passedHost: String,
        val failed: VideoSpeedProbe.StreamResult?,
        val failedHost: String,
    )

    /**
     * Реальная проверка видео через googlevideo с перебором нескольких роликов
     * и GGC-хостов внутри ОДНОЙ стратегии. У разных форматов/роликов YouTube
     * отдаёт разные хосты (например, rr5---sn-2oi5h5-* может не отвечать у
     * провайдера, а rr2---sn-i5h7lner.googlevideo.com качает мегабайты).
     * Раньше брали только первые 2 формата и меняли ролик лишь между
     * проверками стратегий — из-за этого при одном мёртвом хосте «Подбор»
     * скатывался к Яндекс-зеркалу и выбирал стратегию, не качающую видео.
     */
    private suspend fun probeVideoForStrategy(
        host: String,
        port: Int,
        doh: LocalDohServer?,
        probeVideo: Boolean,
    ): VideoProbeOutcome {
        val ids = YouTubeMediaProbe.videoIdCount().coerceAtLeast(1)
        // На перепроверке (probeVideo=true) перебираем до 3 роликов и несколько
        // хостов; в первом проходе достаточно одного ролика для отбора топ-10.
        val maxVideoIds = if (probeVideo) minOf(ids, 3) else 1
        val totalBudgetMs = if (probeVideo) 28_000L else 12_000L
        val startedNs = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000L
        var passed: VideoSpeedProbe.StreamResult? = null
        var passedHost = ""
        var failed: VideoSpeedProbe.StreamResult? = null
        var failedHost = ""
        var round = 0
        while (round < maxVideoIds && passed == null && elapsedMs() < totalBudgetMs) {
            if (totalBudgetMs - elapsedMs() < 3_500L) break
            round++
            videoResolveAttempts++
            // www.youtube.com резолвим через Google DoH, как в VPN,
            // чтобы InnerTube-запрос шёл на рабочий IP, а не на 64.233.x.
            ensureHostMapped("www.youtube.com", doh)
            val currentVideoIndex = videoIdIndex
            val resolved = runCatching {
                YouTubeMediaProbe.resolveStreamUrls(
                    host,
                    port,
                    videoIdIndex = currentVideoIndex,
                )
            }.getOrNull()
            // Следующий ролик (в этой же проверке или в следующей стратегии)
            // начинается со следующего videoId.
            videoIdIndex = (currentVideoIndex + 1) % ids
            if (resolved == null) {
                Log.w(TAG, "Video probe: resolve exception for videoIdIndex=$currentVideoIndex")
                appendVideoDetail("resolve_exception")
                continue
            }
            if (resolved.detail.isNotBlank()) appendVideoDetail(resolved.detail)
            if (resolved.urls.isEmpty()) {
                Log.w(TAG, "Video probe: no URLs for videoIdIndex=$currentVideoIndex [${resolved.detail}]")
                continue
            }
            Log.d(
                TAG,
                "Video probe: resolved ${resolved.urls.size} URL(s) for videoIdIndex=$currentVideoIndex [${resolved.detail}]",
            )
            // Внутри одного ответа несколько ссылок нередко ведут на один и тот
            // же GGC-хост (raw + range=... и разные качества). Если хост не
            // ответил/завис до ответа, не тратим ещё 5 секунд на его копии —
            // переходим к другому хосту, а затем к другому ролику.
            val exhaustedHosts = HashSet<String>()
            for (candidate in resolved.urls) {
                if (elapsedMs() >= totalBudgetMs) break
                // Хост конкретного GGC-потока (rr*.googlevideo.com) резолвим
                // через Google DoH проверяемой стратегии.
                val candidateHost = runCatching { java.net.URL(candidate.url).host }
                    .getOrNull().orEmpty()
                if (candidateHost.isNotEmpty() && candidateHost in exhaustedHosts) continue
                ensureHostMapped(candidateHost, doh)
                val remainingForStream = (totalBudgetMs - elapsedMs()).coerceAtMost(12_000L)
                if (remainingForStream < 2_000L) break
                val video = runCatching {
                    VideoSpeedProbe.measureStream(
                        host,
                        port,
                        candidate.url,
                        userAgent = candidate.userAgent,
                        timeoutMs = minOf(6_000L, remainingForStream).toInt(),
                        budgetMs = remainingForStream,
                        minOkBytes = 128 * 1024,
                        minOkKbps = 24L,
                    )
                }.getOrNull()
                if (video == null || (video.httpCode == 0 && video.bytes == 0L)) {
                    // Сетевая ошибка/таймаут, а не ответ CDN: нельзя
                    // помечать стратегию videoOk=false, иначе пропадает
                    // запасная проверка и реально рабочая стратегия
                    // выглядит проваленной.
                    appendVideoDetail("CDN network error")
                    if (candidateHost.isNotEmpty()) exhaustedHosts.add(candidateHost)
                    continue
                }
                if (video.httpCode !in 200..299 || video.bytes <= 0L) {
                    Log.w(
                        TAG,
                        "Video probe: URL rejected HTTP ${video.httpCode} bytes=${video.bytes}, trying next",
                    )
                    appendVideoDetail("CDN HTTP ${video.httpCode}")
                    // Для raw-ссылки могли не сработать Range/клиент — пробуем
                    // следующий вариант (в т.ч. ranged на том же хосте).
                    continue
                }
                videoProbeHadValidResponse = true
                Log.d(
                    TAG,
                    "Video probe: code=${video.httpCode} bytes=${video.bytes} " +
                        "kbps=${video.kbps} ok=${video.ok} host=$candidateHost",
                )
                if (video.ok) {
                    passed = video
                    passedHost = candidateHost
                    break
                }
                // Валидный ответ есть, но порог не пройден: пробуем
                // следующий CDN-хост/ролик, а не валим стратегию сразу.
                if (failed == null || video.bytes > failed!!.bytes) {
                    failed = video
                    failedHost = candidateHost
                }
                // Остальные варианты того же хоста вряд ли будут быстрее —
                // экономим время на перебор других хостов/роликов.
                if (candidateHost.isNotEmpty()) exhaustedHosts.add(candidateHost)
            }
        }
        return VideoProbeOutcome(passed, passedHost, failed, failedHost)
    }

    /**
     * Берёт текущий GGC-узел через redirector.googlevideo.com/report_mapping
     * (как DreddZapretTV), резолвит его хост через проверяемую стратегию и
     * добавляет в список проверяемых сайтов. Иначе «Подбор» тестирует только
     * статический набор googlevideo-хостов, а Shorts/видео идут на другие sn-*.
     */
    private suspend fun resolveDynamicGgcHost(
        host: String,
        port: Int,
        doh: LocalDohServer?,
        settings: TestSettings,
    ): String? {
        val hasVideoTargets = settings.sites.any { raw ->
            val h = extractSiteHost(raw)
            h.contains("youtube") || h.contains("googlevideo")
        }
        if (!hasVideoTargets) return null
        val target = discoveredGgcHost ?: run {
            if (ggcDiscoveryAttempts >= 6) return null
            ggcDiscoveryAttempts++
            val found = runCatching { GgcNodeProbe.discover(host, port, timeoutMs = 3000) }.getOrNull()
            if (!found.isNullOrBlank()) discoveredGgcHost = found
            found
        }
        if (target.isNullOrBlank()) return null
        ensureHostMapped("redirector.googlevideo.com", doh)
        ensureHostMapped(target, doh)
        return target
    }

    private suspend fun checkStrategy(
        strategy: StrategyResult,
        strategies: List<StrategyResult>,
        configuration: Configuration,
        settings: TestSettings,
        probeVideo: Boolean = false,
    ): Boolean {
        return try {
            val current = startEngine(configuration)
            val host = when (configuration.host) {
                "0.0.0.0" -> "127.0.0.1"
                "::", "[::]" -> "::1"
                else -> configuration.host
            }
            val doh = runCatching {
                LocalDohServer(
                    socksHost = host,
                    socksPort = configuration.port,
                    provider = DohProvider.GOOGLE,
                    connectTimeoutMs = 1800,
                    readTimeoutMs = 3000,
                    filterAaaa = true,
                    useSocksProxy = true,
                ).also { it.start() }
            }.getOrNull()
            try {
            prepareHostMap(doh, settings.sites)
            return supervisorScope {
                val engineExit = async { current.awaitExit() }
                val check = async {
                    delay(settings.delaySec * 500L)
                    val dynamicGgcHost = resolveDynamicGgcHost(host, configuration.port, doh, settings)
                    val checkSites = if (dynamicGgcHost != null &&
                        settings.sites.none { extractSiteHost(it).equals(dynamicGgcHost, ignoreCase = true) }
                    ) {
                        settings.sites + dynamicGgcHost
                    } else {
                        settings.sites
                    }
                    withContext(Dispatchers.Main.immediate) {
                        strategy.totalRequests = checkSites.size * settings.requestsCount
                    }
                    val siteResults = SiteCheckUtils(host, configuration.port).checkSitesAsync(
                        sites = checkSites,
                        requestsCount = settings.requestsCount,
                        requestTimeout = settings.requestTimeout,
                        concurrentRequests = settings.requestLimit,
                        fullLog = true,
                        onSiteChecked = { site, successCount, countRequests, avgTimeMs, avgTtfbMs ->
                            withContext(Dispatchers.Main.immediate) {
                                strategy.currentProgress += countRequests
                                strategy.successCount += successCount
                                strategy.siteResults.add(
                                    SiteResult(
                                        site,
                                        successCount,
                                        countRequests,
                                        avgTimeMs,
                                        ttfbMs = avgTtfbMs,
                                    )
                                )
                                publish(strategies)
                            }
                        }
                    )
                    // Для стратегии без единого успеха скорость и QUIC не нужны
                    // (и не влияют на выбор): экономим трафик и время «Подбора».
                    // Для успешной — скорость и QUIC-проба идут параллельно.
                    if (siteResults.sumOf { it.second } > 0) {
                        coroutineScope {
                            val speedDeferred = async {
                                VideoSpeedProbe.measure(host, configuration.port)
                            }
                            val quicDeferred = async {
                                QuicProbe.probeViaSocks(
                                    applicationContext,
                                    host,
                                    configuration.port,
                                    timeoutMs = 1800,
                                )
                            }
                            val speedKbps = speedDeferred.await()
                            val quic = quicDeferred.await()
                            withContext(Dispatchers.Main.immediate) {
                                strategy.speedKbps = speedKbps
                                strategy.quicOk = quic.ok
                                strategy.quicVersionNegotiation = quic.versionNegotiation
                                strategy.quicTimeMs = quic.latencyMs
                                publish(strategies)
                            }
                        }
                        // Реальная видео-проверка идёт уже на первом проходе: иначе
                        // топ-10 для перепроверки выбирался по фронтендам, а
                        // стратегия с рабочим googlevideo могла туда не попасть.
                        // На перепроверке перебираем несколько роликов и GGC-хостов
                        // внутри одной стратегии, чтобы мёртвый CDN-хост не приводил
                        // к выбору стратегии только по Яндекс-зеркалу.
                        val videoOutcome = probeVideoForStrategy(
                            host,
                            configuration.port,
                            doh,
                            probeVideo,
                        )
                        val checkedVideo = videoOutcome.passed ?: videoOutcome.failed
                        if (checkedVideo != null) {
                            val videoOk = videoOutcome.passed != null
                            val videoHost = if (videoOk) videoOutcome.passedHost else videoOutcome.failedHost
                            withContext(Dispatchers.Main.immediate) {
                                strategy.videoOk = videoOk
                                strategy.videoKbps = checkedVideo.kbps
                                strategy.videoBytes = checkedVideo.bytes
                                recordVideoSiteResult(
                                    strategy,
                                    videoHost,
                                    videoOk,
                                    checkedVideo.durationMs,
                                    settings.requestsCount,
                                )
                                publish(strategies)
                            }
                        }

                        // Запасной надёжный замер крупного потока (Яндекс-зеркало):
                        // только на перепроверке и только если видео-проверка осталась
                        // неопределённой (videoOk == null). При подтверждённом видео
                        // или подтверждённом провале он не нужен и не должен влиять
                        // на выбор (см. pickBest).
                        if (probeVideo && strategy.videoOk == null) {
                            val stream = runCatching {
                                VideoSpeedProbe.measureStream(
                                    host,
                                    configuration.port,
                                    LARGE_STREAM_URL,
                                    maxBytes = 512 * 1024,
                                    timeoutMs = 6000,
                                    minOkBytes = 128 * 1024,
                                    minOkKbps = 24L,
                                )
                            }.getOrNull()
                            if (stream != null && stream.httpCode in setOf(400, 401, 403, 404, 410, 416)) {
                                Log.w(TAG, "Stream probe: test endpoint rejected HTTP ${stream.httpCode}")
                            }
                            if (stream != null) {
                                Log.d(
                                    TAG,
                                    "Stream probe: code=${stream.httpCode} bytes=${stream.bytes} " +
                                        "kbps=${stream.kbps} ok=${stream.ok}",
                                )
                                withContext(Dispatchers.Main.immediate) {
                                    strategy.streamOk = stream.ok
                                    strategy.streamKbps = stream.kbps
                                    publish(strategies)
                                }
                            }
                        }
                    }
                    true
                }
                try {
                    select {
                        engineExit.onAwait { false }
                        check.onAwait { it }
                    }
                } finally {
                    engineExit.cancel()
                    check.cancel()
                }
            }
            } finally {
                runCatching { doh?.stop() }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (state.value.isStopping) throw CancellationException("Proxy test stopped")
            Log.e(TAG, "Proxy test engine failed", e)
            Toast.makeText(this, getString(R.string.failed_to_start, Sender.Proxy.name), Toast.LENGTH_SHORT).show()
            false
        }
    }

    private suspend fun startEngine(configuration: Configuration): NativeEngine {
        if (state.value.isStopping) throw CancellationException("Proxy test stopped")
        val current = NativeEngine(applicationContext, Mode.Proxy, foreground = false)
        engine = current
        current.start(configuration)
        return current
    }

    private suspend fun stopEngine() = withContext(NonCancellable) {
        engineMutex.withLock {
            val current = engine ?: return@withLock
            var stopFailed = false
            while (true) {
                try {
                    current.stop()
                    engine = null
                    break
                } catch (e: Exception) {
                    if (!stopFailed) Log.e(TAG, "Failed to stop proxy test engine", e)
                    stopFailed = true
                    delay(500)
                }
            }
        }
    }

    private fun loadSettings(): TestSettings {
        val prefs = getPreferences()
        val userCommands = prefs.getBoolean("byedpi_proxytest_usercommands", false)
        val sniValue = prefs.getStringNotNull("byedpi_proxytest_sni", "google.com")
        val single = singleRunRequested.also { singleRunRequested = false }
        fun readAssetText(name: String): String = runCatching {
            assets.open(name).bufferedReader().use { it.readText() }
        }.getOrDefault("")
        val currentCommand = runCatching { prefs.getCmdArgs().trim() }.getOrDefault("")
        fun normalizeCommand(raw: String): String =
            raw.trim().replace("{sni}", "\"${sniValue}\"")
        val network = NetworkProfileUtils.activeType(applicationContext)
        val now = System.currentTimeMillis()
        val failedCommands: Set<String> = runCatching {
            StrategyAutopilot.recentlyFailedCommands(applicationContext, network)
        }.getOrDefault(emptySet())
        val historyEntries: List<TestHistoryEntry> = if (single) emptyList() else runCatching {
            TestHistoryStore.load(applicationContext)
        }.getOrDefault(emptyList())
        val networkHistory = historyEntries
            .asSequence()
            .filter { it.command.isNotBlank() }
            .filter {
                val type = if (it.network.trim().equals("mobile", ignoreCase = true)) "mobile" else "wifi"
                type == network
            }
            .filter { now - it.timeMs <= HISTORY_MAX_AGE_MS }
            .sortedWith(
                compareByDescending<TestHistoryEntry> { it.timeMs }
                    .thenBy { if (it.rank > 0) it.rank else Int.MAX_VALUE }
            )
            .map { normalizeCommand(it.command) }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val currentNormalized = normalizeCommand(currentCommand)
        val autoApply = state.value.autoApply
        val quickEligible = quickRunRequested && autoApply && !single
        val quickCandidates = if (quickEligible) {
            buildList {
                addAll(networkHistory.filter { it !in failedCommands }.take(QUICK_HISTORY_CANDIDATES))
                if (currentNormalized.isNotEmpty() &&
                    currentNormalized !in failedCommands &&
                    none { it == currentNormalized }
                ) {
                    add(currentNormalized)
                }
            }.take(QUICK_MAX_CANDIDATES)
        } else {
            emptyList()
        }
        val commands = if (single) {
            listOf(currentNormalized).filter { it.isNotEmpty() }
        } else {
            val content = if (userCommands) {
                prefs.getStringNotNull("byedpi_proxytest_commands", "")
            } else {
                // Наборы выбираются галочками в настройках «Подбора»:
                // Zapret2, Основной, Резерв (любая комбинация).
                val selectedPacks = StrategyPacks.selected(prefs)
                val parts = StrategyPacks.assetNames(selectedPacks).map(::readAssetText)
                parts.joinToString("\n").ifBlank {
                    readAssetText("proxytest_strategies.list")
                }
            }
            // Лучшие стратегии прошлых «Подборов» для этой сети и текущая
            // команда проверяются первыми. Отдельно идут закреплённые/недавние
            // команды из истории, затем — наборы стратегий.
            val historyCommands = runCatching {
                val history = HistoryUtils(this@TestService)
                (history.getPinnedHistory() + history.getHistory())
                    .map { it.text.trim() }
                    .filter { it.isNotEmpty() && it != currentCommand }
                    .distinct()
            }.getOrDefault(emptyList()).take(4)
            val retained = (networkHistory.take(6) + historyCommands.map(::normalizeCommand) + currentNormalized)
                .filter { it.isNotEmpty() }
                .distinct()
            val ordered = (retained + content.lines().map(::normalizeCommand))
                .filter { it.isNotEmpty() }
                .distinct()
            val (fresh, failed) = ordered.partition { it !in failedCommands }
            val full = fresh + failed
            if (quickCandidates.isNotEmpty()) {
                (quickCandidates + full.filterNot { it in quickCandidates }).distinct()
            } else {
                full
            }
        }
        val quickCount = if (quickEligible && quickCandidates.isNotEmpty()) {
            minOf(quickCandidates.size, commands.size)
        } else {
            0
        }
        val host = prefs.getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
        val port = prefs.getIntStringNotNull("byedpi_proxy_port", 1080)
        val delaySec = prefs.getIntStringNotNull("byedpi_proxytest_delay", 2).coerceAtLeast(0)
        val requestsCount = prefs.getIntStringNotNull("byedpi_proxytest_requests", 3).coerceAtLeast(1)
        val requestTimeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        val requestLimit = prefs.getIntStringNotNull("byedpi_proxytest_limit", 20).coerceAtLeast(1)
        DomainListUtils.syncLists(this)
        val sites = if (autoApply) {
            assets.open(AUTO_TARGETS_ASSET).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }
        } else {
            DomainListUtils.getActiveDomains(this).toList()
        }
        val blockcheck = if (single) false else prefs.getBoolean("byedpi_proxytest_blockcheck", true)
        return TestSettings(
            sites, commands, host, port,
            delaySec, requestsCount, requestTimeout, requestLimit, autoApply,
            blockcheck = blockcheck,
            quick = quickCount > 0,
            quickCount = quickCount,
        )
    }

    private fun resetStrategyResult(strategy: StrategyResult, settings: TestSettings) {
        strategy.successCount = 0
        strategy.currentProgress = 0
        strategy.speedKbps = 0
        strategy.quicOk = null
        strategy.quicVersionNegotiation = false
        strategy.quicTimeMs = 0L
        strategy.videoOk = null
        strategy.videoKbps = 0L
        strategy.videoBytes = 0L
        strategy.streamOk = null
        strategy.streamKbps = 0L
        strategy.siteResults.clear()
    }

    private fun snapshot(strategies: List<StrategyResult>): List<StrategyResult> =
        strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) }

    private suspend fun saveResults(strategies: List<StrategyResult>) {
        val results = snapshot(strategies)
        withContext(Dispatchers.IO) {
            synchronized(resultsLock) {
                val file = AtomicFile(File(filesDir, RESULTS_FILE))
                val output = file.startWrite()
                try {
                    output.write(gson.toJson(results).toByteArray(Charsets.UTF_8))
                    file.finishWrite(output)
                } catch (e: Exception) {
                    file.failWrite(output)
                    throw e
                }
            }
        }
    }

    private fun publish(strategies: List<StrategyResult>, currentStrategy: Int = state.value.currentStrategy) {
        mutableState.value = state.value.copy(
            isLoaded = true,
            strategies = snapshot(strategies),
            currentStrategy = currentStrategy,
            verificationCurrent = activeVerificationCurrent,
            verificationTotal = activeVerificationTotal,
            tuningCurrent = activeTuningCurrent,
            tuningTotal = activeTuningTotal,
        )
        val completed = strategies.count { it.isCompleted }
        if (!destroyed && (notifiedStrategy != currentStrategy || notifiedCompleted != completed)) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
            notifiedStrategy = currentStrategy
            notifiedCompleted = completed
        }
    }

    private fun notification(): Notification {
        val value = state.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.title_test))
            .setContentText(
                when {
                    value.tuningTotal > 0 ->
                        getString(R.string.test_tuning, value.tuningCurrent, value.tuningTotal)
                    value.verificationTotal > 0 ->
                        getString(R.string.test_verifying, value.verificationCurrent, value.verificationTotal)
                    else -> getString(R.string.test_process, value.currentStrategy, value.strategies.size)
                }
            )
            .setProgress(
                when {
                    value.tuningTotal > 0 -> value.tuningTotal
                    value.verificationTotal > 0 -> value.verificationTotal
                    else -> value.strategies.size
                },
                when {
                    value.tuningTotal > 0 -> value.tuningCurrent - 1
                    value.verificationTotal > 0 -> value.verificationCurrent - 1
                    else -> value.strategies.count { it.isCompleted }
                },
                value.currentStrategy == 0 && value.verificationTotal == 0 && value.tuningTotal == 0,
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, TestActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.test_stop), PendingIntent.getService(this, 0,
                Intent(this, TestService::class.java).setAction(STOP_ACTION), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private fun startForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        notifiedStrategy = state.value.currentStrategy
        notifiedCompleted = state.value.strategies.count { it.isCompleted }
    }
}
