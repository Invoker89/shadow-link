package io.github.romanvht.byedpi.services

import android.app.Application
import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.TestHistoryEntry
import io.github.romanvht.byedpi.data.TestHistoryStore
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.ShadowLinkMode
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getCmdEnable
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getProxyIpAndPort
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.DateFormat
import java.util.Date

private data class AutopilotFailedEntry(
    val network: String,
    val command: String,
    val expiresAt: Long,
)

/**
 * Автопилот DPI-стратегий (Shadow NET).
 *
 * Пока ByeDPI работает, раз в [PROBE_INTERVAL_MS] проверяет доступность
 * YouTube через локальный SOCKS-порт движка. Два подряд отказа — повод
 * переключиться на следующую стратегию из истории «Подбора» для текущей сети.
 * Если запасных стратегий нет (или все недавно падали), по настройке
 * [PREF_AUTO_PODBOR] запускает автоматический «Подбор».
 *
 * Объект живёт в основном процессе рядом с [ServiceManager] и [TestService]:
 * ему нужны актуальные prefs и статус DPI. При смене сети (Wi-Fi ↔ мобильная)
 * автопилот сбрасывает счётчик отказов и, если включён
 * [PREF_AUTO_PODBOR_NETWORK], планирует авто-«Подбор» после стабилизации сети.
 */
object StrategyAutopilot {
    private const val TAG = "StrategyAutopilot"

    const val PREF_ENABLED = "autopilot_enabled"
    const val PREF_AUTO_PODBOR = "autopilot_auto_podbor"
    const val PREF_AUTO_PODBOR_NETWORK = "auto_podbor_on_network_change"

    private const val PREF_FAILED = "autopilot_failed_commands"
    private const val PREF_LAST_EVENT = "autopilot_last_event"
    private const val PREF_LAST_EVENT_MS = "autopilot_last_event_ms"
    private const val PREF_LAST_AUTO_PODBOR_MS = "autopilot_last_podbor_ms"
    private const val PREF_LAST_NETWORK_TYPE = "autopilot_last_network_type"
    private const val PREF_LAST_COMMAND = "autopilot_last_command"

    private const val PROBE_INTERVAL_MS = 45_000L
    private const val STARTUP_GRACE_MS = 15_000L
    private const val NETWORK_GRACE_MS = 12_000L
    private const val RECOVERY_COOLDOWN_MS = 30_000L
    private const val FAILURE_THRESHOLD = 2
    private const val AUTO_PODBOR_COOLDOWN_MS = 30L * 60_000L
    private const val AUTO_PODBOR_NETWORK_COOLDOWN_MS = 10L * 60_000L
    private const val NETWORK_PODBOR_DELAY_MS = 10_000L
    private const val FAILED_COMMAND_TTL_MS = 30L * 60_000L
    private const val HISTORY_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000L

    // Лёгкие GET-запросы: проверяем только статус ответа и сразу закрываем
    // соединение, тело страницы не читаем (иначе каждые 45 с уходили бы
    // сотни килобайт HTML).
    private val CANARY_URLS = listOf(
        "https://www.youtube.com/",
        "https://www.youtube.com/favicon.ico",
    )

    private const val EVENT_HEALTHY = "healthy"
    private const val EVENT_UNHEALTHY = "unhealthy"
    private const val EVENT_SWITCHED = "switched"
    private const val EVENT_NO_CANDIDATES = "no_candidates"
    private const val EVENT_PODBOR_STARTED = "podbor_started"
    private const val EVENT_NO_PERMISSION = "no_permission"
    private const val EVENT_DISABLED = "disabled"
    private const val EVENT_NETWORK_SKIPPED = "network_skipped"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()

    private var appContext: Context? = null
    private var loopJob: Job? = null
    private var networkPodborJob: Job? = null
    private var failures = 0
    private var nextProbeAtMs = 0L
    private var recoveryInFlight = false
    private var lastEventKey: String? = null

