package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.adapters.StrategyResultAdapter
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.data.TestHistoryEntry
import io.github.romanvht.byedpi.data.TestHistoryStore
import io.github.romanvht.byedpi.data.TestState
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.ewenloy.tgws.NativeProxy
import io.github.romanvht.byedpi.ewenloy.tgws.TgWsProxyService
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class TestActivity : BaseActivity() {

    private lateinit var strategiesRecyclerView: RecyclerView
    private lateinit var progressTextView: TextView
    private lateinit var disclaimerTextView: TextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var strategyAdapter: StrategyResultAdapter
    private lateinit var cmdHistoryUtils: HistoryUtils

    private val strategies = mutableListOf<StrategyResult>()
    private var renderedRunId = -1L
    private val isTesting: Boolean get() = TestService.isRunning
    private val prefs by lazy { getPreferences() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        setContentView(R.layout.activity_proxy_test)
        setupToolbar()

        cmdHistoryUtils = HistoryUtils(this)
        strategiesRecyclerView = findViewById(R.id.strategiesRecyclerView)
        startStopButton = findViewById(R.id.startStopButton)
        progressTextView = findViewById(R.id.progressTextView)
        disclaimerTextView = findViewById(R.id.disclaimerTextView)

        strategyAdapter = StrategyResultAdapter(this,
            onApply = { command ->
                addToHistory(command)
            }
        )

        strategiesRecyclerView.layoutManager = LinearLayoutManager(this)
        strategiesRecyclerView.adapter = strategyAdapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TestService.state.collect { state ->
                    renderState(state)
                    if (!state.isLoaded && !state.isRunning) TestService.loadResults(applicationContext)
                }
            }
        }

        startStopButton.setOnClickListener {
            startStopButton.isClickable = false

            if (isTesting) TestService.stop() else TestService.start(this)

            startStopButton.postDelayed({ startStopButton.isClickable = true }, 1000)
        }

        startStopButton.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                startStopButton.strokeWidth = 10
                startStopButton.strokeColor = ColorStateList.valueOf(android.graphics.Color.argb(100, 0, 0, 0))
            } else {
                startStopButton.strokeWidth = 0
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    val intent = Intent(this@TestActivity, MainActivity::class.java)
                    intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    startActivity(intent)
                }
                finish()
            }
        })

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_test, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_copy_log -> {
                copyLog()
                true
            }
            R.id.action_test_current -> {
                if (isTesting) {
                    Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                } else {
                    TestService.start(this, auto = false, single = true)
                }
                true
            }
            R.id.action_test_history -> {
                showHistoryDialog()
                true
            }
            R.id.action_settings -> {
                if (!isTesting) {
                    val intent = Intent(this, TestSettingsActivity::class.java)
                    startActivity(intent)
                } else {
                    Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                }
                true
            }
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun renderState(state: TestState) {
        startStopButton.text = getString(if (state.isRunning) R.string.test_stop else R.string.test_start)
        startStopButton.isEnabled = !state.isStopping
        if (state.isRunning) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val baseProgress = when {
            state.isRunning && state.tuningTotal > 0 ->
                getString(R.string.test_tuning, state.tuningCurrent, state.tuningTotal)
            state.isRunning && state.verificationTotal > 0 ->
                getString(R.string.test_verifying, state.verificationCurrent, state.verificationTotal)
            state.isRunning && state.currentStrategy > 0 &&
                state.quickLimit > 0 && state.currentStrategy <= state.quickLimit ->
                getString(R.string.test_quick_process, state.currentStrategy, state.quickLimit)
            state.isRunning && state.currentStrategy > 0 -> getString(R.string.test_process, state.currentStrategy, state.strategies.size)
            state.isRunning -> ""
            state.failed || state.wasInterrupted -> getString(R.string.test_proxy_error)
            state.autoApply && state.appliedCommand != null -> getString(R.string.test_auto_applied, state.appliedCommand)
            state.autoApply && state.strategies.isNotEmpty() -> getString(R.string.test_auto_no_result)
            state.strategies.isNotEmpty() -> getString(R.string.test_complete)
            else -> ""
        }
        val meta = if (state.isRunning) formatProgressMeta(state) else ""
        val progressWithMeta = when {
            baseProgress.isEmpty() -> meta
            meta.isEmpty() -> baseProgress
            else -> "$baseProgress\n$meta"
        }
        val notice = state.notice
        progressTextView.text = when {
            notice.isNullOrBlank() -> progressWithMeta
            progressWithMeta.isEmpty() -> notice
            else -> "$progressWithMeta\n$notice"
        }
        disclaimerTextView.visibility = if (state.wasInterrupted || (!state.isRunning && state.strategies.isEmpty())) View.VISIBLE else View.GONE
        disclaimerTextView.text = getString(if (state.wasInterrupted) R.string.test_crash else R.string.test_disclaimer)

        strategyAdapter.setTestingState(state.isRunning)
        val replace = renderedRunId != state.runId || strategies.map { it.command } != state.strategies.map { it.command }
        val reorder = replace || strategies.indices.any { strategies[it].isCompleted != state.strategies[it].isCompleted }
        if (replace) {
            strategies.clear()
            strategies.addAll(state.strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) })
            renderedRunId = state.runId
        } else {
            strategies.forEachIndexed { index, strategy ->
                val value = state.strategies[index]
                if (strategy.copy(isExpanded = value.isExpanded) != value) {
                    strategy.successCount = value.successCount
                    strategy.totalRequests = value.totalRequests
                    strategy.currentProgress = value.currentProgress
                    strategy.speedKbps = value.speedKbps
                    strategy.quicOk = value.quicOk
                    strategy.quicVersionNegotiation = value.quicVersionNegotiation
                    strategy.quicTimeMs = value.quicTimeMs
                    strategy.videoOk = value.videoOk
                    strategy.videoKbps = value.videoKbps
                    strategy.videoBytes = value.videoBytes
                    strategy.streamOk = value.streamOk
                    strategy.streamKbps = value.streamKbps
                    strategy.isCompleted = value.isCompleted
                    strategy.siteResults.clear()
                    strategy.siteResults.addAll(value.siteResults)
                    if (!reorder) strategyAdapter.updateStrategy(strategy)
                }
            }
        }
        if (reorder) strategyAdapter.updateStrategies(strategies)
    }

    private fun formatProgressMeta(state: TestState): String {
        if (state.runStartedAtMs <= 0L) return ""
        val elapsedMs = (System.currentTimeMillis() - state.runStartedAtMs).coerceAtLeast(0L)
        val elapsed = formatDuration(elapsedMs)
        val inStrategyPhase = state.tuningTotal == 0 && state.verificationTotal == 0
        val quickPhase = inStrategyPhase && state.quickLimit > 0 &&
            state.currentStrategy in 1..state.quickLimit
        val plannedTotal = if (quickPhase) state.quickLimit else state.strategies.size
        val completed = state.strategies.count { it.isCompleted }
        val remaining = (plannedTotal - completed).coerceAtLeast(0)
        val etaMs = if (inStrategyPhase && completed > 0 && remaining > 0) {
            elapsedMs / completed * remaining
        } else {
            null
        }
        return if (etaMs != null) {
            getString(
                R.string.test_progress_meta,
                getString(R.string.test_elapsed, elapsed),
                getString(R.string.test_eta, formatDuration(etaMs)),
            )
        } else {
            getString(R.string.test_elapsed, elapsed)
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        return String.format(
            java.util.Locale.ROOT,
            "%d:%02d",
            totalSeconds / 60L,
            totalSeconds % 60L,
        )
    }

    private fun addToHistory(command: String) {
        if (isTesting) return

        NetworkProfileUtils.saveCurrentCommand(this@TestActivity, command)
        lifecycleScope.launch(Dispatchers.IO) {
            cmdHistoryUtils.addCommand(command)

            val mode = prefs.mode()
            if (mode == Mode.VPN && VpnService.prepare(this@TestActivity) != null) return@launch

            val toastText = withContext(Dispatchers.Main) {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    ServiceManager.restart(this@TestActivity, mode)
                    R.string.service_restart
                } else {
                    R.string.cmd_history_applied
                }
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(this@TestActivity, toastText, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showHistoryDialog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val entries = TestHistoryStore.load(applicationContext)
            val text = if (entries.isEmpty()) {
                getString(R.string.test_history_empty)
            } else {
                val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                entries.groupBy { it.timeMs }
                    .entries
                    .sortedByDescending { it.key }
                    .take(10)
                    .joinToString("\n\n") { (timeMs, run) ->
                        val sorted = run.sortedWith(
                            compareBy<TestHistoryEntry> { if (it.rank > 0) it.rank else Int.MAX_VALUE }
                        ).take(5)
                        val first = sorted.first()
                        val net = if (first.network == "mobile") "mobile" else "wifi"
                        val header = "${fmt.format(java.util.Date(timeMs))} · $net · ${first.sites} sites"
                        val lines = sorted.joinToString("\n") { e ->
                            val flags = buildString {
                                append("${e.success}/${e.total}")
                                if (e.score > 0) append(" · score ${e.score}")
                                e.videoOk?.let { ok ->
                                    append(if (ok) " · video ${e.videoKbps} KB/s" else " · video FAIL")
                                }
                                e.quicOk?.let { ok ->
                                    append(
                                        if (ok) " · QUIC OK"
                                        else if (e.quicVersionNegotiation) " · QUIC VN"
                                        else " · QUIC FAIL"
                                    )
                                }
                            }
                            val rank = if (e.rank > 0) "#${e.rank} " else ""
                            "$rank$flags\n${e.command}"
                        }
                        "$header\n$lines"
                    }
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                androidx.appcompat.app.AlertDialog.Builder(this@TestActivity)
                    .setTitle(R.string.test_history_title)
                    .setMessage(text)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun copyLog() {
        val completeStrategies = strategies.filter { it.isCompleted }

        if (completeStrategies.isEmpty()) {
            Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            return
        }

        val sb = StringBuilder()

        completeStrategies.forEach { strategy ->
            sb.appendLine("${strategy.command}\n")

            strategy.siteResults.forEach { site ->
                if (site.directBlocked) {
                    sb.appendLine("${site.site} - IP block (excluded)")
                } else {
                    val ping = if (site.avgTimeMs > 0) " (~${site.avgTimeMs} ms)" else ""
                    val ttfb = if (site.ttfbMs > 0) " (TTFB ${site.ttfbMs} ms)" else ""
                    sb.appendLine("${site.site} - ${site.successCount}/${site.totalCount}$ping$ttfb")
                }
            }

            val totalPing = if (strategy.avgTimeMs > 0) " (~${strategy.avgTimeMs} ms)" else ""
            val totalTtfb = if (strategy.avgTtfbMs > 0) " (TTFB ${strategy.avgTtfbMs} ms)" else ""
            val quic = when (strategy.quicOk) {
                true -> " QUIC=OK (${strategy.quicTimeMs} ms)"
                false -> if (strategy.quicVersionNegotiation) " QUIC=VN" else " QUIC=FAIL"
                null -> ""
            }
            val video = when (strategy.videoOk) {
                true -> " VIDEO=${strategy.videoKbps} KB/s (${strategy.videoBytes} B)"
                false -> " VIDEO=FAIL"
                null -> ""
            }
            val stream = when (strategy.streamOk) {
                true -> " STREAM=${strategy.streamKbps} KB/s"
                false -> " STREAM=FAIL"
                null -> ""
            }
            sb.appendLine("\n${strategy.successCount}/${strategy.totalRequests}$totalPing$totalTtfb$quic$video$stream")
            sb.appendLine("-------------")
        }

        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("proxy_test_log", sb.toString())
        clipboard.setPrimaryClip(clip)

        Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val PROTO_MTPROTO = 0
        const val PROTO_SOCKS5 = 1
        const val PROTO_UNKNOWN = 2
    }

    /**
     * Определяет тип прокси на локальном порту.
     * MTProto-прокси (tgwsproxy) ждёт 64-байтный obfuscated2-handshake и молчит
     * на чужие данные. SOCKS5-сервер ответил бы 0x05 на greeting 0x05 0x01 0x00.
     */
    private fun detectProxyProtocol(host: String, port: Int): Int {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 3000)
                socket.soTimeout = 2500
                val out = socket.getOutputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00)) // SOCKS5 greeting
                out.flush()
                when (val first = socket.getInputStream().read()) {
                    0x05 -> PROTO_SOCKS5          // ответил как SOCKS5 — не то
                    -1 -> PROTO_MTPROTO           // сразу закрыл — поведение MTProto
                    else -> PROTO_UNKNOWN         // неизвестный ответ
                }
            }
        } catch (_: java.net.SocketTimeoutException) {
            PROTO_MTPROTO // молчит, ждёт 64-байтный handshake — это MTProto
        } catch (_: Exception) {
            PROTO_UNKNOWN // соединение сброшено или иная ошибка
        }
    }

    private fun isHostReachable(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
