package io.github.romanvht.byedpi.activities

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.HostProfiles

/**
 * Управление hostlist-профилями DPI-режима: домены → отдельная группа ciadpi.
 * Применяется при следующем запуске DPI; основная стратегия служит fallback.
 */
class HostProfilesActivity : BaseActivity() {
    private val rules = mutableListOf<HostProfiles.Rule>()
    private lateinit var adapter: RuleAdapter
    private lateinit var listView: ListView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_host_profiles)
        setupToolbar()
        supportActionBar?.title = getString(R.string.host_profiles_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        rules.clear()
        rules.addAll(HostProfiles.load(this))

        val switch = findViewById<MaterialSwitch>(R.id.switch_host_profiles)
        switch.isChecked = HostProfiles.isEnabled(this)
        switch.setOnCheckedChangeListener { _, checked ->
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
        findViewById<Button>(R.id.btn_add_opencode_profile).setOnClickListener {
            if (HostProfiles.addOpenCodePreset(rules)) {
                HostProfiles.save(this, rules)
                HostProfiles.setEnabled(this, true)
                switch.isChecked = true
                adapter.notifyDataSetChanged()
                Toast.makeText(this, R.string.host_profile_opencode_added, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.host_profile_opencode_exists, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> {
            onBackPressedDispatcher.onBackPressed()
            true
        }
        else -> super.onOptionsItemSelected(item)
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
                        HostProfiles.save(this, rules)
                        adapter.notifyDataSetChanged()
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
                    HostProfiles.save(this, rules)
                    adapter.notifyDataSetChanged()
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
}
