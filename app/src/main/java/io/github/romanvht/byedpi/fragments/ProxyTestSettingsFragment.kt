package io.github.romanvht.byedpi.fragments

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import androidx.preference.*
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.HostProfilesActivity
import io.github.romanvht.byedpi.utility.*

class ProxyTestSettingsFragment : PreferenceFragmentCompat() {

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            updatePreferences()
        }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.proxy_test_settings, rootKey)

        setupNumberSummary("byedpi_proxytest_delay", R.string.proxytest_delay_desc)
        setupNumberSummary("byedpi_proxytest_requests", R.string.proxytest_requests_desc)
        setupNumberSummary("byedpi_proxytest_limit", R.string.proxytest_limit_desc)
        setupNumberSummary("byedpi_proxytest_timeout", R.string.proxytest_timeout_desc)

        setEditTestPreferenceListenerInt("byedpi_proxytest_delay", 0, 10)
        setEditTestPreferenceListenerInt("byedpi_proxytest_requests", 1, 20)
        setEditTestPreferenceListenerInt("byedpi_proxytest_timeout", 1, 15)
        setEditTestPreferenceListenerInt("byedpi_proxytest_limit", 1, 50)

        setEditTestPreferenceListenerDomain("byedpi_proxytest_sni")

        findPreferenceNotNull<Preference>("host_profiles")
            .setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), HostProfilesActivity::class.java))
                true
            }

        updatePreferences()
    }

    override fun onResume() {
        super.onResume()
        updatePreferences()
        sharedPreferences?.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    override fun onPause() {
        super.onPause()
        sharedPreferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
    }

    private fun updatePreferences() {
        val switchUserCommands = findPreferenceNotNull<SwitchPreference>("byedpi_proxytest_usercommands")
        val textUserCommands = findPreferenceNotNull<EditTextPreference>("byedpi_proxytest_commands")
        val manageDomainLists = findPreferenceNotNull<Preference>("manage_domain_lists")
        val packPreference = findPreferenceNotNull<MultiSelectListPreference>("byedpi_proxytest_packs")
        val hostProfilesPreference = findPreferenceNotNull<Preference>("host_profiles")
        val activeLists = DomainListUtils.getLists(requireContext()).filter { it.isActive }
        val prefs = requireContext().getPreferences()
        val selectedPacks = StrategyPacks.selected(prefs)

        manageDomainLists.summary = if (activeLists.isEmpty()) {
            getString(R.string.domain_lists_summary)
        } else {
            activeLists.joinToString(", ") { it.name }
        }

        if (packPreference.values != selectedPacks) {
            packPreference.values = selectedPacks
        }
        val entries = packPreference.entries
        val values = packPreference.entryValues
        packPreference.summary = entries.indices
            .filter { values.getOrNull(it)?.toString() in selectedPacks }
            .map { entries[it].toString() }
            .joinToString(", ")

        textUserCommands.isEnabled = switchUserCommands.isChecked
        packPreference.isEnabled = !switchUserCommands.isChecked
        hostProfilesPreference.summary = HostProfiles.summary(requireContext())
    }

    private fun setupNumberSummary(key: String, descriptionResId: Int) {
        val pref = findPreference<EditTextPreference>(key) ?: return

        pref.summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
            val value = p.text ?: "—"
            val description = getString(descriptionResId)
            "$value - $description"
        }
    }
}