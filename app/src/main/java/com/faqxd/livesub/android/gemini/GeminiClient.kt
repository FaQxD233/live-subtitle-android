package com.faqxd.livesub.android.gemini

import android.util.Base64
import android.util.Log
import com.faqxd.livesub.android.data.AppSettings
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Port of `gemini_client.py:GeminiClient`.
 *
 * Wraps a single Gemini Live WebSocket session on a background OkHttp
 * dispatcher thread. The caller (LiveTranslateService) feeds PCM16 audio
 * chunks via [sendAudio]; transcript / audio / status callbacks arrive on
 * the supplied listener (already on OkHttp's worker thread — callers should
 * hop to the main thread before touching UI).
 *
 * The Live translate setup uses a configurable model and a fixed
 * `translationConfig.targetLanguageCode`. Direction swapping is implemented
 * by restarting the session with a different target language.
 */
class GeminiClient(
    private val listener: Listener,
) {

    interface Listener {
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onAudioChunk(pcm16: ByteArray)
        /**
         * The user interrupted the model; any queued playback is stale.
         * Called on the socket thread before later messages are handled,
         * so the flush can't race newer audio.
         */
        fun onInterrupted()
        /**
         * The server signaled the connection's imminent expiry (goAway).
         * The caller should swap to a fresh session before it is killed.
         */
        fun onGoAway()
        /** A resumable session handle was issued; keep it for reconnects. */
        fun onSessionResumptionHandle(handle: String)
        /** Socket open and the setup envelope has been sent; awaiting setupComplete. */
        fun onSetupSent()
        fun onConnected()
        /**
         * Session dropped. [retryable] hints whether an automatic reconnect
         * makes sense (network blip) or is pointless (bad key, bad request).
         */
        fun onDisconnected(reason: String, retryable: Boolean)
        /**
         * A live audio chunk was dropped because the send queue is backed
         * up (see [sendAudio]). Called on the sending thread.
         */
        fun onAudioDropped()
        /**
         * Token use reported by the server: each message counts only its
         * own increment (about 25 + 25 tokens a second of audio, measured
         * on Gemini 4), so the caller sums them up.
         */
        fun onUsage(promptTokens: Int, responseTokens: Int)
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var setupComplete = false
    @Volatile private var intentionalStop = false

    // Session-level latch: onClosing / onClosed / onFailure / send failures /
    // server "error" messages can all fire for the same drop; only the first
    // one is forwarded to the listener.
    private val disconnectReported = AtomicBoolean(false)

    private var apiKey: String = ""
    private var apiBase: String = DEFAULT_API_BASE
    private var targetLang: String = "es"
    private var echo: Boolean = true
    private var liveModel: String = AppSettings.DEFAULT_LIVE_MODEL
    /** Handle of a resumable session to continue; null = start fresh. */
    private var setupResumptionHandle: String? = null

    fun configure(
        apiKey: String,
        targetLang: String,
        echoTargetLanguage: Boolean,
        apiBase: String = DEFAULT_API_BASE,
        liveModel: String = AppSettings.DEFAULT_LIVE_MODEL,
        resumptionHandle: String? = null,
    ) {
        this.apiKey = apiKey.trim()
        this.apiBase = apiBase.ifBlank { DEFAULT_API_BASE }.trim()
        this.targetLang = AppSettings.normalizeTargetLanguage(targetLang)
        this.echo = echoTargetLanguage
        this.liveModel = liveModel.trim().ifBlank { AppSettings.DEFAULT_LIVE_MODEL }
        this.setupResumptionHandle = resumptionHandle
    }

    /** Start a new session. No-op if already running. */
    fun start() {
        if (running) return
        running = true
        setupComplete = false
        intentionalStop = false
        disconnectReported.set(false)

        val request = Request.Builder()
            .url(buildWsUrl())
            .header("x-goog-api-key", apiKey)
            .build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!sendSetup(webSocket)) {
                    running = false
                    setupComplete = false
                    ws = null
                    intentionalStop = true
                    reportDisconnect("Setup send failed", retryable = true)
                    webSocket.close(1000, "setup failed")
                    return
                }
                listener.onSetupSent()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleText(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Gemini Live uses text frames only; binary is unexpected.
                handleText(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Server-initiated close (e.g. 1007/1008 for invalid API key,
                // unknown model). OkHttp only calls onClosed after the client
                // echoes the close frame, so complete the handshake here.
                webSocket.close(1000, null)
                if (intentionalStop) return
                reportDisconnect(closeReason(code, reason), isRetryableCloseCode(code))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "ws failure", t)
                running = false
                setupComplete = false
                ws = null
                if (intentionalStop) return
                reportDisconnect(
                    "Error: ${t.message ?: "unknown"}",
                    isRetryableFailure(response),
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                running = false
                setupComplete = false
                ws = null
                if (!intentionalStop) {
                    reportDisconnect(closeReason(code, reason), isRetryableCloseCode(code))
                }
            }
        })
    }

    /** Stop the current session. */
    fun stop() {
        if (!running && ws == null) return
        intentionalStop = true
        running = false
        setupComplete = false
        ws?.close(1000, "client stop")
        ws = null
    }

    // Bytes of held-back audio sent past the backlog limit (see sendAudio).
    private var flushAllowance = 0L

    /**
     * Thread-safe: enqueue a PCM16 audio chunk for sending.
     *
     * A [droppable] (live) chunk is dropped while more than
     * [MAX_QUEUED_CHUNKS] chunks' worth of messages wait in OkHttp's send
     * queue: the network can't keep up, and queuing more would only make
     * the captions lag further behind. Audio held back during a session
     * swap or reconnect is flushed with `droppable = false`; it is always
     * queued and raises the limit by its size until the queue has drained
     * below the base limit again, so the live chunks right behind such a
     * flush aren't taken for a backlog.
     */
    @Synchronized
    fun sendAudio(pcm16: ByteArray, droppable: Boolean = true) {
        if (pcm16.isEmpty()) return
        val socket = ws ?: return
        if (!running) return
        if (!setupComplete) return
        val b64 = Base64.encodeToString(pcm16, Base64.NO_WRAP)
        val msg = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("data", b64)
                    put("mimeType", "audio/pcm;rate=16000")
                })
            })
        }.toString()
        val queued = socket.queueSize()
        val limit = MAX_QUEUED_CHUNKS.toLong() * msg.length
        if (droppable) {
            if (queued <= limit) flushAllowance = 0
            if (queued > limit + flushAllowance) {
                listener.onAudioDropped()
                return
            }
        } else {
            flushAllowance += msg.length
        }
        if (!socket.send(msg)) {
            Log.w(TAG, "sendAudio failed: websocket queue rejected audio chunk")
            running = false
            setupComplete = false
            ws = null
            reportDisconnect("Audio send failed", retryable = true)
        }
    }

    // ---------- internals ----------

    private fun buildWsUrl(): String {
        var base = apiBase.ifBlank { DEFAULT_API_BASE }.trimEnd('/')
        base = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://")  -> "ws://"  + base.removePrefix("http://")
            else -> base
        }
        // API key is sent via the `x-goog-api-key` header in [start] to
        // avoid leaking it in proxy / server access logs.
        return "$base$GEMINI_WS_PATH"
    }

    private fun sendSetup(socket: WebSocket): Boolean {
        val setup = buildLiveSetup()
        val envelope = JSONObject().put("setup", setup).toString()
        Log.i(TAG, "sendSetup model=${setup.optString("model")} target=$targetLang modality=${
            setup.optJSONObject("generationConfig")?.optJSONArray("responseModalities")
        }")
        return socket.send(envelope)
    }

    /**
     * Live translate setup with a fixed `translationConfig.targetLanguageCode`.
     * The translate model accepts audio input only and no tools. No
     * `systemInstruction` is sent either: plain translation needs none
     * (Gemini 4 reads one, 3.5 ignored it). `responseModalities =
     * ["AUDIO"]` so the model can echo the translated speech back when
     * `echoTargetLanguage` is true.
     */
    private fun buildLiveSetup(): JSONObject = JSONObject().apply {
        put("model", modelResourceName(liveModel))
        put("generationConfig", JSONObject().apply {
            put("responseModalities", JSONArray().apply { put("AUDIO") })
            put("translationConfig", JSONObject().apply {
                put("targetLanguageCode", targetLang)
                put("echoTargetLanguage", echo)
            })
        })
        put("inputAudioTranscription", JSONObject())
        put("outputAudioTranscription", JSONObject())
        // Ask for resumable handles; on a reconnect the last handle is sent
        // so the server continues the session context seamlessly.
        put(
            "sessionResumption",
            setupResumptionHandle?.let { JSONObject().put("handle", it) } ?: JSONObject(),
        )
        put("contextWindowCompression", JSONObject().apply {
            put("triggerTokens", COMPRESSION_TRIGGER_TOKENS)
            put("slidingWindow", JSONObject().apply {
                put("targetTokens", COMPRESSION_TARGET_TOKENS)
            })
        })
    }

    private fun handleText(raw: String) {
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            // Malformed frames only matter for debugging; don't spam the UI.
            Log.w(TAG, "parse failed: ${e.message}")
            return
        }

        // Usage may ride along with any of the message types below.
        root.optJSONObject("usageMetadata")?.let { usage ->
            listener.onUsage(
                usage.optInt("promptTokenCount", 0),
                usage.optInt("responseTokenCount", 0),
            )
        }

        // Error
        root.optJSONObject("error")?.let { err ->
            val msg = err.optString("message", "Unknown")
            Log.w(TAG, "server error: $msg  full=$raw")
            running = false
            ws?.close(1000, "server error")
            ws = null
            reportDisconnect("Server error: $msg", retryable = false)
            return
        }

        // setupComplete — bare ack
        if (root.has("setupComplete")) {
            Log.i(TAG, "setupComplete received — pipeline ready")
            if (running && !setupComplete) {
                setupComplete = true
                listener.onConnected()
            }
            return
        }

        // Resumable session handle for future reconnects.
        root.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val newHandle = upd.optString("newHandle", "")
            if (upd.optBoolean("resumable", false) && newHandle.isNotEmpty()) {
                listener.onSessionResumptionHandle(newHandle)
            }
            return
        }

        // goAway — the connection is nearing its server-imposed lifetime
        // (~10 minutes); swap to a fresh session before it is killed.
        root.optJSONObject("goAway")?.let { goAway ->
            Log.w(TAG, "goAway received (timeLeft=${goAway.optString("timeLeft", "?")})")
            listener.onGoAway()
            return
        }

        val content = root.optJSONObject("serverContent") ?: run {
            Log.v(TAG, "unhandled message: ${raw.take(200)}")
            return
        }

        // An interrupted turn is stale: flush the player first and skip any
        // audio bundled into the same message (mirrors the Windows client).
        val interrupted = content.optBoolean("interrupted", false)
        if (interrupted) {
            Log.v(TAG, "interrupted")
            listener.onInterrupted()
        }

        content.optJSONObject("inputTranscription")?.let { tr ->
            val t = tr.optString("text", "")
            if (t.isNotEmpty()) listener.onInputTranscript(t)
        }

        content.optJSONObject("outputTranscription")?.let { tr ->
            val t = tr.optString("text", "")
            if (t.isNotEmpty()) listener.onOutputTranscript(t)
        }

        if (!interrupted) content.optJSONObject("modelTurn")?.let { turn ->
            val parts = turn.optJSONArray("parts") ?: return@let
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                part.optJSONObject("inlineData")?.let { inline ->
                    val data = inline.optString("data", "")
                    if (data.isNotEmpty()) {
                        try {
                            val audio = Base64.decode(data, Base64.DEFAULT)
                            listener.onAudioChunk(audio)
                        } catch (_: Exception) { /* ignore malformed */ }
                    }
                }
                val text = part.optString("text", "")
                if (text.isNotEmpty()) listener.onOutputTranscript(text)
            }
        }

        // Log turn-complete events for debugging latency.
        if (content.optBoolean("turnComplete", false)) Log.v(TAG, "turnComplete")
    }

    private fun modelResourceName(model: String): String =
        if (model.startsWith("models/")) model else "models/$model"

    /** Forward the first disconnect of a session to the listener. */
    private fun reportDisconnect(reason: String, retryable: Boolean) {
        if (!disconnectReported.compareAndSet(false, true)) return
        listener.onDisconnected(reason, retryable)
    }

    /** Human-readable disconnect reason for a close frame: `"code reason"`. */
    private fun closeReason(code: Int, reason: String): String {
        val trimmed = reason.trim()
        return if (trimmed.isEmpty()) "$code" else "$code $trimmed"
    }

    private fun isRetryableCloseCode(code: Int): Boolean =
        code in RETRYABLE_CLOSE_CODES

    /**
     * Classify an [onFailure]. A null response means a network-level IO
     * error (DNS, timeout, connection reset) — worth retrying. Handshake
     * rejections are retryable only for transient HTTP codes (408/429/5xx);
     * other 4xx responses (401/403/404...) are permanent.
     */
    private fun isRetryableFailure(response: Response?): Boolean {
        if (response == null) return true
        val code = response.code
        return code == 408 || code == 429 || code in 500..599
    }

    companion object {
        private const val TAG = "GeminiClient"
        private val client: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)   // streaming
            .build()
        const val DEFAULT_API_BASE = "https://generativelanguage.googleapis.com"
        private const val GEMINI_WS_PATH =
            "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        /**
         * Sliding-window compression sized for gemini-4-live-translate's
         * 16,384-token context, which audio fills at ~25 tokens/s each way
         * (a resumed session brings its history along). At half the window
         * the server drops the oldest turns down to ~40 s of speech; the
         * other half is room for the turn in progress, which can't be
         * trimmed. Both fields are optional int64 (sent as strings), so the
         * old "0"/"0" meant zero, not the defaults, and 0 is below the
         * documented 5,000-token minimum trigger.
         */
        private const val COMPRESSION_TRIGGER_TOKENS = "8192"
        private const val COMPRESSION_TARGET_TOKENS = "2048"

        /**
         * Live audio queued beyond this many chunks (100 ms each, so about
         * 2 s) is dropped instead of sent late; the Windows client uses the
         * same limit of 20 pending sends.
         */
        private const val MAX_QUEUED_CHUNKS = 20

        /**
         * Close codes worth an automatic reconnect (mirrors the Windows
         * client): normal/internal closure, abnormal loss, and the
         * "try again" class of server rejections.
         */
        private val RETRYABLE_CLOSE_CODES =
            setOf(1000, 1001, 1006, 1011, 1012, 1013, 1014)
    }
}
