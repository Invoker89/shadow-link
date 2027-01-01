package io.github.romanvht.byedpi.fragments

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.preference.*
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.activities.HostProfilesActivity
import io.github.romanvht.byedpi.activities.OnboardingActivity
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.PrivateDnsState
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.services.StrategyAutopilot
import io.github.romanvht.byedpi.utility.*
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainSettingsFragment : PreferenceFragmentCompat() {
    companion object {
        private val TAG: String = MainSettingsFragment::class.java.simpleName
    }

    private val tgWsExt = EwenloyTgWsServiceExtension()
    private var dohRecheckRunning = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusUpdater = object : Runnable {
        override fun run() {
            updateTelegramRuntimeStatus()
            uiHandler.postDelayed(this, 1500)
        }
    }

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            updatePreferences()
        }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.main_settings, rootKey)

        setEditTextPreferenceListener("byedpi_proxy_ip") { checkIp(it) }
        setEditTestPreferenceListenerPort("byedpi_proxy_port")
        setEditTextPreferenceListener("dns_ip") { it.isBlank() || checkNotLocalIp(it) }

        findPreferenceNotNull<ListPreference>("language")
            .setOnPreferenceChangeListener { _, newValue ->
                SettingsUtils.setLang(newValue as String)
                true
            }

        findPreferenceNotNull<ListPreference>("app_theme")
            .setOnPreferenceChangeListener { _, newValue ->
                SettingsUtils.setTheme(newValue as String)
                true
            }

        findPreferenceNotNull<Preference>("proxy_test")
            .setOnPreferenceClickListener {
                val intent = Intent(context, TestActivity::class.java)
                startActivity(intent)
                true
            }

        findPreferenceNotNull<Preference>("host_profiles")
            .setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), HostProfilesActivity::class.java))
                true
            }

        findPreferenceNotNull<Preference>("onboarding_repeat")
            .setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), OnboardingActivity::class.java))
                true
            }

        tgWsExt.initialize(requireContext(), requireContext().getPreferences())

        findPreferenceNotNull<Preference>("ewenloy_tg_open_proxy_link")
            .setOnPreferenceClickListener {
                openTelegramProxyLink()
                true
            }

        findPreferenceNotNull<Preference>("ewenloy_tg_diagnostics")
            .setOnPreferenceClickListener {
                showDiagnosticsDialog()
                true
            }

        findPreferenceNotNull<SwitchPreference>("ewenloy_tg_ws_mode_enabled")
            .setOnPreferenceChangeListener { _, _ ->
                uiHandler.postDelayed({ updateProxyLinkSummary() }, 100)
                scheduleTgWsRefresh()
                true
            }

        findPreferenceNotNull<Preference>("battery_optimization")
            .setOnPreferenceClickListener {
                PermissionUtils.requestBatteryOptimization(requireContext())
                true
            }

        findPreferenceNotNull<Preference>("storage_access")
            .setOnPreferenceClickListener {
                PermissionUtils.requestStorageAccess(this)
                true
            }

        findPreferenceNotNull<Preference>("dns_ip_picker")
            .setOnPreferenceClickListener {
                if (PrivateDnsUtils.getState(requireContext()) is PrivateDnsState.Configured) {
                    updatePreferences()
                    PrivateDnsUtils.openSettings(requireContext())
                } else {
                    showDnsDialog()
                }
                true
            }

        findPreferenceNotNull<Preference>("private_dns")
            .setOnPreferenceClickListener {
                PrivateDnsUtils.openSettings(requireContext())
                true
            }

        findPreferenceNotNull<SwitchPreference>("app_auto_update_enabled")
            .setOnPreferenceChangeListener { _, newValue ->
                AppUpdateManager.setAutoUpdateEnabled(requireContext(), newValue as Boolean)
                uiHandler.postDelayed({ updatePreferences() }, 100)
                true
            }
        findPreferenceNotNull<Preference>("app_check_updates").setOnPreferenceClickListener {
            AppUpdateManager.checkNow(requireActivity())
            true
        }

        findPreferenceNotNull<SwitchPreference>("autopilot_enabled")
            .setOnPreferenceChangeListener { _, _ ->
                val ctx = requireContext().applicationContext
                uiHandler.postDelayed({
                    StrategyAutopilot.onSettingsChanged(ctx)
                    updatePreferences()
                }, 120)
                true
            }

        findPreferenceNotNull<Preference>("version").summary =
            "${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
        findPreferenceNotNull<Preference>("byedpi_version").summary = "ciadpi 17.3-max (ByeDPI 0.17.3, ba53229)"
        findPreferenceNotNull<Preference>("linknet_version").summary = "Link NET 1.35.3"

        findPreferenceNotNull<Preference>("doh_recheck").setOnPreferenceClickListener {
            if (!dohRecheckRunning) startDohRecheck()
            true
        }

        updatePreferences()
    }

    override fun onResume() {
        super.onResume()
        sharedPreferences?.registerOnSharedPreferenceChangeListener(preferenceListener)
        uiHandler.post(statusUpdater)
        updatePreferences()
        updateProxyLinkSummary()
    }

    override fun onPause() {
        super.onPause()
        sharedPreferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        uiHandler.removeCallbacks(statusUpdater)
    }

    private fun updatePreferences() {
        val cmdEnable = findPreferenceNotNull<SwitchPreference>("byedpi_enable_cmd_settings").isChecked
        val mode = findPreferenceNotNull<ListPreference>("byedpi_mode").value.let { Mode.fromString(it) }
        val dns = findPreferenceNotNull<Preference>("dns_ip_picker")
        val dnsEdit = findPreferenceNotNull<EditTextPreference>("dns_ip")
        val privateDns = findPreferenceNotNull<Preference>("private_dns")
        val privateDnsState = PrivateDnsUtils.getState(requireContext())
        val ipv6 = findPreferenceNotNull<SwitchPreference>("ipv6_enable")
        val proxy = findPreferenceNotNull<PreferenceCategory>("byedpi_proxy_category")

        val applistType = findPreferenceNotNull<ListPreference>("applist_type")
        val selectedApps = findPreferenceNotNull<Preference>("selected_apps")
        val batteryOptimization = findPreferenceNotNull<Preference>("battery_optimization")
        val storageAccess = findPreferenceNotNull<Preference>("storage_access")

        val uiSettings = findPreferenceNotNull<Preference>("byedpi_ui_settings")
        val cmdSettings = findPreferenceNotNull<Preference>("byedpi_cmd_settings")
        val proxyTest = findPreferenceNotNull<Preference>("proxy_test")
        findPreferenceNotNull<Preference>("host_profiles").summary = HostProfiles.summary(requireContext())
        findPreferenceNotNull<Preference>("app_check_updates").summary =
            AppUpdateManager.statusSummary(requireContext())
        val autopilot = findPreferenceNotNull<SwitchPreference>("autopilot_enabled")
        val autopilotAutoPodbor = findPreferenceNotNull<SwitchPreference>("autopilot_auto_podbor")
        val autoPodborNetwork = findPreferenceNotNull<SwitchPreference>("auto_podbor_on_network_change")
        autopilot.summary = "${getString(R.string.autopilot_settings_summary)} · ${StrategyAutopilot.summary(requireContext())}"
        autopilotAutoPodbor.isEnabled = autopilot.isChecked
        autoPodborNetwork.isEnabled = autopilot.isChecked

        if (cmdEnable) {
            val (cmdIp, cmdPort) = sharedPreferences?.checkIpAndPortInCmd() ?: Pair(null, null)
            proxy.isVisible = cmdIp == null && cmdPort == null
        } else {
            proxy.isVisible = true
        }

        uiSettings.isEnabled = !cmdEnable
        cmdSettings.isEnabled = cmdEnable
        proxyTest.isEnabled = cmdEnable

        dns.summary = dnsSummary()
        dnsEdit.isVisible = false
        privateDns.summary = (privateDnsState as? PrivateDnsState.Configured)?.hostname
        privateDns.isVisible = mode == Mode.VPN && privateDnsState is PrivateDnsState.Configured

        when (mode) {
            Mode.VPN -> {
                dns.isVisible = privateDnsState !is PrivateDnsState.Configured
                ipv6.isVisible = true

                when (applistType.value) {
                    "disable" -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = false
                    }
                    "blacklist", "whitelist" -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = true
                    }
                    else -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = false
                        Log.w(TAG, "Unexpected applistType value: ${applistType.value}")
                    }
                }
            }

            Mode.Proxy -> {
                dns.isVisible = false
                ipv6.isVisible = false
                applistType.isVisible = false
                selectedApps.isVisible = false
            }
        }

        if (PermissionUtils.isBatteryOptimizationDisabled(requireContext())) {
            batteryOptimization.summary = getString(R.string.battery_optimization_disabled_summary)
        } else {
            batteryOptimization.summary = getString(R.string.battery_optimization_summary)
        }

        if (PermissionUtils.hasStorageAccess(requireContext())) {
            storageAccess.summary = getString(R.string.storage_access_allowed_summary)
        } else {
            storageAccess.summary = getString(R.string.storage_access_summary)
        }

        val dohProvider = findPreferenceNotNull<ListPreference>("doh_provider")
        val dohAutoStatus = findPreferenceNotNull<Preference>("doh_auto_status")
        val dohRecheck = findPreferenceNotNull<Preference>("doh_recheck")
        val dohIsAuto = dohProvider.value == "auto"
        dohAutoStatus.isVisible = dohIsAuto
        dohRecheck.isVisible = dohIsAuto
        val prefs = sharedPreferences ?: requireContext().getPreferences()
        dohAutoStatus.summary = DohResolver.autoSnapshotSummary(
            requireContext(),
            DohResolver.readAutoSnapshot(prefs),
        )
        dohRecheck.summary = getString(
            if (dohRecheckRunning) R.string.doh_recheck_running else R.string.doh_recheck_summary
        )
        dohRecheck.isEnabled = !dohRecheckRunning

        updateTelegramRuntimeStatus()
    }

    private fun startDohRecheck() {
        val ctx = requireContext().applicationContext
        dohRecheckRunning = true
        updatePreferences()
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                val netType = NetworkProfileUtils.currentType(ctx)
                val measured = DohResolver.measureGgcProviders()
                val now = System.currentTimeMillis()
                val prefs = ctx.getPreferences()
                val chosen = measured.selected
                if (chosen != null) {
                    DohResolver.saveAutoSnapshot(prefs, chosen, netType, now)
                } else {
                    val fallback = DohResolver.pickGgcFallbackProvider(measured)
                    DohResolver.saveAutoFallback(prefs, fallback, netType, now)
                }
                measured
            }
            dohRecheckRunning = false
            if (!isAdded) return@launch
            updatePreferences()
            val text = DohResolver.formatProbeReport(requireContext(), report) +
                if (report.selected == null) {
                    "\n\n" + getString(
                        if (report.dohResponded.isNotEmpty()) R.string.doh_recheck_ggc_failed
                        else R.string.doh_recheck_failed
                    )
                } else ""
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.doh_report_title)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.diagnostic_copy) { _, _ ->
                    ClipboardUtils.copy(requireContext(), text, getString(R.string.doh_report_title))
                    Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    private val dnsPresets: List<Pair<String, String>>
        get() = listOf(
            "" to getString(R.string.dns_system),
            "8.8.8.8" to getString(R.string.dns_google),
            "94.140.14.14" to getString(R.string.dns_adguard),
            "1.1.1.1" to getString(R.string.dns_cloudflare),
            "9.9.9.9" to getString(R.string.dns_quad9),
            "185.228.168.9" to getString(R.string.dns_cleanbrowsing),
            "76.76.2.0" to getString(R.string.dns_controld),
            "45.90.28.0" to getString(R.string.dns_nextdns),
            "8.26.56.26" to getString(R.string.dns_comodo),
            "64.6.64.6" to getString(R.string.dns_neustar),
            "77.88.8.8" to getString(R.string.dns_yandex),
        )

    private fun dnsSummary(): String {
        val ip = sharedPreferences?.getStringNotNull("dns_ip", "94.140.14.14") ?: "94.140.14.14"
        val preset = dnsPresets.firstOrNull { it.first == ip } ?: return ip
        val base = if (preset.first.isBlank()) preset.second else "${preset.second} ($ip)"
        return if (ip.trim() == "77.88.8.8") "$base · ${getString(R.string.dns_yandex_warning)}" else base
    }

    private fun showDnsDialog() {
        val context = requireContext()
        val presets = dnsPresets
        val dnsPref = findPreferenceNotNull<EditTextPreference>("dns_ip")

        val progress = AlertDialog.Builder(context)
            .setTitle(getString(R.string.dns_ping_checking))
            .setMessage(getString(R.string.dns_ping_checking_message))
            .setCancelable(false)
            .show()

        viewLifecycleOwner.lifecycleScope.launch {
            val pings = withContext(Dispatchers.IO) {
                presets.map { preset ->
                    async {
                        if (preset.first.isBlank()) null else DnsPingTester.measure(preset.first)
                    }
                }.awaitAll()
            }
            progress.dismiss()
            if (!isAdded) return@launch
            val items = presets.mapIndexed { index, preset ->
                val base = if (preset.first.isBlank()) preset.second
                else "${preset.second} (${preset.first})"
                val ping = pings.getOrNull(index)
                when {
                    preset.first.isBlank() -> base
                    ping != null -> "$base — ${context.getString(R.string.dns_ping_ms, ping)}"
                    else -> "$base — ${context.getString(R.string.dns_ping_no_answer)}"
                }
            } + getString(R.string.dns_custom)

            AlertDialog.Builder(context)
                .setTitle(getString(R.string.dbs_ip_setting))
                .setItems(items.toTypedArray()) { _, which ->
                    if (which < presets.size) {
                        sharedPreferences?.edit { putString("dns_ip", presets[which].first) }
                    } else {
                        onDisplayPreferenceDialog(dnsPref)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        startActivity(intent)
    }

    private fun scheduleTgWsRefresh() {
        val prefs = sharedPreferences ?: return
        uiHandler.postDelayed({ tgWsExt.refreshFromPreferences(prefs) }, 150)
    }

    private fun updateProxyLinkSummary() {
        val prefs = sharedPreferences ?: return
        val tgWsEnabled = prefs.getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)
        val linkPref = findPreferenceNotNull<Preference>("ewenloy_tg_open_proxy_link")
        linkPref.summary = getString(
            if (tgWsEnabled) R.string.ewenloy_tg_open_proxy_summary_ws
            else R.string.ewenloy_tg_open_proxy_summary
        )
    }

    private fun updateTelegramRuntimeStatus() {
        val prefs = sharedPreferences ?: return
        val statusPref = findPreferenceNotNull<Preference>("ewenloy_tg_runtime_status")
        val enabled = prefs.getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)
        val status = prefs.getString(
            EwenloyTgWsServiceExtension.EWENLOY_TG_RUNTIME_STATUS_KEY,
            EwenloyTgWsServiceExtension.TG_STATUS_DISABLED
        ) ?: EwenloyTgWsServiceExtension.TG_STATUS_DISABLED
        val summaryRes = when {
            !enabled -> R.string.tg_ws_status_disabled
            status == EwenloyTgWsServiceExtension.TG_STATUS_WS -> R.string.tg_ws_status_ws
            status == EwenloyTgWsServiceExtension.TG_STATUS_DIRECT -> R.string.tg_ws_status_direct
            else -> R.string.tg_ws_status_idle
        }
        statusPref.summary = getString(summaryRes)
    }

    private fun showDiagnosticsDialog() {
        val ctx = requireContext()
        val tv = TextView(ctx).apply {
            setPadding(40, 30, 40, 30)
            textSize = 13f
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.ewenloy_tg_diagnostics_dialog_title)
            .setView(tv)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        val updater = object : Runnable {
            override fun run() {
                val prefs = sharedPreferences
                val status = prefs?.getString(
                    EwenloyTgWsServiceExtension.EWENLOY_TG_RUNTIME_STATUS_KEY,
                    EwenloyTgWsServiceExtension.TG_STATUS_DISABLED
                ) ?: EwenloyTgWsServiceExtension.TG_STATUS_DISABLED
                val last = prefs?.getString(
                    EwenloyTgWsServiceExtension.EWENLOY_TG_DIAGNOSTICS_KEY,
                    getString(R.string.ewenloy_tg_diagnostics_empty)
                ) ?: getString(R.string.ewenloy_tg_diagnostics_empty)
                tv.text = "status=$status\n$last"
                if (dialog.isShowing) uiHandler.postDelayed(this, 1000)
            }
        }
        dialog.setOnShowListener { uiHandler.post(updater) }
        dialog.setOnDismissListener { uiHandler.removeCallbacks(updater) }
        dialog.show()
    }

    private fun openTelegramProxyLink() {
        val prefs = sharedPreferences ?: return
        TelegramProxyLink.open(requireContext(), prefs)
    }
}
