package com.faqxd.livesub.android

import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Filter
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.faqxd.livesub.android.data.AppSettings
import com.faqxd.livesub.android.data.CaptionMode
import com.faqxd.livesub.android.data.Languages
import com.faqxd.livesub.android.service.LiveTranslateService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Port of `settings_window.py:SettingsDialog`.
 *
 * MVP: a single scrollable form with the same sections as the Windows version
 * (Connection / Audio / Appearance / Advanced).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: AppSettings

    /** Languages picked in the pickers but not yet saved; null = unchanged. */
    private var pickedLanguage: String? = null
    private var pickedPairLanguage: String? = null
    /** App picked for system-audio capture but not yet saved ("" = all); null = unchanged. */
    private var pickedCapturePackage: String? = null

    private lateinit var apiKeyEdit: EditText
    private lateinit var showKeyBtn: Button
    private lateinit var apiBaseEdit: EditText
    private lateinit var langPicker: MaterialAutoCompleteTextView
    private lateinit var pairLangPicker: MaterialAutoCompleteTextView
    private lateinit var autoTwoWayCheck: CheckBox
    private lateinit var autoTwoWayHint: View
    private lateinit var sourceSpinner: Spinner
    private lateinit var captureAppRow: View
    private lateinit var captureAppBtn: Button
    private lateinit var captureAppHint: View
    private lateinit var volumeSlider: SeekBar
    private lateinit var echoCheck: CheckBox
    private lateinit var echoSameLangCheck: CheckBox
    private lateinit var fontSlider: SeekBar
    private lateinit var opacitySlider: SeekBar
    private lateinit var captionModeSpinner: Spinner
    private lateinit var latestOnlyCheck: CheckBox
    private lateinit var latestCountLabel: TextView
    private lateinit var latestCountSpinner: Spinner
    private lateinit var modelEdit: EditText
    private lateinit var testConnBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        title = getString(R.string.settings_title)

        settings = AppSettings.load(this)
        bindViews()
        populateViews()
    }

    private fun bindViews() {
        apiKeyEdit = findViewById(R.id.apiKeyEdit)
        showKeyBtn = findViewById(R.id.showKeyBtn)
        apiBaseEdit = findViewById(R.id.apiBaseEdit)
        langPicker = findViewById(R.id.langPicker)
        pairLangPicker = findViewById(R.id.pairLangPicker)
        autoTwoWayCheck = findViewById(R.id.autoTwoWayCheck)
        autoTwoWayHint = findViewById(R.id.autoTwoWayHint)
        sourceSpinner = findViewById(R.id.sourceSpinner)
        captureAppRow = findViewById(R.id.captureAppRow)
        captureAppBtn = findViewById(R.id.captureAppBtn)
        captureAppHint = findViewById(R.id.captureAppHint)
        volumeSlider = findViewById(R.id.volumeSlider)
        echoCheck = findViewById(R.id.echoCheck)
        echoSameLangCheck = findViewById(R.id.echoSameLangCheck)
        fontSlider = findViewById(R.id.fontSlider)
        opacitySlider = findViewById(R.id.opacitySlider)
        captionModeSpinner = findViewById(R.id.captionModeSpinner)
        latestOnlyCheck = findViewById(R.id.latestOnlyCheck)
        latestCountLabel = findViewById(R.id.latestCountLabel)
        latestCountSpinner = findViewById(R.id.latestCountSpinner)
        modelEdit = findViewById(R.id.modelEdit)
        testConnBtn = findViewById(R.id.testConnBtn)

        showKeyBtn.setOnClickListener {
            val showing = apiKeyEdit.inputType and InputType.TYPE_MASK_VARIATION !=
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (showing) {
                apiKeyEdit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                showKeyBtn.text = getString(R.string.show)
            } else {
                apiKeyEdit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                showKeyBtn.text = getString(R.string.hide)
            }
        }

        // Leaving (back button or gesture) asks what to do with changes.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                leave()
            }
        })

        testConnBtn.setOnClickListener {
            val apiKey = apiKeyEdit.text.toString().trim()
            if (apiKey.isBlank()) {
                apiKeyEdit.error = getString(R.string.err_no_api_key)
                return@setOnClickListener
            }
            apiKeyEdit.error = null
            val base = apiBaseEdit.text.toString().trim().ifBlank { AppSettings.DEFAULT_API_BASE }
            val model = modelEdit.text.toString().trim().ifBlank { AppSettings.DEFAULT_LIVE_MODEL }
            testConnBtn.isEnabled = false
            testConnBtn.text = getString(R.string.testing_connection)
            // Probe on a worker thread; toast the outcome on the main thread.
            Thread {
                val result = ConnectionTester.test(apiKey, base, model)
                runOnUiThread {
                    testConnBtn.isEnabled = true
                    testConnBtn.text = getString(R.string.test_connection)
                    val message = when (result) {
                        is ConnectionTester.Result.Ok -> getString(R.string.test_ok)
                        is ConnectionTester.Result.Failed ->
                            getString(R.string.test_failed, result.detail)
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }.start()
        }
    }

    /**
     * Validate the API base URL. Blank means "use the default". Otherwise
     * only https:// or wss:// is accepted (Android's cleartext policy blocks
     * plain http/ws anyway), and the host part must be non-empty.
     *
     * @return an error message, or null when the value is acceptable.
     */
    private fun validateApiBase(raw: String): String? {
        val value = raw.trim()
        if (value.isBlank()) return null
        val hasScheme = value.startsWith("https://") || value.startsWith("wss://")
        val host = value
            .substringAfter("://", missingDelimiterValue = "")
            .substringBefore('/')
            .substringBefore('?')
            .trim()
        return if (hasScheme && host.isNotEmpty()) null else getString(R.string.api_base_invalid)
    }

    /**
     * Searchable language picker. Tapping the field shows the FULL list
     * (the filter is reset to empty); typing filters by name or code — the
     * code is embedded in each row so "pt-BR" finds Portuguese (Brazil).
     * [current] gives the code whose name the field shows; [onPicked]
     * receives a chosen code. With [noneLabel] the list starts with that
     * row, which picks "" (no language).
     */
    private fun setupLanguagePicker(
        picker: MaterialAutoCompleteTextView,
        current: () -> String,
        noneLabel: String? = null,
        onPicked: (String) -> Unit,
    ) {
        // Each row: the language's own name, its English name and the code,
        // so searching works with any of them.
        val rows = Languages.ALL.map { "${Languages.displayNameFor(it.code)}  (${it.code})" }
        val adapter = LanguageAdapter(this, if (noneLabel != null) listOf(noneLabel) + rows else rows)
        fun label(code: String): String =
            if (code.isEmpty() && noneLabel != null) noneLabel else Languages.displayNameFor(code)
        picker.setAdapter(adapter)
        picker.setText(label(current()), false)
        // Tap = open the full list; free typing filters as usual. The first
        // tap on an unfocused editable only grants focus (and opens the
        // IME) without firing onClick, so focus opens the list as well.
        val showFullList = Filter.FilterListener { _ -> picker.showDropDown() }
        picker.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) adapter.filter.filter("", showFullList)
        }
        picker.setOnClickListener { adapter.filter.filter("", showFullList) }
        // Leaving without picking restores the current selection label.
        picker.setOnDismissListener { picker.setText(label(current()), false) }
        picker.setOnItemClickListener { _, _, position, _ ->
            val item = picker.adapter.getItem(position) as? String ?: return@setOnItemClickListener
            val code = if (item == noneLabel) {
                ""
            } else {
                item.substringAfterLast('(').removeSuffix(")").trim()
                    .takeIf { c -> Languages.ALL.any { it.code == c } }
                    ?: return@setOnItemClickListener
            }
            onPicked(code)
            picker.setText(label(code), false)
        }
    }

    private fun populateViews() {
        apiKeyEdit.setText(settings.apiKey)
        apiBaseEdit.setText(settings.apiBase)
        if (apiBaseEdit.text.isBlank()) apiBaseEdit.hint = AppSettings.DEFAULT_API_BASE

        setupLanguagePicker(langPicker, { pickedLanguage ?: settings.targetLanguage }) {
            pickedLanguage = it
            updateTwoWayControls()
        }
        setupLanguagePicker(
            pairLangPicker,
            { pickedPairLanguage ?: settings.pairLanguage },
            noneLabel = getString(R.string.pair_language_none),
        ) {
            pickedPairLanguage = it
            updateTwoWayControls()
        }

        // Loopback capture exists only on Android 10+; don't offer it on
        // older systems (AppSettings also normalizes a stale "system").
        val supportsSystemAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        sourceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            if (supportsSystemAudio) {
                listOf(getString(R.string.audio_source_mic), getString(R.string.audio_source_system))
            } else {
                listOf(getString(R.string.audio_source_mic))
            }
        )
        sourceSpinner.setSelection(
            if (supportsSystemAudio && settings.audioSource == "system") 1 else 0
        )
        // The capture scope only applies to system audio.
        sourceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                setCaptureAppVisible(position == 1)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        setCaptureAppVisible(sourceSpinner.selectedItemPosition == 1)
        captureAppBtn.text = captureAppLabel(pickedCapturePackage ?: settings.capturePackage)
        captureAppBtn.setOnClickListener { pickCaptureApp() }

        volumeSlider.progress = (settings.playbackVolume * 100).roundToInt()
        echoCheck.isChecked = settings.playTranslation
        echoSameLangCheck.isChecked = settings.echoTargetLanguage
        autoTwoWayCheck.isChecked = settings.autoTwoWay
        autoTwoWayCheck.setOnCheckedChangeListener { _, _ -> updateTwoWayControls() }
        updateTwoWayControls()
        // Range 14..60, so shift by 14
        fontSlider.progress = (settings.fontSize - 14).coerceIn(0, 46)
        opacitySlider.progress = (settings.bgOpacity * 100).roundToInt()
        // Entries follow CaptionMode's declaration order.
        captionModeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            CaptionMode.values().map { mode ->
                getString(
                    when (mode) {
                        CaptionMode.TRANSLATION -> R.string.caption_mode_translation
                        CaptionMode.BOTH -> R.string.caption_mode_both
                        CaptionMode.ORIGINAL -> R.string.caption_mode_original
                    }
                )
            },
        )
        captionModeSpinner.setSelection(settings.captionMode.ordinal)
        latestOnlyCheck.isChecked = settings.showLatestOnly
        latestCountSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            (1..AppSettings.MAX_LATEST_SENTENCES).map { it.toString() },
        )
        latestCountSpinner.setSelection(settings.latestSentenceCount - 1)
        // The count only matters in latest-only mode.
        setLatestCountEnabled(settings.showLatestOnly)
        latestOnlyCheck.setOnCheckedChangeListener { _, checked -> setLatestCountEnabled(checked) }
        modelEdit.setText(settings.liveModel)
        // UI language: Android 13+ keeps a per-app choice in its own settings
        // page (offered languages: res/xml/locales_config.xml); older
        // systems follow the system language.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findViewById<View>(R.id.appLanguageRow).visibility = View.VISIBLE
            findViewById<Button>(R.id.appLanguageBtn).apply {
                text = appLanguageLabel()
                setOnClickListener { openAppLanguageSettings() }
            }
        }
    }

    /** The per-app UI language, or "Follow system" when none is chosen. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun appLanguageLabel(): String {
        val locales = getSystemService(LocaleManager::class.java).applicationLocales
        if (locales.isEmpty) return getString(R.string.app_language_system)
        val locale = locales.get(0)
        return locale.getDisplayName(locale)
    }

    /** The system's per-app language page; the app's details page if a ROM lacks it. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun openAppLanguageSettings() {
        val uri = Uri.fromParts("package", packageName, null)
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS, uri))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
        }
    }

    /** Write the form's values into [s]; fields the form doesn't edit stay as they are. */
    private fun applyFromUi(s: AppSettings) {
        s.apiKey = apiKeyEdit.text.toString().trim()
        s.apiBase = apiBaseEdit.text.toString().trim().ifBlank { AppSettings.DEFAULT_API_BASE }
        // targetLanguage only changes when a picker row was selected;
        // free-typed text that matches nothing is ignored.
        pickedLanguage?.let { s.targetLanguage = it }
        pickedPairLanguage?.let { s.pairLanguage = it }
        s.autoTwoWay = autoTwoWayCheck.isChecked
        // Without a two-way pair there is no direction; start a new pair
        // from its first direction (output = target language).
        if (!s.canToggleDirection) s.liveDirection = "a2b"
        s.audioSource = if (sourceSpinner.selectedItemPosition == 1) "system" else "mic"
        pickedCapturePackage?.let { s.capturePackage = it }
        s.playbackVolume = volumeSlider.progress / 100f
        s.playTranslation = echoCheck.isChecked
        s.echoTargetLanguage = echoSameLangCheck.isChecked
        s.fontSize = (fontSlider.progress + 14).coerceIn(14, 60)
        s.bgOpacity = opacitySlider.progress / 100f
        s.captionMode = CaptionMode.values()[captionModeSpinner.selectedItemPosition]
        s.showLatestOnly = latestOnlyCheck.isChecked
        s.latestSentenceCount = latestCountSpinner.selectedItemPosition + 1
        s.liveModel = modelEdit.text.toString().trim()
            .ifBlank { AppSettings.DEFAULT_LIVE_MODEL }
    }

    /**
     * The values this form edits, the way it shows them, so that opening
     * and leaving it unchanged compares equal. Fields outside the form
     * (direction, overlay geometry) are left out on purpose.
     */
    private fun formValues(s: AppSettings): List<Any> = listOf(
        s.apiKey.trim(),
        s.apiBase.trim().ifBlank { AppSettings.DEFAULT_API_BASE },
        AppSettings.normalizeTargetLanguage(s.targetLanguage),
        s.normalizedPairLanguage ?: "",
        s.autoTwoWay,
        s.audioSource,
        s.capturePackage,
        (s.playbackVolume * 100).roundToInt(),
        s.playTranslation,
        s.echoTargetLanguage,
        s.fontSize.coerceIn(14, 60),
        (s.bgOpacity * 100).roundToInt(),
        s.captionMode,
        s.showLatestOnly,
        s.latestSentenceCount,
        s.liveModel.trim().ifBlank { AppSettings.DEFAULT_LIVE_MODEL },
    )

    /**
     * Back (button or gesture): leave right away if nothing changed, else
     * ask whether to apply the changes, discard them, or keep editing.
     * Compared against the latest saved settings, like [applyAndFinish].
     */
    private fun leave() {
        val saved = AppSettings.load(this)
        val edited = saved.copy().also { applyFromUi(it) }
        if (formValues(edited) == formValues(saved)) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_unsaved_title)
            .setPositiveButton(R.string.settings_apply) { _, _ -> applyAndFinish() }
            .setNegativeButton(R.string.settings_discard) { _, _ -> finish() }
            .setNeutralButton(R.string.settings_keep_editing, null)
            .show()
    }

    /** Save the form and leave; a bad base URL keeps the page open with the error shown. */
    private fun applyAndFinish() {
        // Reject a bad base URL before touching anything else.
        val apiBaseError = validateApiBase(apiBaseEdit.text.toString())
        if (apiBaseError != null) {
            apiBaseEdit.error = apiBaseError
            apiBaseEdit.requestFocus()
            return
        }
        apiBaseEdit.error = null
        // Start from the latest persisted values, not the onCreate
        // snapshot: fields this form doesn't edit (direction, toggled from
        // the overlay meanwhile) must not be reverted. The same baseline
        // decides whether the running pipeline needs a hot restart
        // (mirrors `settings_window.py:SettingsDialog` →
        // `main.py:open_settings`).
        val prev = AppSettings.load(this)
        val next = prev.copy().also { applyFromUi(it) }
        next.save(this)
        settings = next

        // Playback, volume and appearance apply live through the
        // service's prefs listener; only these need a new session.
        // The languages the model translates into matter, not which
        // field produced them (target, or the pair language in b2a).
        val affectsPipeline = prev.apiKey != next.apiKey ||
            prev.apiBase != next.apiBase ||
            prev.sessionTargets != next.sessionTargets ||
            prev.isAutoTwoWay != next.isAutoTwoWay ||
            prev.audioSource != next.audioSource ||
            prev.capturePackage != next.capturePackage ||
            prev.echoTargetLanguage != next.echoTargetLanguage ||
            prev.liveModel != next.liveModel

        if (affectsPipeline && LiveTranslateService.isPipelineRunning()) {
            // Forward a restart intent to the service. The service is
            // already in the foreground while the pipeline is active.
            // Do not start it only to deliver a no-op restart command:
            // Android 8+ requires startForegroundService callers to
            // promote the service quickly, which ACTION_RESTART does
            // not do when no pipeline is running.
            ContextCompat.startForegroundService(
                this,
                LiveTranslateService.restartIntent(this)
            )
        }

        setResult(RESULT_OK)
        finish()
    }

    /**
     * The two-way switch needs a pair of two different languages; while it
     * is on, same-language repeats are off whatever their box says.
     */
    private fun updateTwoWayControls() {
        val target = AppSettings.normalizeTargetLanguage(pickedLanguage ?: settings.targetLanguage)
        val pair = (pickedPairLanguage ?: settings.pairLanguage)
            .takeIf { it.isNotBlank() }
            ?.let { AppSettings.normalizeTargetLanguage(it) }
        val hasPair = pair != null && pair != target
        autoTwoWayCheck.isEnabled = hasPair
        autoTwoWayHint.alpha = if (hasPair) 1f else 0.4f
        echoSameLangCheck.isEnabled = !(hasPair && autoTwoWayCheck.isChecked)
    }

    private fun setCaptureAppVisible(visible: Boolean) {
        val visibility = if (visible) View.VISIBLE else View.GONE
        captureAppRow.visibility = visibility
        captureAppHint.visibility = visibility
    }

    /** An app the capture can be limited to; "" stands for all apps. */
    private class AppChoice(val packageName: String, val label: String, val icon: Drawable?) {
        override fun toString(): String = label
    }

    /** Button text for the capture scope [packageName] ("" = all apps). */
    private fun captureAppLabel(packageName: String): String {
        if (packageName.isEmpty()) return getString(R.string.capture_all_apps)
        return try {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(packageName, 0).loadLabel(packageManager).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            getString(R.string.capture_app_not_installed, packageName)
        }
    }

    /** Apps with a launcher icon, except this one, by name. Slow: off the main thread. */
    private fun launchableApps(): List<AppChoice> {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != packageName }
            .map { AppChoice(it.packageName, it.loadLabel(pm).toString(), it.loadIcon(pm)) }
            .sortedBy { it.label.lowercase() }
    }

    /** Pick all apps or the one app whose playback system audio captures. */
    private fun pickCaptureApp() {
        captureAppBtn.isEnabled = false
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.Default) { launchableApps() }
            captureAppBtn.isEnabled = true
            val choices = listOf(AppChoice("", getString(R.string.capture_all_apps), null)) + apps
            val density = resources.displayMetrics.density
            val iconSize = (32 * density).toInt()
            val adapter = object : ArrayAdapter<AppChoice>(
                this@SettingsActivity, android.R.layout.select_dialog_item, choices,
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = super.getView(position, convertView, parent) as TextView
                    val icon = getItem(position)?.icon?.mutate()?.apply { setBounds(0, 0, iconSize, iconSize) }
                    row.setCompoundDrawablesRelative(icon, null, null, null)
                    row.compoundDrawablePadding = (12 * density).toInt()
                    return row
                }
            }
            MaterialAlertDialogBuilder(this@SettingsActivity)
                .setTitle(R.string.capture_pick_title)
                .setAdapter(adapter) { _, which ->
                    val picked = choices[which].packageName
                    pickedCapturePackage = picked
                    captureAppBtn.text = captureAppLabel(picked)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun setLatestCountEnabled(enabled: Boolean) {
        latestCountLabel.isEnabled = enabled
        latestCountSpinner.isEnabled = enabled
        latestCountLabel.alpha = if (enabled) 1f else 0.4f
    }

    override fun onSupportNavigateUp(): Boolean {
        // No action bar today; should one come back, its up arrow must ask
        // about unsaved changes like the back button does.
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /**
     * Dropdown model for the language picker: an empty query lists every
     * language; a non-empty one filters by name or code (case-insensitive).
     */
    private class LanguageAdapter(
        context: Context,
        private val items: List<String>,
    ) : ArrayAdapter<String>(context, android.R.layout.simple_dropdown_item_1line) {

        private val filter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val query = constraint?.toString()?.trim()?.lowercase().orEmpty()
                val matches = if (query.isEmpty()) {
                    items
                } else {
                    items.filter { it.lowercase().contains(query) }
                }
                return FilterResults().apply { values = matches; count = matches.size }
            }
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                @Suppress("UNCHECKED_CAST")
                val matches = results?.values as? List<String> ?: emptyList()
                setNotifyOnChange(false)
                clear()
                addAll(matches)
                notifyDataSetChanged()
            }
        }

        override fun getFilter(): Filter = filter
    }
}
