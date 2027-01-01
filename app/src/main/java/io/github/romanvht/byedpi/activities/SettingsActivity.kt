package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppSettings
import io.github.romanvht.byedpi.fragments.ByeDpiCMDSettingsFragment
import io.github.romanvht.byedpi.fragments.ByeDpiUISettingsFragment
import io.github.romanvht.byedpi.fragments.MainSettingsFragment
import io.github.romanvht.byedpi.utility.SettingsUtils
import io.github.romanvht.byedpi.utility.SettingsUtils.Section
import java.io.File

class SettingsActivity : BaseActivity(), PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {
    private var exportSections = Section.entries.toSet()
    private var pendingExportPassword: String? = null

    /**
     * Переход по `app:fragment` из XML настроек.
     *
     * Без этой реализации нажатие на пункт с привязкой к фрагменту (в том числе
     * «Настройки TG WS Proxy») не открывало ничего вообще.
     *
     * Фрагмент создаём БЕЗ arguments: если передать ключ пункта как rootKey,
     * PreferenceFragmentCompat ищет PreferenceScreen с таким ключом, не находит
     * (в XML корень описан через tag или другой ключ) и падает с
     * IllegalArgumentException — это и был вылет при открытии настроек TG WS.
     */
    override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        val className = pref.fragment ?: return false
        val fragment = try {
            supportFragmentManager.fragmentFactory.instantiate(classLoader, className)
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось открыть экран настроек $className", e)
            Toast.makeText(this, R.string.settings_screen_failed, Toast.LENGTH_SHORT).show()
            return true
        }

