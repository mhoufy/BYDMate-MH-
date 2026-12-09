package com.bydmate.app.speaker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Ambient light that follows the music for any player (personal build). The car runs its own light
 * rhythm only for BYD's music apps; this asks the car's audio service to run it while anything plays
 * (as the media centre), and optionally feeds the lamp controller 16 band levels measured from the
 * output with Android's Visualizer, for units whose audio service makes no spectrum itself.
 */
class MusicRhythm(
    private val context: Context,
    private val send: suspend (String, String) -> String,
) {
    private val prefs = context.getSharedPreferences(ExternalSpeaker.PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val enabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)
    val feed: Boolean get() = prefs.getBoolean(KEY_FEED, true)

    @Volatile var running = false
        private set
    @Volatile var status: String = ""
        private set
    private var lastPlayingAt = 0L
    private var busy = false
    private var visualizer: Visualizer? = null
    private var sender: Job? = null
    @Volatile private var latestBands: IntArray? = null
    private val peaks = FloatArray(BANDS) { MIN_PEAK_DB }

    /** About once a second from the vehicle poll. */
    fun tick() {
        val now = System.currentTimeMillis()
        val playing = enabled && musicPlaying()
        if (playing) lastPlayingAt = now
        val want = enabled && (playing || now - lastPlayingAt < LINGER_MS)
        if (want == running || busy) return
        busy = true
        scope.launch {
            try { if (want) start() else stop() } finally { busy = false }
        }
    }

    private fun musicPlaying(): Boolean = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.activePlaybackConfigurations.any {
            val u = it.audioAttributes.usage
            u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN
        }
    }.getOrDefault(false)

    suspend fun start(): String {
        val r = send("rhythm_start", "")
        running = true
        val f = if (feed) startFeed() else "band feed off"
        status = "$r; $f"
        Log.i(TAG, status)
        return status
    }

    suspend fun stop(): String {
        stopFeed()
        val r = send("rhythm_stop", "")
        running = false
        status = r
        Log.i(TAG, status)
        return r
    }

    suspend fun check(): String = buildString {
        appendLine(send("rhythm_probe", ""))
        appendLine("music playing now: ${musicPlaying()}")
        appendLine("microphone permission (needed for the band feed): ${hasRecordPermission()}")
        appendLine("visualizer capture sizes: ${runCatching { Visualizer.getCaptureSizeRange().joinToString("..") }.getOrElse { it.message }}")
        if (status.isNotEmpty()) appendLine("last: $status")
    }

    private fun hasRecordPermission() =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startFeed(): String {
        if (visualizer != null) return "band feed already on"
        if (!hasRecordPermission()) return "band feed needs the microphone permission"
        return try {
            val v = Visualizer(0)
            v.captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(CAPTURE_SIZE)
            v.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vis: Visualizer?, waveform: ByteArray?, rate: Int) = Unit
                override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, rate: Int) {
                    if (fft != null && vis != null) latestBands = bands(fft, vis.samplingRate / 1000)
                }
            }, Visualizer.getMaxCaptureRate().coerceAtMost(CAPTURE_RATE_MHZ), false, true)
            v.enabled = true
            visualizer = v
            sender = scope.launch {
                var last: IntArray? = null
                while (isActive) {
                    val b = latestBands
                    if (b != null && !b.contentEquals(last)) {
                        send("rhythm_bands", b.joinToString(" "))
                        last = b
                    }
                    delay(SEND_MS)
                }
            }
            "band feed on"
        } catch (t: Throwable) {
            Log.w(TAG, "visualizer failed", t)
            "band feed failed: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun stopFeed() {
        sender?.cancel(); sender = null
        visualizer?.runCatching { enabled = false; release() }
        visualizer = null
        latestBands = null
    }

    /** 16 log-spaced bands, 60 Hz .. 12 kHz, as levels 1..15 against each band's recent peak. */
    private fun bands(fft: ByteArray, sampleHz: Int): IntArray {
        val n = fft.size
        val bins = n / 2
        val binHz = sampleHz.toFloat() / n
        val out = IntArray(BANDS)
        val lo = ln(LOW_HZ)
        val hi = ln(HIGH_HZ)
        for (b in 0 until BANDS) {
            val f0 = kotlin.math.exp(lo + (hi - lo) * b / BANDS)
            val f1 = kotlin.math.exp(lo + (hi - lo) * (b + 1) / BANDS)
            val k0 = (f0 / binHz).toInt().coerceIn(1, bins - 1)
            val k1 = max(k0 + 1, (f1 / binHz).toInt().coerceIn(1, bins))
            var m = 0.0
            for (k in k0 until k1) {
                val re = fft[2 * k].toDouble()
                val im = fft[2 * k + 1].toDouble()
                m = max(m, hypot(re, im))
            }
            val db = (20 * log10(m + 1.0)).toFloat()
            peaks[b] = max(db, peaks[b] * PEAK_DECAY).coerceAtLeast(MIN_PEAK_DB)
            val rel = ((db - FLOOR_DB) / (peaks[b] - FLOOR_DB)).coerceIn(0f, 1f).toDouble().pow(1.5)
            out[b] = (1 + rel * 14).toInt().coerceIn(1, 15)
        }
        return out
    }

    companion object {
        private const val TAG = "MusicRhythm"
        const val KEY_ENABLED = "music_rhythm_enabled"
        const val KEY_FEED = "music_rhythm_feed"
        private const val BANDS = 16
        private const val LINGER_MS = 4_000L
        private const val CAPTURE_SIZE = 1024
        private const val CAPTURE_RATE_MHZ = 20_000
        private const val SEND_MS = 70L
        private const val LOW_HZ = 60.0
        private const val HIGH_HZ = 12_000.0
        private const val FLOOR_DB = 6f
        private const val MIN_PEAK_DB = 20f
        private const val PEAK_DECAY = 0.995f
    }
}
