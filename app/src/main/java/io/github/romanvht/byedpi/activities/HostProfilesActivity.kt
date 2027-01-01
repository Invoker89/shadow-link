package io.github.romanvht.byedpi.activities

import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.HostProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Управление hostlist-профилями DPI-режима: домены → отдельная группа ciadpi.
 * Применяется при следующем запуске DPI; основная стратегия служит fallback.
 */
class HostProfilesActivity : BaseActivity() {
    private val rules = mutableListOf<HostProfiles.Rule>()
    private lateinit var adapter: RuleAdapter
    private lateinit var listView: ListView
    private lateinit var enabledSwitch: MaterialSwitch

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFromUri(uri)
    }

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) exportToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_host_profiles)
        setupToolbar()
        supportActionBar?.title = getString(R.string.host_profiles_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        rules.clear()
        rules.addAll(HostProfiles.load(this))

        enabledSwitch = findViewById(R.id.switch_host_profiles)
        enabledSwitch.isChecked = HostProfiles.isEnabled(this)
        enabledSwitch.setOnCheckedChangeListener { _, checked ->
            HostProfiles.setEnabled(this, checked)
        }

        adapter = RuleAdapter()
        listView = findViewById(R.id.lv_host_profiles)
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ -> showEditDialog(position) }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(position)
            true
        }

        findViewById<Button>(R.id.btn_add_host_profile).setOnClickListener {
            showEditDialog(null)
        }
        findViewById<Button>(R.id.btn_add_preset_profile).setOnClickListener {
            showPresetPicker()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_host_profiles, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> {
            onBackPressedDispatcher.onBackPressed()
            true
        }
        R.id.action_host_profiles_import -> {
            runCatching {
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }.onFailure {
                Toast.makeText(this, R.string.host_profile_import_failed, Toast.LENGTH_SHORT).show()
            }
            true
        }
        R.id.action_host_profiles_export -> {
            runCatching {
                exportLauncher.launch(EXPORT_FILE_NAME)
            }.onFailure {
                Toast.makeText(this, R.string.host_profile_export_failed, Toast.LENGTH_SHORT).show()
            }
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun showPresetPicker() {
        val presets = HostProfiles.PRESETS
        val labels = presets.map { preset ->
            val hosts = preset.hosts
            val hostSummary = if (hosts.size > 4) {
                hosts.take(4).joinToString(", ") + "…"
            } else {
                hosts.joinToString(", ")
            }
            "${getString(preset.titleRes)}\n$hostSummary"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.host_profile_preset_picker_title)
            .setItems(labels) { _, which ->
                val preset = presets.getOrNull(which) ?: return@setItems
                val title = getString(preset.titleRes)
                if (HostProfiles.addPreset(rules, preset)) {
                    HostProfiles.save(this, rules)
                    HostProfiles.setEnabled(this, true)
                    enabledSwitch.isChecked = true
                    adapter.notifyDataSetChanged()
                    Toast.makeText(
                        this,
                        getString(R.string.host_profile_preset_added, title),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(this, R.string.host_profile_preset_exists, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            if (raw == null) {
                Toast.makeText(
                    this@HostProfilesActivity,
                    R.string.host_profile_import_failed,
                    Toast.LENGTH_SHORT,
                ).show()
                return@launch
            }
            val imported = HostProfiles.parseImport(raw)
            if (imported.isEmpty()) {
                Toast.makeText(
                    this@HostProfilesActivity,
                    R.string.host_profile_import_empty,
                    Toast.LENGTH_SHORT,
                ).show()
                return@launch
            }
            showImportDialog(imported)
        }
    }

    private fun showImportDialog(imported: List<HostProfiles.Rule>) {
        AlertDialog.Builder(this)
            .setTitle(R.string.host_profile_import_title)
            .setMessage(
                getString(R.string.host_profile_import_message, imported.size, rules.size)
            )
            .setPositiveButton(R.string.host_profile_import_replace) { _, _ ->
                rules.clear()
                rules.addAll(imported)
                persistRules()
                Toast.makeText(
                    this,
                    getString(R.string.host_profile_import_done, imported.size),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNeutralButton(R.string.host_profile_import_merge) { _, _ ->
                var added = 0
                imported.forEach { rule ->
                    if (rules.none { existing -> existing.hosts.any { it in rule.hosts } }) {
                        rules.add(rule)
                        added += 1
                    }
                }
                if (added > 0) {
                    persistRules()
                    Toast.makeText(
                        this,
                        getString(R.string.host_profile_import_merged, added, imported.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(this, R.string.host_profile_import_all_exist, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportToUri(uri: Uri) {
        lifecycleScope.launch {
            val json = HostProfiles.exportJson(rules, HostProfiles.isEnabled(this@HostProfilesActivity))
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "w")?.bufferedWriter()?.use { writer ->
                        writer.write(json)
                    } ?: error("output stream unavailable")
                }.isSuccess
            }
            Toast.makeText(
                this@HostProfilesActivity,
                if (saved) R.string.host_profile_export_done else R.string.host_profile_export_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun persistRules() {
        HostProfiles.save(this, rules)
        adapter.notifyDataSetChanged()
    }

    private fun showEditDialog(editIndex: Int?) {
        val view = layoutInflater.inflate(R.layout.dialog_host_profile, null)
        val etHosts = view.findViewById<EditText>(R.id.et_host_profile_hosts)
        val etCommand = view.findViewById<EditText>(R.id.et_host_profile_command)
        if (editIndex != null) {
            val rule = rules[editIndex]
            etHosts.setText(rule.hosts.joinToString(", "))
            etCommand.setText(rule.command)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(
                if (editIndex == null) R.string.host_profile_add_title
                else R.string.host_profile_edit_title
            )
            .setView(view)
            .setPositiveButton(R.string.host_profile_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val hosts = HostProfiles.splitHosts(etHosts.text?.toString().orEmpty())
                if (hosts.isEmpty()) {
                    etHosts.error = getString(R.string.host_profile_hosts_required)
                    return@setOnClickListener
                }
                val command = etCommand.text?.toString().orEmpty().trim()
                when (HostProfiles.validateCommand(command)) {
                    "empty" -> {
                        etCommand.error = getString(R.string.host_profile_command_required)
                    }
                    "group_marker" -> {
                        etCommand.error = getString(R.string.host_profile_command_single_group)
                    }
                    else -> {
                        val rule = HostProfiles.Rule(hosts, command)
                        if (editIndex == null) rules.add(rule) else rules[editIndex] = rule
                        persistRules()
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDelete(position: Int) {
        val rule = rules.getOrNull(position) ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.host_profile_delete_title)
            .setMessage(
                getString(
                    R.string.host_profile_delete_message,
                    rule.hosts.joinToString(", "),
                )
            )
            .setPositiveButton(R.string.host_profile_delete) { _, _ ->
                if (position in rules.indices) {
                    rules.removeAt(position)
                    persistRules()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private inner class RuleAdapter : BaseAdapter() {
        override fun getCount(): Int = rules.size
        override fun getItem(position: Int): Any = rules[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_host_profile, parent, false)
            val rule = rules[position]
            view.findViewById<TextView>(R.id.tv_host_profile_hosts).text =
                rule.hosts.joinToString(", ")
            view.findViewById<TextView>(R.id.tv_host_profile_command).text = rule.command
            return view
        }
    }

    companion object {
        private const val EXPORT_FILE_NAME = "shadow-link-host-profiles.json"
    }
}
