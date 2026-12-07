package com.faqxd.livesub.android.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit

/** What the caption areas show; persisted by [key]. */
enum class CaptionMode(val key: String) {
    /** Translation only. */
    TRANSLATION("translation"),
    /** Translation on top, original transcript below. */
    BOTH("both"),
    /** Original (source-language) transcript only, in the main caption style. */
    ORIGINAL("original");

    /** The mode after this one, for the overlay's cycle button. */
    fun next(): CaptionMode = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromKey(key: String?): CaptionMode? = values().firstOrNull { it.key == key }
    }
}

/**
 * Persisted application settings.
 *
 * Direct port of `settings.py:AppSettings`. Stored in `SharedPreferences`
 * (`gemini-live-translate.json` equivalent on Android is the prefs file
 * `livebuddy_settings`).
 *
 * Properties:
 *  - apiKey              — Google Gemini API key (stored plaintext, like the
 *                          Windows version; users on rooted devices can read it).
 *  - apiBase             — Override for the API base URL (proxy / regional mirror).
 *  - targetLanguage      — BCP-47 code, e.g. "zh-CN", "es", "ja".
 *  - audioSource         — "mic" or "system" (loopback via MediaProjection).
 *  - capturePackage      — System audio only: the one app whose playback is
 *                          captured (package name), or "" for all apps.
 *  - fontSize            — Caption font size in sp.
 *  - bgOpacity           — 0..1 background alpha for the overlay card.
 *  - playTranslation     — Whether to play the translated audio locally.
 *  - echoTargetLanguage  — Whether the model also repeats input that is
 *                          already in the target language (API field).
 *  - playbackVolume      — 0..1 playback volume.
 *  - captionMode         — Translation only, both, or the source-language
 *                          transcript only ([CaptionMode]).
 *  - showLatestOnly      — Whether the overlay shows only the newest caption
 *                          (current sentence) instead of the full history.
 *  - latestSentenceCount — Sentences shown in latest-only mode (1..3).
 *  - liveModel           — Gemini Live model override.
 *  - pairLanguage        — Other language of a two-way conversation, or ""
 *                          for one-way translation (no direction swap).
 *  - liveDirection       — Two-way only: "a2b" outputs the target language,
 *                          "b2a" outputs the pair language.
 *  - autoTwoWay          — Two-way only: translate both ways at once, one
 *                          Live session per output language, instead of
 *                          swapping the direction by hand.
 */
