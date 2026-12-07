package com.faqxd.livesub.android.service

import android.text.format.DateUtils
import java.util.Locale

/**
 * Main-thread state bridge between the foreground service and the main
 * screen: the service publishes every pipeline status / caption change,
 * and the activity renders the latest snapshot while it is started.
 *
 * Everything stays on the main thread — the service writes from its
 * coroutine scope (Dispatchers.Main), the activity reads in its listener.
 * The last snapshot outlives the service, so the main screen still shows
 * the time and tokens of a run after it stopped, until the next one starts.
 */
object PipelineState {

    data class Snapshot(
        val running: Boolean,
        val kind: CaptionOverlayView.StatusKind,
        val status: String,
        val input: String,
        val output: String,
        /** Time the pipeline of this run has been on (pauses excluded). */
        val elapsedMs: Long = 0L,
        /** Tokens this run used, all sessions together. */
        val promptTokens: Long = 0L,
        val responseTokens: Long = 0L,
    )

    @Volatile private var snapshot = Snapshot(
        running = false,
        kind = CaptionOverlayView.StatusKind.IDLE,
        status = "",
        input = "",
        output = "",
    )
    private var listener: ((Snapshot) -> Unit)? = null

    fun current(): Snapshot = snapshot

    /** Called by the service after any state change. */
    fun publish(value: Snapshot) {
        snapshot = value
        listener?.invoke(value)
    }

    /** Single main-screen listener; replaces any previous one. */
    fun setListener(value: ((Snapshot) -> Unit)?) {
        listener = value
    }

    /** "12:34", or "1:02:03" from an hour on. */
    fun formatElapsed(ms: Long): String = DateUtils.formatElapsedTime(ms / 1000)

    /** "980", "18.5k", "1.2M". */
    fun formatTokens(count: Long): String = when {
        count < 1_000 -> count.toString()
        count < 1_000_000 -> String.format(Locale.getDefault(), "%.1fk", count / 1_000.0)
        else -> String.format(Locale.getDefault(), "%.1fM", count / 1_000_000.0)
    }
}
