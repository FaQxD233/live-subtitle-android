package com.faqxd.livesub.android.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.sqrt

/**
 * Port of `audio.py:AudioPlayer`.
 *
 * Plays back the 24 kHz mono PCM16 audio that Gemini Live returns when
 * translation playback ([com.faqxd.livesub.android.data.AppSettings.playTranslation])
 * is enabled. Uses [AudioTrack] in streaming mode
 * (write-blocking), with a background thread draining an internal buffer.
 *
 * Each Live session streams its own audio without pause (silence between
 * translations included), so audio of several sessions — the two
 * directions of an automatic two-way conversation — is queued per source
 * and mixed sample by sample. Queuing them one after another instead would
 * interleave their chunks into a choppy mess, and playing one source until
 * its queue runs dry would never get to the other one.
 *
 * Input is int16 LE (matches the Windows `enqueue_pcm16` API); we convert
 * to float on the fly because AudioTrack with ENCODING_PCM_FLOAT gives us
 * better volume control + avoids 16-bit clipping on modern Android.
 */
class AudioPlayer(
    private val sampleRate: Int = GEMINI_OUTPUT_RATE,
    @Volatile var gain: Float = 0.8f,
) {
    /** Queued audio of one source, chunk by chunk. Guarded by [lock]. */
    private class Source {
        val chunks = ArrayDeque<FloatArray>()
        var headOffset = 0   // read position within chunks.first()
        var queued = 0       // samples not played yet

        fun clear() {
            chunks.clear()
            headOffset = 0
            queued = 0
        }

        /** Add up to [max] samples into [out] from its start; returns how many. */
        fun mixInto(out: FloatArray, max: Int): Int {
            var taken = 0
            while (taken < max) {
                val chunk = chunks.peekFirst() ?: break
                val n = minOf(chunk.size - headOffset, max - taken)
                for (i in 0 until n) out[taken + i] += chunk[headOffset + i]
                taken += n
                headOffset += n
                queued -= n
                if (headOffset >= chunk.size) {
                    chunks.removeFirst()
                    headOffset = 0
                }
            }
            return taken
        }
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val sources = HashMap<Int, Source>()
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    // How much audio the track itself buffers ahead of what is heard.
    private var trackBufferMs = 0L

    @Volatile private var running = false
    // Until when written audio was loud enough to hear (see isAudibleOnSpeaker).
    @Volatile private var audibleUntilMs = 0L
    // The track plays through the phone's own loudspeaker.
    @Volatile private var onSpeaker = false

    fun start() {
        if (running) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        ).coerceAtLeast(sampleRate / 5)  // at least 200 ms
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .apply {
                        // API 29+: forbid playback capture by ordinary apps —
                        // including our own MediaProjection loopback. Without
                        // this, system-audio mode records the translation and
                        // feeds it back to Gemini (echo loop).
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM)
                        }
                    }
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.setVolume(gain.coerceIn(0f, 1f))
        trackBufferMs = t.bufferSizeInFrames * 1000L / sampleRate
        track = t
        running = true
        thread = Thread({ drainLoop(t, minBuf) }, "AudioPlayer").apply {
            isDaemon = true
            start()
        }
    }

    /** Enqueue PCM16 LE bytes of [source] for playback. */
    fun enqueuePcm16(data: ByteArray, source: Int = 0) {
        if (data.size < 2) return
        // Drop odd trailing byte (defensive)
        val aligned = if (data.size % 2 != 0) data.copyOf(data.size - 1) else data
        val floats = FloatArray(aligned.size / 2)
        val sb = ByteBuffer
            .wrap(aligned)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        for (i in floats.indices) floats[i] = sb.get(i) / 32768f
        lock.withLock {
            val src = sources.getOrPut(source) { Source() }
            src.chunks.addLast(floats)
            src.queued += floats.size
            // Cap each source at 5 seconds to avoid runaway memory if
            // AudioTrack stalls. Drop oldest chunks first.
            val maxSamples = sampleRate * 5
            while (src.queued > maxSamples && src.chunks.isNotEmpty()) {
                val removed = src.chunks.removeFirst()
                src.queued -= (removed.size - src.headOffset)
                src.headOffset = 0
            }
            notEmpty.signalAll()
        }
    }

    fun setVolume(v: Float) {
        gain = v.coerceIn(0f, 1f)
        track?.setVolume(gain)
    }

    /**
     * Drop the queued audio of [source] (e.g. after a server "interrupted"
     * event), leaving other sources playing and the track ready for more.
     */
    fun flush(source: Int) {
        lock.withLock {
            sources[source]?.clear()
            notEmpty.signalAll()
        }
    }

    /** Drop the queued audio of every source. */
    fun flush() {
        lock.withLock {
            sources.values.forEach { it.clear() }
            notEmpty.signalAll()
        }
    }

    /**
     * Whether translated speech is coming out of the phone's built-in
     * loudspeaker right now, or did within the last [AUDIBLE_TAIL_MS] —
     * where a microphone would pick it up. Silence between translations
     * doesn't count. Any thread.
     */
    fun isAudibleOnSpeaker(): Boolean =
        onSpeaker && SystemClock.elapsedRealtime() < audibleUntilMs

    fun stop() {
        running = false
        lock.withLock {
            notEmpty.signalAll()
        }
        thread?.join(500)
        thread = null
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
        lock.withLock {
            sources.clear()
        }
        audibleUntilMs = 0L
        onSpeaker = false
    }

    // ---------- internals ----------

    private fun drainLoop(t: AudioTrack, bufSizeFrames: Int) {
        val out = FloatArray(bufSizeFrames)
        while (running) {
            var written = 0
            var pauseForIdle = false
            lock.withLock {
                if (sources.values.all { it.queued == 0 }) {
                    notEmpty.await(IDLE_PAUSE_DELAY_MS, TimeUnit.MILLISECONDS)
                    if (!running) return
                    if (sources.values.all { it.queued == 0 }) {
                        pauseForIdle = true
                    }
                }
                if (!pauseForIdle) {
                    out.fill(0f)
                    for (src in sources.values) {
                        written = maxOf(written, src.mixInto(out, bufSizeFrames))
                    }
                }
            }
            if (pauseForIdle) {
                try {
                    if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                } catch (_: Exception) {}
                continue
            }
            if (written > 0) {
                // Two sources speaking at once can sum past full scale.
                var sumSquares = 0.0
                for (i in 0 until written) {
                    val v = out[i].coerceIn(-1f, 1f)
                    out[i] = v
                    sumSquares += v * v
                }
                if (sqrt(sumSquares / written) >= AUDIBLE_RMS) {
                    // Heard once the track has played what it buffers ahead.
                    audibleUntilMs = SystemClock.elapsedRealtime() +
                        written * 1000L / sampleRate + trackBufferMs + AUDIBLE_TAIL_MS
                }
                try {
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                } catch (_: Exception) {}
                t.write(out, 0, written, AudioTrack.WRITE_BLOCKING)
                onSpeaker = t.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        }
    }

    companion object {
        const val GEMINI_OUTPUT_RATE = 24000
        private const val IDLE_PAUSE_DELAY_MS = 200L
        /** About -40 dBFS: the silence Gemini streams between translations stays below. */
        private const val AUDIBLE_RMS = 0.01
        /** Speech counts as audible this long after it was last heard (room echo). */
        private const val AUDIBLE_TAIL_MS = 300L
    }
}