        pref.title?.let { supportActionBar?.title = it }
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, fragment)
            .addToBackStack(null)
            .commit()
        return true
    }

    private companion object {
        private const val TAG = "SettingsActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        exportSections = savedInstanceState
            ?.getStringArrayList("export_sections")
            ?.map(Section::valueOf)
            ?.toSet()
            ?: Section.entries.toSet()

        setContentView(R.layout.activity_settings)
        setupToolbar()

        if (savedInstanceState == null) {
            val openFragment = intent.getStringExtra("open_fragment")

            when (openFragment) {
                "cmd" -> {
                    supportFragmentManager
                        .beginTransaction()
                        .replace(R.id.settings, ByeDpiCMDSettingsFragment())
                        .commit()
                }
                "ui" -> {
                    supportFragmentManager
                        .beginTransaction()
                        .replace(R.id.settings, ByeDpiUISettingsFragment())
                        .commit()
                }
                else -> {
                    supportFragmentManager
                        .beginTransaction()
                        .replace(R.id.settings, MainSettingsFragment())
                        .commit()
                }
            }
        }

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            "export_sections",
            ArrayList(exportSections.map { it.name })
        )
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_settings, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> {
            onBackPressedDispatcher.onBackPressed()
            true
        }

        R.id.action_reset_settings -> {
            SettingsUtils.resetSettings(this) {
                recreate()
            }
            true
        }

        R.id.action_export_settings -> {
            showSectionSelectionDialog(
                title = R.string.export_settings,
                availableSections = Section.entries.toSet()
            ) { sections ->
                promptExportPassword(sections)
            }
            true
        }

        R.id.action_import_settings -> {
            openFile(FileActivity.MODE_OPEN)
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private val fileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
        ::handleFileResult
    )

    private fun handleFileResult(result: ActivityResult) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val mode = data.getStringExtra(FileActivity.EXTRA_MODE)
        val uri = data.data
        val path = data.getStringExtra(FileActivity.EXTRA_PATH)
        val file = if (path == null) null else File(path)

        when (mode) {
            FileActivity.MODE_OPEN -> {
                val bytes = when {
                    uri != null -> SettingsUtils.readBackupBytes(this, uri)
                    file != null -> SettingsUtils.readBackupBytes(this, file)
                    else -> null
                } ?: return
                if (SettingsUtils.isEncryptedBackup(bytes)) {
                    promptImportPassword(bytes)
                } else {
                    val json = SettingsUtils.decodeBackupJson(this, bytes) ?: return
                    val settings = SettingsUtils.parseBackupJson(this, json) ?: return
                    handleParsedImport(settings)
                }
            }

            FileActivity.MODE_CREATE -> {
                val password = pendingExportPassword
                pendingExportPassword = null
                val hash = when {
                    uri != null -> SettingsUtils.exportSettings(this, uri, exportSections, password)
                    file != null -> SettingsUtils.exportSettings(this, file, exportSections, password)
                    else -> null
                }
                if (hash != null) {
                    Toast.makeText(
                        this,
                        getString(R.string.backup_exported_sha256, hash),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun promptExportPassword(sections: Set<Section>) {
        val view = layoutInflater.inflate(R.layout.dialog_backup_password, null)
        val input = view.findViewById<EditText>(R.id.et_backup_password)
        view.findViewById<TextView>(R.id.tv_backup_password_note).text =
            getString(R.string.backup_password_note_export)
        input.hint = getString(R.string.backup_password_hint)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.backup_password_title_export)
            .setView(view)
            .setPositiveButton(R.string.backup_password_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = input.text?.toString().orEmpty()
                dialog.dismiss()
                if (password.isEmpty()) {
                    confirmUnencryptedExport(sections)
                } else {
                    exportSections = sections
                    pendingExportPassword = password
                    openFile(FileActivity.MODE_CREATE)
                }
            }
        }
        dialog.show()
    }

    private fun confirmUnencryptedExport(sections: Set<Section>) {
        AlertDialog.Builder(this)
            .setTitle(R.string.backup_no_password_warning_title)
            .setMessage(R.string.backup_no_password_warning_message)
            .setPositiveButton(R.string.backup_no_password_continue) { _, _ ->
                exportSections = sections
                pendingExportPassword = null
                openFile(FileActivity.MODE_CREATE)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptImportPassword(bytes: ByteArray) {
        val view = layoutInflater.inflate(R.layout.dialog_backup_password, null)
        val input = view.findViewById<EditText>(R.id.et_backup_password)
        view.findViewById<TextView>(R.id.tv_backup_password_note).text =
            getString(R.string.backup_password_note_import)
        input.hint = getString(R.string.backup_password_hint)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.backup_password_title_import)
            .setView(view)
            .setPositiveButton(R.string.backup_password_decrypt, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = input.text?.toString().orEmpty()
                if (password.isEmpty()) {
                    input.error = getString(R.string.backup_password_required)
                    return@setOnClickListener
                }
                val json = SettingsUtils.decryptBackup(bytes, password)
                val settings = json?.let { SettingsUtils.parseBackupJson(this, it) }
                if (settings == null) {
                    input.error = getString(R.string.backup_wrong_password)
                } else {
                    dialog.dismiss()
                    handleParsedImport(settings)
                }
            }
        }
        dialog.show()
    }

    private fun handleParsedImport(settings: AppSettings) {
        val availableSections = SettingsUtils.getAvailableSections(settings)
        if (availableSections.isNotEmpty()) {
            showImportDialog(settings, availableSections)
        }
    }

    private fun openFile(mode: String) {
        val intent = Intent(this, FileActivity::class.java)
        intent.putExtra(FileActivity.EXTRA_MODE, mode)
        intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_SETTINGS)
        fileLauncher.launch(intent)
    }

    private fun showImportDialog(settings: AppSettings, availableSections: Set<Section>) {
        showSectionSelectionDialog(
            title = R.string.import_settings,
            availableSections = availableSections
        ) { sections ->
            SettingsUtils.importSettings(this, settings, sections) {
                recreate()
            }
        }
    }

    private fun showSectionSelectionDialog(
        @StringRes title: Int,
        availableSections: Set<Section>,
        onConfirmed: (Set<Section>) -> Unit
    ) {
        val sections = Section.entries.filter { it in availableSections }
        val checkedItems = BooleanArray(sections.size) { true }
        val labels = sections.map { getString(it.label) }.toTypedArray()

        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMultiChoiceItems(labels, checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checkedItems.any { it }
            }
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

            positiveButton.setOnClickListener {
                val selected = sections
                    .filterIndexed { index, _ -> checkedItems[index] }
                    .toSet()

                if (selected.isNotEmpty()) {
                    dialog.dismiss()
                    onConfirmed(selected)
                }
            }

            positiveButton.isEnabled = checkedItems.any { it }
        }

        dialog.show()
    }

    @get:StringRes
    private val Section.label: Int
        get() = when (this) {
            Section.SETTINGS -> R.string.backup_settings
            Section.HISTORY -> R.string.backup_command_history
            Section.APPS -> R.string.backup_selected_apps
            Section.DOMAIN_LISTS -> R.string.backup_domain_lists
        }

}