    /**
     * Application.onCreate выполняется во всех процессах приложения, включая
     * `:native`. Автопилот и [ServiceManager.refresh] должны работать только в
     * основном процессе: иначе `:native` создаёт второй клиент к собственному
     * сервису, перехватывает ответы движка и ломает запуск DPI.
     */
    private fun isMainProcess(context: Context): Boolean {
        val expected = context.packageName
        val actual = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                java.io.File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ')
            }
        }.getOrNull()?.trim()
        return actual == expected
    }

    /** Вызывается из [io.github.romanvht.byedpi.ShadowLinkApp.onCreate]. */
    fun attach(context: Context) {
        if (!isMainProcess(context)) return
        val app = context.applicationContext
        appContext = app
        ensureLoop()
        runCatching { ServiceManager.refresh(app) }
    }

    fun onDpiStateChanged(context: Context, running: Boolean) {
        if (!isMainProcess(context)) return
        appContext = context.applicationContext
        if (!running) {
            failures = 0
            nextProbeAtMs = 0L
            return
        }
        failures = 0
        nextProbeAtMs = SystemClock.elapsedRealtime() + STARTUP_GRACE_MS
        ensureLoop()
    }

    fun onSettingsChanged(context: Context) {
        if (!isMainProcess(context)) return
        val app = context.applicationContext
        appContext = app
        failures = 0
        val prefs = app.getPreferences()
        if (!prefs.getBoolean(PREF_ENABLED, true)) {
            networkPodborJob?.cancel()
            setLastEvent(app, EVENT_DISABLED)
        } else {
            nextProbeAtMs = SystemClock.elapsedRealtime() + STARTUP_GRACE_MS
        }
        ensureLoop()
    }

    /**
     * Сеть только что поднялась/сменилась. Сравниваем тип (Wi-Fi/мобильная):
     * повторные onAvailable от VPN-переподключения одного и того же типа не
     * должны запускать новый «Подбор».
     */
    fun onNetworkChanged(context: Context) {
        if (!isMainProcess(context)) return
        val app = context.applicationContext
        appContext = app
        failures = 0
        nextProbeAtMs = SystemClock.elapsedRealtime() + NETWORK_GRACE_MS
        val prefs = app.getPreferences()
        val type = normalizeNetwork(NetworkProfileUtils.currentType(app))
        val previous = prefs.getString(PREF_LAST_NETWORK_TYPE, null)
        prefs.edit().putString(PREF_LAST_NETWORK_TYPE, type).apply()
        if (previous == null || previous == type) return
        if (!prefs.getBoolean(PREF_ENABLED, true)) return
        if (!prefs.getBoolean(PREF_AUTO_PODBOR_NETWORK, false)) return
        scheduleNetworkPodbor(app, type)
        ensureLoop()
    }

    private fun scheduleNetworkPodbor(app: Context, network: String) {
        networkPodborJob?.cancel()
        networkPodborJob = scope.launch {
            delay(NETWORK_PODBOR_DELAY_MS)
            val context = appContext ?: return@launch
            val prefs = context.getPreferences()
            if (!prefs.getBoolean(PREF_ENABLED, true)) return@launch
            if (!prefs.getBoolean(PREF_AUTO_PODBOR_NETWORK, false)) return@launch
            if (ShadowLinkMode.isTunnel(context)) return@launch
            if (TestService.isRunning) return@launch
            if (appStatus.first != AppStatus.Running) {
                setLastEvent(context, EVENT_NETWORK_SKIPPED)
                return@launch
            }
            maybeStartAutoPodbor(
                context = context,
                reason = "network:$network",
                throttleMs = AUTO_PODBOR_NETWORK_COOLDOWN_MS,
            )
        }
    }

    private fun ensureLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch { monitorLoop() }
    }

    private suspend fun monitorLoop() {
        while (scope.isActive) {
            delay(1_000L)
            val app = appContext ?: continue
            val prefs = app.getPreferences()
            val enabled = prefs.getBoolean(PREF_ENABLED, true)
            val dpiRunning = appStatus.first == AppStatus.Running &&
                !ShadowLinkMode.isTunnel(app) &&
                !TestService.isRunning &&
                prefs.getCmdEnable()
            if (!enabled || !dpiRunning) {
                failures = 0
                continue
            }
            if (recoveryInFlight) continue
            val now = SystemClock.elapsedRealtime()
            if (now < nextProbeAtMs) continue
            nextProbeAtMs = now + PROBE_INTERVAL_MS
            val endpoint = localEndpoint(app) ?: continue
            val healthy = runCatching { checkCanary(endpoint.first, endpoint.second) }
                .onFailure { Log.w(TAG, "Canary probe failed", it) }
                .getOrDefault(false)
            if (healthy) {
                failures = 0
                setLastEvent(app, EVENT_HEALTHY)
                continue
            }
            failures += 1
            setLastEvent(app, EVENT_UNHEALTHY)
            if (failures < FAILURE_THRESHOLD) continue
            failures = 0
            recoveryInFlight = true
            try {
                recover(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Autopilot recovery failed", e)
            } finally {
                recoveryInFlight = false
                nextProbeAtMs = SystemClock.elapsedRealtime() + RECOVERY_COOLDOWN_MS
            }
        }
    }

    private suspend fun checkCanary(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        CANARY_URLS.any { url -> probeCanaryUrl(host, port, url) }
    }

    private fun probeCanaryUrl(host: String, port: Int, url: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
            connection = (URL(url).openConnection(proxy) as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 6_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Connection", "close")
                setRequestProperty("Range", "bytes=0-1023")
            }
            connection.responseCode in 200..299
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun localEndpoint(context: Context): Pair<String, Int>? {
        val (rawHost, rawPort) = context.getPreferences().getProxyIpAndPort()
        val host = when (rawHost.trim()) {
            "0.0.0.0" -> "127.0.0.1"
            "::", "[::]" -> "::1"
            else -> rawHost.trim()
        }
        val port = rawPort.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isBlank()) return null
        return host to port
    }

    private suspend fun recover(app: Context) {
        val prefs = app.getPreferences()
        val mode = prefs.mode()
        if (mode == Mode.VPN && VpnService.prepare(app) != null) {
            setLastEvent(app, EVENT_NO_PERMISSION)
            return
        }
        val current = prefs.getCmdArgs().trim()
        val network = NetworkProfileUtils.activeType(app)
        markFailed(app, network, current)
        val candidate = findNextCandidate(app, network, current)
        if (candidate != null) {
            applyCandidate(app, candidate)
            prefs.edit().putString(PREF_LAST_COMMAND, candidate).apply()
            setLastEvent(app, EVENT_SWITCHED)
            Log.i(TAG, "Switching to backup strategy after canary failures on $network")
            return
        }
        if (!prefs.getBoolean(PREF_AUTO_PODBOR, true)) {
            setLastEvent(app, EVENT_NO_CANDIDATES)
            return
        }
        if (!maybeStartAutoPodbor(app, "autopilot", AUTO_PODBOR_COOLDOWN_MS)) {
            setLastEvent(app, EVENT_NO_CANDIDATES)
        }
    }

    private fun findNextCandidate(
        context: Context,
        network: String,
        current: String,
    ): String? {
        val now = System.currentTimeMillis()
        val failed = loadFailed(context)
        val currentTrim = current.trim()
        return TestHistoryStore.load(context)
            .asSequence()
            .filter { it.command.isNotBlank() }
            .filter { normalizeNetwork(it.network) == network }
            .filter { now - it.timeMs <= HISTORY_MAX_AGE_MS }
            .sortedWith(
                compareByDescending<TestHistoryEntry> { it.timeMs }
                    .thenBy { if (it.rank > 0) it.rank else Int.MAX_VALUE }
            )
            .map { it.command.trim() }
            .distinct()
            .filter { it != currentTrim }
            .filter { command ->
                failed.none { entry ->
                    entry.network == network &&
                        entry.command == command &&
                        entry.expiresAt > now
                }
            }
            .firstOrNull()
    }

    private suspend fun applyCandidate(app: Context, command: String) {
        NetworkProfileUtils.saveCurrentCommand(app, command)
        withContext(Dispatchers.IO) {
            runCatching { HistoryUtils(app).addCommand(command) }
        }
        val mode = app.getPreferences().mode()
        if (mode != Mode.VPN || VpnService.prepare(app) == null) {
            ServiceManager.restart(app, mode)
        }
    }

    private fun maybeStartAutoPodbor(
        context: Context,
        reason: String,
        throttleMs: Long,
    ): Boolean {
        if (TestService.isRunning) return false
        val prefs = context.getPreferences()
        if (ShadowLinkMode.isTunnel(context)) return false
        if (appStatus.first != AppStatus.Running) return false
        val mode = prefs.mode()
        if (mode == Mode.VPN && VpnService.prepare(context) != null) return false
        val now = System.currentTimeMillis()
        val last = prefs.getLong(PREF_LAST_AUTO_PODBOR_MS, 0L)
        if (now - last in 0 until throttleMs) return false
        prefs.edit().putLong(PREF_LAST_AUTO_PODBOR_MS, now).apply()
        setLastEvent(context, EVENT_PODBOR_STARTED)
        Log.i(TAG, "Starting automatic Podbor ($reason)")
        TestService.start(context, auto = true, quick = true)
        return true
    }

    /**
     * Команды, недавно провалившиеся на этой сети (например, после срабатывания
     * автопилота). «Подбор» проверяет их в конце, а быстрый режим пропускает.
     */
    fun recentlyFailedCommands(
        context: Context,
        network: String = NetworkProfileUtils.activeType(context),
    ): Set<String> {
        val normalized = normalizeNetwork(network)
        val now = System.currentTimeMillis()
        return loadFailed(context)
            .asSequence()
            .filter { it.expiresAt > now && normalizeNetwork(it.network) == normalized }
            .map { it.command.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun loadFailed(context: Context): List<AutopilotFailedEntry> {
        val raw = context.getPreferences().getString(PREF_FAILED, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<AutopilotFailedEntry>>() {}.type
            gson.fromJson<List<AutopilotFailedEntry>>(raw, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun markFailed(context: Context, network: String, command: String) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return
        val now = System.currentTimeMillis()
        val kept = loadFailed(context)
            .filter { it.expiresAt > now }
            .filterNot { it.network == network && it.command == trimmed }
            .toMutableList()
        kept.add(
            AutopilotFailedEntry(
                network = network,
                command = trimmed,
                expiresAt = now + FAILED_COMMAND_TTL_MS,
            ),
        )
        context.getPreferences().edit()
            .putString(PREF_FAILED, gson.toJson(kept.takeLast(60)))
            .apply()
    }

    private fun setLastEvent(context: Context, event: String) {
        if (lastEventKey == event) return
        lastEventKey = event
        context.getPreferences().edit()
            .putString(PREF_LAST_EVENT, event)
            .putLong(PREF_LAST_EVENT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun normalizeNetwork(value: String): String =
        if (value.trim().equals("mobile", ignoreCase = true)) "mobile" else "wifi"

    fun summary(context: Context): String {
        val prefs = context.getPreferences()
        if (!prefs.getBoolean(PREF_ENABLED, true)) {
            return context.getString(R.string.autopilot_status_disabled)
        }
        val last = prefs.getString(PREF_LAST_EVENT, null) ?: return context.getString(R.string.autopilot_status_waiting)
        val at = prefs.getLong(PREF_LAST_EVENT_MS, 0L)
        val command = prefs.getString(PREF_LAST_COMMAND, "").orEmpty().trim()
        val eventText = when (last) {
            EVENT_HEALTHY -> context.getString(R.string.autopilot_status_healthy)
            EVENT_UNHEALTHY -> context.getString(R.string.autopilot_status_unhealthy)
            EVENT_SWITCHED -> context.getString(
                R.string.autopilot_status_switched,
                if (command.length > 48) command.take(48) + "…" else command,
            )
            EVENT_NO_CANDIDATES -> context.getString(R.string.autopilot_status_no_candidates)
            EVENT_PODBOR_STARTED -> context.getString(R.string.autopilot_status_podbor)
            EVENT_NO_PERMISSION -> context.getString(R.string.autopilot_status_no_permission)
            EVENT_DISABLED -> context.getString(R.string.autopilot_status_disabled)
            EVENT_NETWORK_SKIPPED -> context.getString(R.string.autopilot_status_network_skipped)
            else -> context.getString(R.string.autopilot_status_waiting)
        }
        if (at <= 0L) return eventText
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
        return context.getString(R.string.autopilot_status_with_time, eventText, time)
    }
}
