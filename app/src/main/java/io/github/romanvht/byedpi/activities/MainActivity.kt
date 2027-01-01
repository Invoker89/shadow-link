package io.github.romanvht.byedpi.activities

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.shadow.linknet.CrashReportPrompt
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.databinding.ActivityMainBinding
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.ewenloy.tgws.TgWsProxyService
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.ui.TelescopeBackdropView
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.system.exitProcess

class MainActivity : BaseActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var backdrop: TelescopeBackdropView
    private lateinit var backdropContainer: FrameLayout
    private var connectPending = false
    private var updatingModeSwitch = false
    private var tunnelState: String = "STOPPED"
    private var pendingDiagnosticsReport: String? = null
    private lateinit var historyUtils: HistoryUtils
    companion object {
        private val TAG: String = MainActivity::class.java.simpleName
        private const val BATTERY_OPTIMIZATION_REQUESTED = "battery_optimization_requested"
        const val EXTRA_SHORTCUT = "shadow_link_shortcut"
        const val SHORTCUT_DPI = "dpi"
        const val SHORTCUT_TUNNEL = "tunnel"
        const val SHORTCUT_DIAGNOSTICS = "diagnostics"
        const val SHORTCUT_YOUTUBE = "youtube_tunnel"

        private fun collectLogs(): String? {
            return try {
                val process = Runtime.getRuntime().exec("logcat *:D -d")
                process.inputStream.bufferedReader().use { reader ->
                    reader.readText()
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to collect logs", exception)
                null
            }
        }
    }

    private val vpnRegister =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                ServiceManager.start(this, Mode.VPN)
            } else {
                connectPending = false
                setBackdropState(TelescopeBackdropView.State.OFF)
                Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }

    private val tunnelVpnRegister =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                prepareTunnelAndOpenYouTube()
            } else {
                Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val logsRegister = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
        ::handleLogsFileResult
    )

    private val diagnosticsExportRegister = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
        ::handleDiagnosticsExportResult
    )

    private fun handleDiagnosticsExportResult(result: ActivityResult) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val report = pendingDiagnosticsReport ?: return
        val uri = data.data
        val path = data.getStringExtra(FileActivity.EXTRA_PATH)
        val file = if (path == null) null else File(path)
        if (uri == null && file == null) return

        lifecycleScope.launch(Dispatchers.IO) {
            val saved = runCatching {
                val outputStream = when {
                    uri != null -> contentResolver.openOutputStream(uri)
                    file != null -> file.outputStream()
                    else -> null
                }
                if (outputStream == null) false else {
                    outputStream.use { stream -> stream.write(report.toByteArray(Charsets.UTF_8)) }
                    true
                }
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    if (saved) R.string.diagnostic_export_done else R.string.export_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun handleLogsFileResult(result: ActivityResult) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val uri = data.data
        val path = data.getStringExtra(FileActivity.EXTRA_PATH)
        val file = if (path == null) null else File(path)
        if (uri == null && file == null) return

        lifecycleScope.launch(Dispatchers.IO) {
            val logs = collectLogs()
            if (logs == null) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, R.string.logs_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val outputStream = when {
                    uri != null -> contentResolver.openOutputStream(uri)
                    file != null -> file.outputStream()
                    else -> null
                }
                if (outputStream == null) {
                    Log.e(TAG, "Failed to open output stream")
                } else {
                    outputStream.use { stream ->
                        stream.write(logs.toByteArray())
                    }
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to save logs", exception)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.d(TAG, "Received intent: ${intent?.action}")

            if (intent == null) {
                Log.w(TAG, "Received null intent")
                return
            }

            val senderOrd = intent.getIntExtra(SENDER, -1)
            val sender = Sender.entries.getOrNull(senderOrd)
            if (sender == null) {
                Log.w(TAG, "Received intent with unknown sender: $senderOrd")
                return
            }

            when (val action = intent.action) {
                STARTED_BROADCAST -> updateStatus()

                STOPPED_BROADCAST -> {
                    connectPending = false
                    updateStatus()
                }

                FAILED_BROADCAST -> {
                    connectPending = false
                    val engineError = intent.getStringExtra(ServiceManager.ENGINE_ERROR)
                    if (!engineError.isNullOrBlank() && !isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(getString(R.string.failed_to_start, sender.name))
                            .setMessage(engineError)
                            .setPositiveButton(R.string.crash_dialog_copy) { _, _ ->
                                val cm = getSystemService(android.content.ClipboardManager::class.java)
                                cm?.setPrimaryClip(
                                    android.content.ClipData.newPlainText("engine_error", engineError)
                                )
                                Toast.makeText(this@MainActivity, R.string.crash_dialog_copied, Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.crash_dialog_close, null)
                            .show()
                    } else {
                        Toast.makeText(
                            context,
                            getString(R.string.failed_to_start, sender.name),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    updateStatus()
                }

                else -> Log.w(TAG, "Unknown action: $action")
            }
        }
    }

    private val tunnelStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "com.shadow.linknet.VPN_STATE") return
            tunnelState = intent.getStringExtra("state") ?: return
            if (::binding.isInitialized) {
                updateTunnelUi()
                if (ShadowLinkMode.isTunnel(this@MainActivity)) updateStatus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        backdrop = TelescopeBackdropView(this)
        val container = FrameLayout(this)
        backdropContainer = container
        container.addView(
            backdrop,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        container.addView(
            binding.root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(container)
        binding.root.background = null
        backdrop.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ot - ob) {
                backdrop.post {
                    alignMoonOverlay()
                    alignCenterStatus()
                }
            }
        }
        findViewById<View>(R.id.center_status_wrap)?.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ot - ob) {
                backdrop.post { alignCenterStatus() }
            }
        }
        container.post {
            alignMoonOverlay()
            alignCenterStatus()
        }
        setupToolbar()
        if (savedInstanceState == null) {
            val onboardingLaunched = OnboardingActivity.maybeLaunch(this)
            if (!onboardingLaunched) {
                // Если прошлый запуск завершился падением, предлагаем отправить отчёт.
                window.decorView.post { CrashReportPrompt.maybeShow(this) }
            }
        }
        setupModeSwitch()
        binding.tunnelOpenButton.setPillStyle(
            android.graphics.Color.parseColor("#5CE0FF"),
            android.graphics.Color.argb(110, 92, 224, 255),
            insetX = 8f, insetY = 6f, blurRadius = 8f,
        )
        binding.tunnelOpenButton.setTextColor(android.graphics.Color.parseColor("#E6ECFF"))
        binding.tunnelStopButton.setPillStyle(
            android.graphics.Color.parseColor("#8F7CFF"),
            android.graphics.Color.argb(90, 143, 124, 255),
            insetX = 8f, insetY = 6f, blurRadius = 8f,
        )
        binding.tunnelStopButton.setTextColor(android.graphics.Color.parseColor("#E6ECFF"))
        binding.tunnelOpenButton.setOnClickListener { ShadowLinkMode.openTunnel(this) }
        binding.tunnelStopButton.setOnClickListener {
            ShadowLinkMode.stopLinkNetVpn(this)
            tunnelState = "STOPPED"
            updateTunnelUi()
        }
        showLastCrashIfAny()

        historyUtils = HistoryUtils(this)

        val intentFilter = IntentFilter().apply {
            addAction(STARTED_BROADCAST)
            addAction(STOPPED_BROADCAST)
            addAction(FAILED_BROADCAST)
        }

        @SuppressLint("UnspecifiedRegisterReceiverFlag")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, intentFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, intentFilter)
        }

        val tunnelFilter = IntentFilter("com.shadow.linknet.VPN_STATE")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(tunnelStateReceiver, tunnelFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(tunnelStateReceiver, tunnelFilter)
        }

        binding.statusButtonCard.setOnClickListener {
            if (ShadowLinkMode.isTunnel(this)) {
                ShadowLinkMode.openTunnel(this)
                return@setOnClickListener
            }
            binding.statusButtonCard.isClickable = false

            try {
                val (status, _) = appStatus
                when (status) {
                    AppStatus.Halted -> {
                        if (!TestService.isRunning) {
                            connectPending = true
                            setBackdropState(TelescopeBackdropView.State.CONNECTING)
                        }
                        start()
                    }

                    AppStatus.Running -> {
                        connectPending = false
                        setBackdropState(TelescopeBackdropView.State.OFF)
                        stop()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Button click error", e)
            }

            binding.statusButtonCard.postDelayed({
                binding.statusButtonCard.isClickable = true
            }, 3000)
        }

        binding.statusButtonCard.setOnFocusChangeListener { _, hasFocus ->
            // Окантовка кнопки-Луны прозрачная; тонкое кольцо фокуса — только
            // при управлении с клавиатуры/пульта (не в сенсорном режиме).
            if (hasFocus && !binding.root.isInTouchMode()) {
                binding.statusButtonCard.strokeWidth = 10
                binding.statusButtonCard.strokeColor = android.graphics.Color.argb(100, 0, 0, 0)
            } else {
                binding.statusButtonCard.strokeWidth = 0
            }
        }

        binding.settingsButton.setOnClickListener {
            if (TestService.isRunning) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (appStatus.first == AppStatus.Running) {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
        }

        binding.editorButton.setOnClickListener {
            val useCmdSettings = getPreferences().getCmdEnable()

            if (!useCmdSettings && appStatus.first == AppStatus.Running) {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val intent = Intent(this, SettingsActivity::class.java)
            intent.putExtra("open_fragment", if (useCmdSettings) "cmd" else "ui")
            startActivity(intent)
        }

        binding.testProxyButton.setOnClickListener {
            startActivity(Intent(this, TestActivity::class.java))
        }

        binding.domainListsButton.setOnClickListener {
            val intent = Intent(this, TestSettingsActivity::class.java)
            intent.putExtra("open_fragment", "domain_lists")
            startActivity(intent)
        }

        binding.strategyButton.setOnClickListener {
            showStrategyPicker()
        }
        binding.strategyButton.setOnLongClickListener {
            switchNetworkProfile()
            true
        }

        if (!PermissionUtils.hasNotificationPermission(this)) {
            PermissionUtils.requestNotificationPermission(this, 1)
        } else {
            requestBatteryOptimization()
        }

        if (!TestService.isRunning && !ShadowLinkMode.isTunnel(this) &&
            getPreferences().getBoolean("auto_connect", false) &&
            appStatus.first != AppStatus.Running) {
            this.start()
        }

        ShortcutUtils.update(this)
        AppUpdateManager.onMainActivityCreated(this, intent)
        handleLaunchShortcut(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppUpdateManager.handleInstallIntent(this, intent)
    }

    private fun handleLaunchShortcut(intent: Intent?) {
        when (intent?.getStringExtra(EXTRA_SHORTCUT)) {
            SHORTCUT_DPI -> selectDpiMode()
            SHORTCUT_TUNNEL -> ShadowLinkMode.openTunnel(this)
            SHORTCUT_DIAGNOSTICS -> showDiagnostics()
            SHORTCUT_YOUTUBE -> startYouTubeViaTunnel()
        }
    }

    /**
     * Гибридный сценарий: DPI-обход больше не тянет YouTube на этой сети,
     * поэтому один ярлык/плитка переключает на туннель Link NET и открывает
     * YouTube. Если VPN-разрешение ещё не выдано — сначала показываем запрос.
     */
    private fun startYouTubeViaTunnel() {
        if (ShadowLinkMode.isTunnel(this) && YouTubeTunnelHelper.isLinkNetActive(this)) {
            YouTubeTunnelHelper.openYouTube(this)
            return
        }
        ShadowLinkMode.prepareTunnelMode(this)
        val prepareIntent = runCatching { VpnService.prepare(this) }.getOrNull()
        if (prepareIntent != null) {
            tunnelVpnRegister.launch(prepareIntent)
        } else {
            prepareTunnelAndOpenYouTube()
        }
    }

    private fun prepareTunnelAndOpenYouTube() {
        val appContext = applicationContext
        YouTubeTunnelHelper.startTunnelDelayed(appContext, "Ярлык YouTube") {
            YouTubeTunnelHelper.openYouTube(appContext)
        }
    }

    override fun onResume() {
        super.onResume()
        tunnelState = readLinkNetState()
        NetworkProfileUtils.applyForCurrentNetwork(applicationContext)
        updateModeSwitch()
        ServiceManager.refresh(this)
        backdrop.startAnimation()
        alignMoonOverlay()
        alignCenterStatus()
        updateStatus()
        updateStrategyButton()
        backdrop.post { alignCenterStatus() }
        if (!ShadowLinkMode.isTunnel(this)) {
            ShadowLinkMode.startTgWsIfEnabled(this)
        }
    }

    private fun setupModeSwitch() {
        binding.modeToggleGroup.check(R.id.mode_dpi_button)
        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingModeSwitch) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.mode_dpi_button -> selectDpiMode()
                R.id.mode_tunnel_button -> ShadowLinkMode.openTunnel(this)
            }
        }
    }

    private fun selectDpiMode() {
        ShadowLinkMode.set(this, ShadowLinkMode.MODE_DPI)
        ShadowLinkMode.stopLinkNetVpn(this)
        tunnelState = "STOPPED"
        updateModeSwitch()
        updateStrategyButton()
        updateStatus()
        ShadowLinkMode.startTgWsIfEnabled(this)
    }

    private fun readLinkNetState(): String {
        val file = java.io.File(filesDir, "service_state.json")
        if (!file.exists()) return "STOPPED"
        return runCatching {
            org.json.JSONObject(file.readText()).optString("state", "STOPPED")
        }.getOrDefault("STOPPED").ifBlank { "STOPPED" }
    }

    private fun updateModeUi() {
        val tunnel = ShadowLinkMode.isTunnel(this)
        val dpiVisibility = if (tunnel) View.GONE else View.VISIBLE
        findViewById<View>(R.id.bottom_buttons)?.visibility = dpiVisibility
        findViewById<View>(R.id.dpi_controls_scroll)?.visibility = dpiVisibility
        findViewById<View>(R.id.moon_button_wrap)?.visibility = dpiVisibility
        findViewById<View>(R.id.center_status_wrap)?.visibility = dpiVisibility
        binding.tunnelPanel.visibility = if (tunnel) View.VISIBLE else View.GONE
        if (tunnel) {
            binding.strategyButton.visibility = View.GONE
            updateTunnelUi()
        }
    }

    private fun updateTunnelUi() {
        if (!::binding.isInitialized || !ShadowLinkMode.isTunnel(this)) return
        val textRes = when (tunnelState) {
            "CONNECTED" -> R.string.tunnel_state_connected
            "CONNECTING" -> R.string.tunnel_state_connecting
            else -> R.string.tunnel_state_stopped
        }
        binding.tunnelStatusText.setText(textRes)
        val textColor = when (tunnelState) {
            "CONNECTED" -> android.graphics.Color.parseColor("#4AE3A0")
            "CONNECTING" -> android.graphics.Color.parseColor("#5CE0FF")
            else -> android.graphics.Color.parseColor("#FF6B7A")
        }
        binding.tunnelStatusText.setTextColor(textColor)
        binding.tunnelStatusText.setGlow(0f, android.graphics.Color.TRANSPARENT)
        val active = tunnelState == "CONNECTED" || tunnelState == "CONNECTING"
        binding.tunnelStopButton.isEnabled = active
        binding.tunnelStopButton.alpha = if (active) 1f else 0.5f
    }

    private fun showLastCrashIfAny() {
        val file = java.io.File(filesDir, io.github.romanvht.byedpi.ShadowLinkApp.CRASH_FILE)
        if (!file.exists()) return
        val text = runCatching { file.readText() }.getOrNull().orEmpty()
        file.delete()
        if (text.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.crash_dialog_title)
            .setMessage(text.take(4000))
            .setPositiveButton(R.string.crash_dialog_copy) { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("crash", text))
                Toast.makeText(this, R.string.crash_dialog_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.crash_dialog_close, null)
            .show()
    }

    private fun updateModeSwitch() {
        updatingModeSwitch = true
        val tunnel = ShadowLinkMode.isTunnel(this)
        binding.modeToggleGroup.check(
            if (tunnel) R.id.mode_tunnel_button else R.id.mode_dpi_button
        )
        updatingModeSwitch = false
        updateModeUi()
    }

    override fun onPause() {
        super.onPause()
        if (::backdrop.isInitialized) backdrop.stopAnimation()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(receiver)
        runCatching { unregisterReceiver(tunnelStateReceiver) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 1) {
            requestBatteryOptimization()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_autopick -> {
                if (TestService.isRunning) {
                    Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                } else {
                    TestService.start(this, auto = true, quick = true)
                    startActivity(Intent(this, TestActivity::class.java))
                }
                true
            }

            R.id.action_network_profile -> {
                switchNetworkProfile()
                true
            }

            R.id.action_diagnostics -> {
                showDiagnostics()
                true
            }

            // logcat export is useless on OEM builds (only our own process is visible):
            // open our file log with app events + native core log instead
            R.id.action_save_logs -> {
                startActivity(Intent(this, TgWsLogsActivity::class.java))
                true
            }

            R.id.action_dpi_logs -> {
                startActivity(Intent(this, DpiLogsActivity::class.java))
                true
            }

            R.id.action_tg_ws_logs -> {
                startActivity(Intent(this, TgWsLogsActivity::class.java))
                true
            }

            R.id.action_close_app -> {
                TestService.stop()
                lifecycleScope.launch {
                    try {
                        TestService.awaitStopped()
                        ServiceManager.waitStop()
                    } catch (exception: Exception) {
                        Log.e(TAG, "Failed to stop service before closing", exception)
                        return@launch
                    }
                    finishAffinity()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    exitProcess(0)
                }
                true
            }

            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showDiagnostics() {
        Toast.makeText(this, R.string.diag_block_checking, Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                val appContext = applicationContext
                val headerReport = DiagnosticUtils.buildRuntimeHeader(appContext)
                val baseReport = DiagnosticUtils.buildReport(appContext)
                val blockReport = run {
                    val baseline = io.github.romanvht.byedpi.utility.BlockDiagnostics.report(appContext)
                    val through = io.github.romanvht.byedpi.utility.BlockDiagnostics.reportThroughVpn(appContext)
                    baseline + "\n\n" + through
                }
                // Сводка «умных узлов» Link NET: какие импортированные профили
                // измерены и какой из них сейчас лучший по стабильности и задержке.
                val smartReport = runCatching {
                    val clientData = com.shadow.linknet.ClientData(appContext)
                    appContext.getString(R.string.diag_smart_nodes_header) + ": " +
                        com.shadow.linknet.ImportedProfileCatalog.smartSummary(appContext, clientData)
                }.getOrDefault("")
                buildString {
                    append(headerReport)
                    append("\n\n")
                    append(baseReport)
                    append("\n\n")
                    append(blockReport)
                    if (smartReport.isNotBlank()) {
                        append("\n\n")
                        append(smartReport)
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            showDiagnosticsDialog(report)
        }
    }

    private fun showDiagnosticsDialog(report: String) {
        val padding = (24 * resources.displayMetrics.density).toInt()

        val textView = TextView(this).apply {
            text = report
            setPadding(padding, padding / 2, padding, padding / 2)
            setTextIsSelectable(true)
        }

        val scrollView = ScrollView(this).apply {
            addView(textView)
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val exportButton = Button(this).apply {
            text = getString(R.string.diagnostic_export)
            isAllCaps = false
            textSize = 13f
            setOnClickListener {
                pendingDiagnosticsReport = report
                val intent = Intent(this@MainActivity, FileActivity::class.java)
                intent.putExtra(FileActivity.EXTRA_MODE, FileActivity.MODE_CREATE)
                intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_DIAGNOSTICS)
                diagnosticsExportRegister.launch(intent)
            }
        }
        val dohButton = Button(this).apply {
            text = getString(R.string.diagnostic_check_doh)
            isAllCaps = false
            textSize = 13f
            setOnClickListener { runDiagnosticsDohCheck() }
        }
        actions.addView(exportButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(dohButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(actions)
            addView(scrollView)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics)
            .setView(container)
            .setPositiveButton(R.string.diagnostic_copy) { _, _ ->
                ClipboardUtils.copy(this, report, getString(R.string.diagnostics))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val copyButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            copyButton.nextFocusLeftId = cancelButton.id
            copyButton.nextFocusRightId = cancelButton.id
            cancelButton.nextFocusLeftId = copyButton.id
            cancelButton.nextFocusRightId = copyButton.id
            copyButton.requestFocus()
        }
        dialog.show()
    }

    private fun runDiagnosticsDohCheck() {
        Toast.makeText(this, R.string.doh_recheck_running, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                val netType = NetworkProfileUtils.currentType(applicationContext)
                val measured = DohResolver.measureGgcProviders()
                val now = System.currentTimeMillis()
                val prefs = getPreferences()
                val chosen = measured.selected
                if (chosen != null) {
                    DohResolver.saveAutoSnapshot(prefs, chosen, netType, now)
                } else {
                    val fallback = DohResolver.pickGgcFallbackProvider(measured)
                    DohResolver.saveAutoFallback(prefs, fallback, netType, now)
                }
                measured
            }
            if (isFinishing || isDestroyed) return@launch
            val text = DohResolver.formatProbeReport(this@MainActivity, report) +
                if (report.selected == null) {
                    "\n\n" + getString(
                        if (report.dohResponded.isNotEmpty()) R.string.doh_recheck_ggc_failed
                        else R.string.doh_recheck_failed
                    )
                } else ""
            AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.doh_report_title)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.diagnostic_copy) { _, _ ->
                    ClipboardUtils.copy(this@MainActivity, text, getString(R.string.doh_report_title))
                    Toast.makeText(this@MainActivity, R.string.toast_copied, Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    private fun start() {
        if (TestService.isRunning) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        when (getPreferences().mode()) {
            Mode.VPN -> {
                val intentPrepare = VpnService.prepare(this)
                if (intentPrepare != null) {
                    vpnRegister.launch(intentPrepare)
                } else {
                    ServiceManager.start(this, Mode.VPN)
                }
            }

            Mode.Proxy -> ServiceManager.start(this, Mode.Proxy)
        }
    }

    private fun stop() {
        ServiceManager.stop()
    }

    private fun styleStatusGlow(textColor: Int, @Suppress("UNUSED_PARAMETER") glowColor: Int) {
        // Свечение убрано: в стиле «Теневой ретранслятор» статус — чёткая HUD-строка без ореола.
        binding.statusText.setTextColor(textColor)
        binding.statusText.setGlow(0f, android.graphics.Color.TRANSPARENT)
    }

    private fun updateStatus() {
        val hudMoonGlass = android.graphics.Color.argb(31, 7, 13, 26)
        val hudMint = android.graphics.Color.parseColor("#4AE3A0")
        val hudCyan = android.graphics.Color.parseColor("#5CE0FF")
        val hudDanger = android.graphics.Color.parseColor("#FF6B7A")
        if (ShadowLinkMode.isTunnel(this)) {
            connectPending = false
            setBackdropState(TelescopeBackdropView.State.OFF)
            binding.statusButtonCard.setCardBackgroundColor(hudMoonGlass)
            binding.statusButtonCard.setStrokeColor(android.graphics.Color.TRANSPARENT)
            binding.statusButtonIcon.setColorFilter(hudCyan)
            binding.statusText.setText(R.string.mode_tunnel_status)
            styleStatusGlow(hudCyan, hudCyan)
            binding.proxyAddress.setText(R.string.mode_tunnel_hint)
            updateTunnelUi()
            return
        }
        val (status, mode) = appStatus

        Log.i(TAG, "Updating status: $status, $mode")

        val preferences = getPreferences()
        val (ip, port) = preferences.getProxyIpAndPort()

        binding.proxyAddress.text = getString(R.string.proxy_address, ip, port)

        when (status) {
            AppStatus.Halted -> {
                setBackdropState(
                    if (connectPending) TelescopeBackdropView.State.CONNECTING
                    else TelescopeBackdropView.State.OFF
                )
                binding.statusButtonCard.setCardBackgroundColor(hudMoonGlass)
                binding.statusButtonCard.setStrokeColor(android.graphics.Color.TRANSPARENT)
                binding.statusButtonIcon.setColorFilter(hudDanger)

                when (preferences.mode()) {
                    Mode.VPN -> {
                        binding.statusText.setText(R.string.vpn_disconnected)
                    }

                    Mode.Proxy -> {
                        binding.statusText.setText(R.string.proxy_down)
                    }
                }
                styleStatusGlow(hudDanger, hudDanger)
            }

            AppStatus.Running -> {
                connectPending = false
                setBackdropState(TelescopeBackdropView.State.CONNECTED)
                binding.statusButtonCard.setCardBackgroundColor(hudMoonGlass)
                binding.statusButtonCard.setStrokeColor(android.graphics.Color.TRANSPARENT)
                binding.statusButtonIcon.setColorFilter(hudMint)

                when (mode) {
                    Mode.VPN -> {
                        binding.statusText.setText(R.string.vpn_connected)
                    }

                    Mode.Proxy -> {
                        binding.statusText.setText(R.string.proxy_up)
                    }
                }
                styleStatusGlow(hudMint, hudMint)
            }
        }
    }

    private fun setBackdropState(state: TelescopeBackdropView.State) {
        if (::backdrop.isInitialized) backdrop.setState(state)
    }

    /**
     * Совмещает плитку включения с диском Луны на фоне: фон масштабируется по
     * ширине экрана, а разметка задаёт кнопку в dp, поэтому на разных экранах
     * центры могут расходиться. Сдвигаем оверлей к центру Луны (822, 480) в
     * дизайн-координатах 1080×2400.
     */
    private fun alignMoonOverlay() {
        if (!::backdrop.isInitialized || !::binding.isInitialized) return
        val buttonWrap = findViewById<View>(R.id.moon_button_wrap) ?: return
        val sceneW = backdrop.width.toFloat()
        val sceneH = backdrop.height.toFloat()
        if (sceneW <= 0f || sceneH <= 0f || buttonWrap.width == 0 || sceneW > sceneH) return
        var cx = buttonWrap.left + buttonWrap.width / 2f
        var cy = buttonWrap.top + buttonWrap.height / 2f
        var parent = buttonWrap.parent
        while (parent is View && parent !== backdropContainer) {
            cx += parent.left
            cy += parent.top
            parent = parent.parent
        }
        val scale = maxOf(sceneW / 1080f, sceneH / 2400f)
        val tx = (sceneW - 1080f * scale) / 2f
        val dx = tx + 822f * scale - cx
        val dy = 480f * scale - cy
        buttonWrap.translationX = dx
        buttonWrap.translationY = dy

        // Символ питания растягивается почти на весь лунный диск (≈88% диаметра).
        // В ic_power круг занимает 18 из 24 единиц вьюпорта (0.75), а диаметр Луны
        // в дизайн-координатах 480 из 1080 ширины сцены: 0.88 * 480 / 1080 / 0.75 ≈ 0.52.
        val icon = findViewById<View>(R.id.status_button_icon)
        val iconSize = (0.52f * sceneW).toInt()
        if (icon != null && iconSize > 0 &&
            (icon.layoutParams.width != iconSize || icon.layoutParams.height != iconSize)
        ) {
            val lp = icon.layoutParams
            lp.width = iconSize
            lp.height = iconSize
            icon.layoutParams = lp
        }
    }

    /**
     * Вариант 2: статус, адрес прокси и поле стратегии — по центру свободного
     * промежутка между нижним краем Луны (y=720) и верхом тарелки (y≈1110) в
     * дизайн-координатах 1080×2400. Блок центрируется по горизонтали экрана и
     * по высоте промежутка; при изменении высоты (появление стратегии) позиция
     * пересчитывается.
     */
    private fun alignCenterStatus() {
        if (!::backdrop.isInitialized || !::binding.isInitialized) return
        val wrap = findViewById<View>(R.id.center_status_wrap) ?: return
        val sceneW = backdrop.width.toFloat()
        val sceneH = backdrop.height.toFloat()
        if (sceneW <= 0f || sceneH <= 0f || wrap.width == 0 || wrap.height == 0 || sceneW > sceneH) return
        var cx = wrap.left + wrap.width / 2f
        var cy = wrap.top + wrap.height / 2f
        var parent = wrap.parent
        while (parent is View && parent !== backdropContainer) {
            cx += parent.left
            cy += parent.top
            parent = parent.parent
        }
        val scale = maxOf(sceneW / 1080f, sceneH / 2400f)
        val tx = (sceneW - 1080f * scale) / 2f
        val desiredX = tx + 540f * scale
        val desiredY = 915f * scale
        wrap.translationX = desiredX - cx
        wrap.translationY = desiredY - cy
    }

    private fun updateStrategyButton() {
        if (ShadowLinkMode.isTunnel(this)) {
            binding.cmdButtonsRow.visibility = View.GONE
            binding.strategyButton.visibility = View.GONE
            return
        }
        val useCmdSettings = getPreferences().getCmdEnable()

        if (!useCmdSettings) {
            binding.cmdButtonsRow.visibility = View.GONE
            binding.strategyButton.visibility = View.GONE
            return
        }

        binding.cmdButtonsRow.visibility = View.VISIBLE

        val pinned = historyUtils.getPinnedHistory()
        val currentCmdArgs = getPreferences().getCmdArgs()
        val profileLabel = profileLabel(NetworkProfileUtils.activeType(this))

        val matched = pinned.find { it.text == currentCmdArgs }
        val name = matched?.name?.takeIf { it.isNotBlank() }

        binding.strategyButtonName.text = if (name != null) "$profileLabel · $name" else profileLabel
        binding.strategyButtonName.visibility = View.VISIBLE
        binding.strategyButtonText.maxLines = if (name != null) 1 else 2

        binding.strategyButtonText.text = currentCmdArgs.ifBlank { getString(R.string.main_strategy_picker) }
        binding.strategyButton.visibility = View.VISIBLE
    }

    private fun profileLabel(type: String): String =
        getString(if (type == "mobile") R.string.net_profile_mobile else R.string.net_profile_wifi)

    private fun switchNetworkProfile(target: String? = null) {
        val active = NetworkProfileUtils.activeType(this)
        val want = target ?: if (active == "mobile") "wifi" else "mobile"
        if (!NetworkProfileUtils.switchToProfile(this, want)) {
            Toast.makeText(
                this,
                getString(R.string.net_profile_empty, profileLabel(want)),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        updateStrategyButton()
        Toast.makeText(
            this,
            getString(R.string.net_profile_switched, profileLabel(want)),
            Toast.LENGTH_SHORT,
        ).show()
        if (appStatus.first == AppStatus.Running) {
            val mode = getPreferences().mode()
            if (mode == Mode.VPN && VpnService.prepare(this) != null) return
            ServiceManager.restart(this, mode)
        }
    }

    private fun showStrategyPicker() {
        val pinned = historyUtils.getPinnedHistory()

        if (pinned.isEmpty()) {
            Toast.makeText(this, R.string.main_strategy_no_pinned, Toast.LENGTH_SHORT).show()
            return
        }

        val adapter = object : ArrayAdapter<Command>(
            this,
            R.layout.item_main_strategy,
            pinned
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: layoutInflater.inflate(
                    R.layout.item_main_strategy,
                    parent,
                    false
                )

                val command = getItem(position)!!

                val nameView = view.findViewById<TextView>(R.id.strategyName)
                val textView = view.findViewById<TextView>(R.id.strategyText)
                val dividerView = view.findViewById<View>(R.id.strategyDivider)

                val name = command.name?.takeIf { it.isNotBlank() }

                if (name != null) {
                    nameView.visibility = View.VISIBLE
                    nameView.text = name
                    textView.maxLines = 2
                } else {
                    nameView.visibility = View.GONE
                    textView.maxLines = 3
                }

                textView.text = command.text
                dividerView.visibility = if (position == count - 1) View.GONE else View.VISIBLE

                return view
            }
        }

        val listView = ListView(this).apply {
            divider = null
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
            this.adapter = adapter
        }

        val activeProfile = NetworkProfileUtils.activeType(this)
        val otherProfile = if (activeProfile == "mobile") "wifi" else "mobile"
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.main_strategy_picker))
            .setView(listView)
            .setNeutralButton(getString(R.string.net_profile_switch_to, profileLabel(otherProfile))) { _, _ ->
                switchNetworkProfile(otherProfile)
            }
            .setNegativeButton(getString(android.R.string.cancel), null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            applyStrategy(pinned[position].text)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun applyStrategy(commandText: String) {
        NetworkProfileUtils.saveCurrentCommand(this, commandText)

        updateStrategyButton()

        if (appStatus.first == AppStatus.Running) {
            val mode = getPreferences().mode()
            if (mode == Mode.VPN && VpnService.prepare(this) != null) {
                return
            }

            ServiceManager.restart(this, mode)
            Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestBatteryOptimization() {
        val preferences = getPreferences()
        val alreadyRequested = preferences.getBoolean(BATTERY_OPTIMIZATION_REQUESTED, false)

        if (!alreadyRequested && !PermissionUtils.isBatteryOptimizationDisabled(this)) {
            PermissionUtils.requestBatteryOptimization(this)
            preferences.edit { putBoolean(BATTERY_OPTIMIZATION_REQUESTED, true) }
        }
    }
}