data class AppSettings(
    var apiKey: String = "",
    var apiBase: String = DEFAULT_API_BASE,
    var targetLanguage: String = "zh-CN",
    var audioSource: String = "mic",
    var capturePackage: String = "",
    var fontSize: Int = 16,
    var bgOpacity: Float = 0.6f,
    var playTranslation: Boolean = false,
    var echoTargetLanguage: Boolean = false,
    var playbackVolume: Float = 0.8f,
    var captionMode: CaptionMode = CaptionMode.TRANSLATION,
    var showLatestOnly: Boolean = false,
    var latestSentenceCount: Int = 1,
    var liveModel: String = DEFAULT_LIVE_MODEL,
    var pairLanguage: String = "",
    var liveDirection: String = "a2b",
    var autoTwoWay: Boolean = false,
    // Persisted overlay geometry in WindowManager px; MIN_VALUE = unset.
    var overlayX: Int = Int.MIN_VALUE,
    var overlayY: Int = Int.MIN_VALUE,
    var overlayWidth: Int = Int.MIN_VALUE,
    var overlayHeight: Int = Int.MIN_VALUE,
) {
    val normalizedTargetLanguage: String
        get() = normalizeTargetLanguage(targetLanguage)

    /** The two-way pair language, or null for one-way translation. */
    val normalizedPairLanguage: String?
        get() = pairLanguage.takeIf { it.isNotBlank() }?.let { normalizeTargetLanguage(it) }

    /** The language the model translates into for the current direction. */
    val effectiveTargetLanguage: String
        get() = normalizedPairLanguage
            ?.takeIf { liveDirection == "b2a" && canToggleDirection }
            ?: normalizedTargetLanguage

    /**
     * Whether the direction swap exists: only for a two-way pair of two
     * different languages. One-way translation just has an output language.
     */
    val canToggleDirection: Boolean
        get() = normalizedPairLanguage.let { it != null && it != normalizedTargetLanguage }

    /** Both directions at once (two sessions); needs a two-way pair. */
    val isAutoTwoWay: Boolean
        get() = autoTwoWay && canToggleDirection

    /** Whether the ⇄ swap is offered: a two-way pair translated one way at a time. */
    val canSwapDirection: Boolean
        get() = canToggleDirection && !autoTwoWay

    /**
     * Output language of each Live session: just the current direction's,
     * or in automatic two-way mode the target language and then the pair
     * language.
     */
    val sessionTargets: List<String>
        get() = if (isAutoTwoWay) {
            listOfNotNull(normalizedTargetLanguage, normalizedPairLanguage)
        } else {
            listOf(effectiveTargetLanguage)
        }

    /** Flip Live direction (a2b ↔ b2a) in place. */
    fun toggleDirection() {
        liveDirection = if (liveDirection == "b2a") "a2b" else "b2a"
    }

    /**
     * Human-readable direction badge shared by the main screen, the overlay
     * and the minimized pill: "中 → EN" (or reversed) for a two-way pair,
     * "中 ⇄ EN" when both ways run at once, or just "→ EN" for one-way
     * translation, whatever the source.
     */
    fun directionLabel(): String {
        val targetName = Languages.shortNameFor(normalizedTargetLanguage)
        val pair = normalizedPairLanguage
        if (pair == null || !canToggleDirection) return "→ $targetName"
        val pairName = Languages.shortNameFor(pair)
        if (autoTwoWay) return "$targetName ⇄ $pairName"
        return if (liveDirection == "b2a") "$targetName → $pairName" else "$pairName → $targetName"
    }

    companion object {
        const val DEFAULT_API_BASE = "https://generativelanguage.googleapis.com"
        const val SIMPLIFIED_CHINESE = "zh-CN"
        const val DEFAULT_LIVE_MODEL = "gemini-4-live-translate"
        /** The default before [DEFAULT_LIVE_MODEL]; see [migrateLiveModel]. */
        private const val PREVIOUS_DEFAULT_LIVE_MODEL = "gemini-3.5-live-translate-preview"
        /**
         * Version mark written by [save]; prefs without one read as 0.
         *  - 1: saved by a build whose default model is Gemini 4.
         */
        private const val SETTINGS_VERSION = 1
        /** Upper bound of [latestSentenceCount]. */
        const val MAX_LATEST_SENTENCES = 3
        private const val PREFS_NAME = "livebuddy_settings"

        /** Backing preferences file for [load] / [save]; also for change listeners. */
        fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun load(context: Context): AppSettings {
            val prefs = prefs(context)
            val oldMode = prefs.getString("mode", "live") ?: "live"
            val rawTargetLanguage = prefs.getString("target_language", SIMPLIFIED_CHINESE)
                ?: SIMPLIFIED_CHINESE
            val migratedTargetLanguage = when (oldMode) {
                "bili_zh_en" -> "en"
                "bili_zh_jp" -> "ja"
                else -> rawTargetLanguage
            }
            val oldBiliModel = prefs.getString("bili_model", null)
            val rawLiveModel = prefs.getString(
                "live_model",
                oldBiliModel ?: DEFAULT_LIVE_MODEL,
            ) ?: DEFAULT_LIVE_MODEL
            val rawDirection = prefs.getString(
                "live_direction",
                prefs.getString("bili_direction", "a2b"),
            ) ?: "a2b"
            // Migrate older defaults that may have been persisted on a
            // previous install (see migrateLiveModel).
            val liveModel = migrateLiveModel(rawLiveModel, prefs.getInt("settings_version", 0))
            // AudioPlaybackCapture exists only on Android 10+ (API 29); an
            // old persisted "system" value would crash the pipeline, so
            // normalize to the microphone on older systems.
            val audioSource = prefs.getString("audio_source", "mic") ?: "mic"
            return AppSettings(
                apiKey = prefs.getString("api_key", "") ?: "",
                apiBase = prefs.getString("api_base", DEFAULT_API_BASE) ?: DEFAULT_API_BASE,
                targetLanguage = normalizeTargetLanguage(migratedTargetLanguage),
                audioSource = if (
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && audioSource == "system"
                ) "mic" else audioSource,
                capturePackage = prefs.getString("capture_package", "") ?: "",
                fontSize = prefs.getInt("font_size", 16),
                bgOpacity = prefs.getFloat("bg_opacity", 0.6f),
                // "echo_target" historically controlled both local playback
                // and the API's same-language echo. It now feeds
                // playTranslation only; the API flag moved to its own key.
                playTranslation = prefs.getBoolean("echo_target", false),
                echoTargetLanguage = prefs.getBoolean("echo_same_language", false),
                playbackVolume = prefs.getFloat("playback_volume", 0.8f),
                // "show_original" (a boolean) predates the three-way mode.
                captionMode = CaptionMode.fromKey(prefs.getString("caption_mode", null))
                    ?: if (prefs.getBoolean("show_original", false)) CaptionMode.BOTH
                    else CaptionMode.TRANSLATION,
                showLatestOnly = prefs.getBoolean("latest_only", false),
                latestSentenceCount = prefs.getInt("latest_sentence_count", 1)
                    .coerceIn(1, MAX_LATEST_SENTENCES),
                liveModel = liveModel,
                // One-way unless a pair language is set. Before this setting
                // existed a target other than Simplified Chinese was always
                // swappable with it; saved setups keep that pair.
                pairLanguage = prefs.getString("pair_language", null)
                    ?: if (prefs.contains("target_language") &&
                        normalizeTargetLanguage(migratedTargetLanguage) != SIMPLIFIED_CHINESE
                    ) SIMPLIFIED_CHINESE else "",
                liveDirection = normalizeDirection(rawDirection),
                autoTwoWay = prefs.getBoolean("auto_two_way", false),
                overlayX = prefs.getInt("overlay_x", Int.MIN_VALUE),
                overlayY = prefs.getInt("overlay_y", Int.MIN_VALUE),
                overlayWidth = prefs.getInt("overlay_width", Int.MIN_VALUE),
                overlayHeight = prefs.getInt("overlay_height", Int.MIN_VALUE),
            )
        }

        /**
         * Map deprecated/legacy model strings to their current
         * equivalents. Returns the input unchanged if no migration is
         * needed. [settingsVersion] is the stored [SETTINGS_VERSION] mark.
         */
        private fun migrateLiveModel(raw: String, settingsVersion: Int): String {
            val model = raw.trim()
            return when (model) {
                // Model names that were temporarily shipped as defaults but
                // don't exist on the API. Migrate to the current default.
                "gemini-3-flash-live",
                "gemini-2.0-flash-live",
                "gemini-2.5-flash-live",
                "gemini-2.5-flash-live-preview",
                "gemini-3.1-flash-live-preview" -> DEFAULT_LIVE_MODEL
                "" -> DEFAULT_LIVE_MODEL
                // Every save writes the model, so prefs from before the
                // Gemini 4 default hold 3.5 whether or not anyone chose it:
                // upgrade those. Prefs saved since carry the version mark,
                // so a user who picks 3.5 again keeps it.
                PREVIOUS_DEFAULT_LIVE_MODEL ->
                    if (settingsVersion < 1) DEFAULT_LIVE_MODEL else model
                else -> model
            }
        }

        fun normalizeTargetLanguage(raw: String): String =
            when (raw.trim()) {
                // Simplified Chinese keeps the legacy app code (documented
                // spelling zh-Hans maps onto it); bare "pt" predates the
                // official split into pt-BR / pt-PT.
                "zh", "zh-Hans" -> "zh-CN"
                "pt" -> "pt-BR"
                else -> raw.trim().ifBlank { "zh-CN" }
            }

        fun normalizeDirection(raw: String): String =
            if (raw == "b2a") "b2a" else "a2b"

        /**
         * Persist only the overlay geometry keys. The overlay holds its own
         * settings snapshot which may lag behind unrelated changes, so it
         * must not write the whole [AppSettings] back.
         */
        fun saveOverlayGeometry(context: Context, x: Int, y: Int, width: Int, height: Int) {
            prefs(context).edit {
                putInt("overlay_x", x)
                putInt("overlay_y", y)
                putInt("overlay_width", width)
                putInt("overlay_height", height)
            }
        }
    }

    /**
     * Persist the user-facing settings. The overlay geometry is owned by
     * [saveOverlayGeometry] and deliberately not written here, so a screen
     * saving an older snapshot can't move the window back. Callers should
     * start from a fresh [load] so other fields changed meanwhile survive.
     */
    fun save(context: Context) {
        prefs(context).edit {
            putString("api_key", apiKey)
            putString("api_base", apiBase)
            putString("target_language", normalizeTargetLanguage(targetLanguage))
            putString("audio_source", audioSource)
            putString("capture_package", capturePackage)
            putInt("font_size", fontSize)
            putFloat("bg_opacity", bgOpacity)
            putBoolean("echo_target", playTranslation)
            putBoolean("echo_same_language", echoTargetLanguage)
            putFloat("playback_volume", playbackVolume)
            putString("caption_mode", captionMode.key)
            remove("show_original")
            putBoolean("latest_only", showLatestOnly)
            putInt("latest_sentence_count", latestSentenceCount.coerceIn(1, MAX_LATEST_SENTENCES))
            putString("live_model", liveModel.trim().ifBlank { DEFAULT_LIVE_MODEL })
            putInt("settings_version", SETTINGS_VERSION)
            putString("pair_language", normalizedPairLanguage ?: "")
            putString("live_direction", normalizeDirection(liveDirection))
            putBoolean("auto_two_way", autoTwoWay)
            putString("mode", "live")
            remove("bili_model")
            remove("bili_direction")
        }
    }
}
