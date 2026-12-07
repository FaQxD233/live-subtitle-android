package com.faqxd.livesub.android.service

import android.os.SystemClock
import android.util.Log
import com.faqxd.livesub.android.gemini.GeminiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One chain of Live sessions translating into [Config.targetLanguage]: the
 * current [GeminiClient] session, the swap to a fresh session when the
 * server announces its end (goAway), and the reconnects after a dropped
 * connection. While no session is ready the captured audio is held back
 * (the newest [HELD_AUDIO_MAX_CHUNKS] chunks) and sent on as soon as the
 * next one is, so neither a swap nor a drop loses the speech around it.
 *
 * A drop after a connection that stayed up for [RECONNECT_STABLE_MS]
 * reconnects at once with the last resumption handle; a connection that
 * drops sooner backs off (1, 2, 4, 8, 16 s) and starts the next session
 * fresh, and after [MAX_RECONNECT_ATTEMPTS] such tries, or on a permanent
 * error (bad key, rejected setup), the link gives up ([Callbacks.onFailed]).
 *
 * Main thread only, except [send] (capture thread). Audio and
 * interruptions are reported on the socket thread, everything else on the
 * main thread.
 */
class LiveLink(
    /** Position in the pipeline: 0 translates into the target language. */
    val index: Int,
    val config: Config,
    private val scope: CoroutineScope,
    private val callbacks: Callbacks,
) {

    data class Config(
        val apiKey: String,
        val apiBase: String,
        val liveModel: String,
        val targetLanguage: String,
        val echoTargetLanguage: Boolean,
    )

    enum class State {
        /** Opening the socket. */
        CONNECTING,
        /** Setup sent, waiting for the server to accept it. */
        SETTING_UP,
        CONNECTED,
        /** Dropped; the next session opens after [reconnectDelayMs]. */
        WAITING_TO_RECONNECT,
        /** Stopped for good (by the pipeline, or after giving up). */
        STOPPED,
    }

    interface Callbacks {
        /** [state] (or the reconnect details) changed. */
        fun onStateChanged(link: LiveLink)
        /** A new session begins; caption lines of the previous one end here. */
        fun onSessionStarted(link: LiveLink)
        fun onInputTranscript(link: LiveLink, text: String)
        fun onOutputTranscript(link: LiveLink, text: String)
        /** Socket thread. */
        fun onAudioChunk(link: LiveLink, pcm16: ByteArray)
        /**
         * Socket thread, before later messages are handled, so a flush of
         * queued playback can't race newer audio.
         */
        fun onInterrupted(link: LiveLink)
        /**
         * The link gave up after [reason]: a permanent error, or the last
         * reconnect attempt ([retried]). It is stopped already.
         */
        fun onFailed(link: LiveLink, reason: String, retried: Boolean)
        /** Capture thread: a live chunk was dropped, the network can't keep up. */
        fun onAudioDropped(link: LiveLink)
        /** Socket thread: tokens used since the last report. */
        fun onUsage(link: LiveLink, promptTokens: Int, responseTokens: Int)
    }

    @Volatile var state: State = State.CONNECTING
        private set

    /** True from a drop until the next session is ready. */
    var isReconnecting = false
        private set

    /** While [State.WAITING_TO_RECONNECT]: how long the wait is, and which attempt follows. */
    var reconnectDelayMs = 0L
        private set
    var reconnectAttempt = 0
        private set

    val isConnected: Boolean
        get() = state == State.CONNECTED

    private var client: GeminiClient? = null
    // Bumped for every session and on stop; callbacks of older ones are ignored.
    @Volatile private var generation = 0
    // Latest resumable-session handle; the next session continues from it.
    private var resumptionHandle: String? = null
    // [SystemClock.elapsedRealtime] when the current session became ready; 0 = not ready.
    private var connectedAtMs = 0L
    // Reconnects since the last connection that proved stable.
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null

    // Audio routing, guarded by [audioLock]: straight to [sink] while a
    // session is ready, else into [held] until one is (or the link stops).
    private val audioLock = Any()
    private var sink: GeminiClient? = null
    private var holding = true
    private val held = ArrayDeque<ByteArray>()

    /** Open the first session. */
    fun start() {
        openSession()
    }

    /** Stop for good: close the session, cancel a pending reconnect, drop held audio. */
    fun stop() {
        generation++
        state = State.STOPPED
        isReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        synchronized(audioLock) {
            sink = null
            holding = false
            held.clear()
        }
        client?.stop()
        client = null
    }

    /** Capture thread: send [pcm16] to the ready session, or hold it until one is. */
    fun send(pcm16: ByteArray) {
        synchronized(audioLock) {
            sink?.let {
                it.sendAudio(pcm16)
                return
            }
            if (!holding) return
            held.addLast(pcm16)
            if (held.size > HELD_AUDIO_MAX_CHUNKS) held.removeFirst()
        }
    }

    /** The network is back: skip the rest of a pending reconnect wait. */
    fun reconnectNow() {
        if (state != State.WAITING_TO_RECONNECT) return
        reconnectJob?.cancel()
        reconnectJob = null
        openSession()
    }

    // ---------- internals ----------

    private fun setState(value: State) {
        state = value
        callbacks.onStateChanged(this)
    }

    private fun openSession() {
        val gen = ++generation
        state = State.CONNECTING
        callbacks.onSessionStarted(this)
        callbacks.onStateChanged(this)
        try {
            val c = GeminiClient(listener = listener(gen)).also { client = it }
            c.configure(
                apiKey = config.apiKey,
                targetLang = config.targetLanguage,
                echoTargetLanguage = config.echoTargetLanguage,
                apiBase = config.apiBase,
                liveModel = config.liveModel,
                resumptionHandle = resumptionHandle,
            )
            c.start()
        } catch (e: Exception) {
            // E.g. a base URL OkHttp can't parse. Reported from a fresh main
            // loop turn, so the caller never sees the pipeline stop under it.
            Log.e(TAG, "link $index: session start failed", e)
            val reason = e.message ?: e.javaClass.simpleName
            scope.launch { if (gen == generation) fail(reason, retried = false) }
        }
    }

    private fun handleConnected() {
        val c = client ?: return
        connectedAtMs = SystemClock.elapsedRealtime()
        isReconnecting = false
        synchronized(audioLock) {
            // Not droppable: this is the speech of the swap or the outage.
            while (held.isNotEmpty()) c.sendAudio(held.removeFirst(), droppable = false)
            sink = c
        }
        setState(State.CONNECTED)
    }

    /**
     * goAway: the connection nears its server-imposed lifetime. It was
     * healthy, so the backoff resets and a fresh session (continuing from
     * the latest handle) opens right away; audio is held meanwhile.
     */
    private fun swapSession() {
        Log.w(TAG, "link $index: goAway — swapping to a fresh session")
        reconnectAttempts = 0
        connectedAtMs = 0
        detachAudio()
        client?.stop()
        client = null
        openSession()
    }

    private fun handleDropped(reason: String, retryable: Boolean) {
        val connectedAt = connectedAtMs
        connectedAtMs = 0
        val stable = connectedAt > 0 &&
            SystemClock.elapsedRealtime() - connectedAt >= RECONNECT_STABLE_MS
        if (stable) {
            reconnectAttempts = 0
        } else {
            // Dropped during or right after setup. If the resumed context is
            // the cause (say it outgrew the model's window), resuming it
            // again fails the same way, so the next session starts fresh.
            resumptionHandle = null
        }
        detachAudio()
        client?.stop()
        client = null
        if (!retryable) {
            fail(reason, retried = false)
            return
        }
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            fail(reason, retried = true)
            return
        }
        Log.w(TAG, "link $index: dropped ($reason), stable=$stable — reconnecting")
        isReconnecting = true
        val delayMs = if (stable) 0L else RECONNECT_BASE_DELAY_MS shl reconnectAttempts
        reconnectAttempts++
        reconnectAttempt = reconnectAttempts
        reconnectDelayMs = delayMs
        if (delayMs == 0L) {
            openSession()
            return
        }
        setState(State.WAITING_TO_RECONNECT)
        reconnectJob = scope.launch {
            delay(delayMs)
            reconnectJob = null
            openSession()
        }
    }

    /** Hold the audio from now on until the next session is ready. */
    private fun detachAudio() {
        synchronized(audioLock) { sink = null }
    }

    private fun fail(reason: String, retried: Boolean) {
        stop()
        callbacks.onFailed(this, reason, retried)
    }

    private fun listener(gen: Int) = object : GeminiClient.Listener {
        private fun isCurrent() = gen == generation

        override fun onInputTranscript(text: String) {
            scope.launch { if (isCurrent()) callbacks.onInputTranscript(this@LiveLink, text) }
        }

        override fun onOutputTranscript(text: String) {
            scope.launch { if (isCurrent()) callbacks.onOutputTranscript(this@LiveLink, text) }
        }

        override fun onAudioChunk(pcm16: ByteArray) {
            if (isCurrent()) callbacks.onAudioChunk(this@LiveLink, pcm16)
        }

        override fun onInterrupted() {
            if (isCurrent()) callbacks.onInterrupted(this@LiveLink)
        }

        override fun onGoAway() {
            scope.launch { if (isCurrent()) swapSession() }
        }

        override fun onSessionResumptionHandle(handle: String) {
            scope.launch { if (isCurrent()) resumptionHandle = handle }
        }

        override fun onSetupSent() {
            scope.launch { if (isCurrent()) setState(State.SETTING_UP) }
        }

        override fun onConnected() {
            scope.launch { if (isCurrent()) handleConnected() }
        }

        override fun onDisconnected(reason: String, retryable: Boolean) {
            scope.launch { if (isCurrent()) handleDropped(reason, retryable) }
        }

        override fun onAudioDropped() {
            if (isCurrent()) callbacks.onAudioDropped(this@LiveLink)
        }

        override fun onUsage(promptTokens: Int, responseTokens: Int) {
            // Billed whether or not the session is still current.
            callbacks.onUsage(this@LiveLink, promptTokens, responseTokens)
        }
    }

    companion object {
        private const val TAG = "LiveLink"
        const val MAX_RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_BASE_DELAY_MS = 1000L
        /** A connection up at least this long counts as healthy. */
        private const val RECONNECT_STABLE_MS = 10_000L
        /** Audio held while no session is ready: 50 chunks of 100 ms = 5 s. */
        private const val HELD_AUDIO_MAX_CHUNKS = 50
    }
}
