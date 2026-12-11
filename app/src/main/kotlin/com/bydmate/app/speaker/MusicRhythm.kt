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
    val feed: Boolean get() = prefs.getBoolean(KEY_FEED, false)
    val mode: String get() = prefs.getString(KEY_MODE, MODE_SPECTRUM) ?: MODE_SPECTRUM

    // Beat follower (BEAT mode) and its tempo estimate.
    private var beatLevel = 0f
    private var energyAvg = 0f
    private var lastBeatAt = 0L
    private val beatGaps = ArrayDeque<Long>()
    @Volatile var bpm = 0
        private set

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
    private val smooth = FloatArray(BANDS)

    /**
     * About once a second from the vehicle poll. The car keys its rhythm by the media centre's name, so
     * a stop from BYDMate also stops it for BYD's own player: never stop while a BYD player plays.
     * BYDMate's beat feed runs only for other players; for BYD's player the car measures the music itself.
     */
    fun tick() {
        val now = System.currentTimeMillis()
        val byd = bydPlayerPlaying()
        val playing = byd || musicPlaying()
        if (enabled && playing) lastPlayingAt = now
        val want = enabled && (playing || now - lastPlayingAt < LINGER_MS)
        val wantFeed = want && feed && !byd
        if (busy) return
        val needStart = want && !running
        val needStop = !want && running && !byd
        val feedChange = running && want && wantFeed != (visualizer != null)
        if (!needStart && !needStop && !feedChange) return
        busy = true
        scope.launch {
            try {
                when {
                    needStart -> start(wantFeed)
                    needStop -> stop()
                    wantFeed -> startFeed()
                    else -> stopFeed()
                }
            } finally { busy = false }
        }
    }

    private fun bydPlayerPlaying(): Boolean = runCatching {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as android.media.session.MediaSessionManager
        val cn = android.content.ComponentName(context, com.bydmate.app.media.MediaSessionListenerService::class.java)
        msm.getActiveSessions(cn).any {
            it.packageName.startsWith("com.byd.") &&
                it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
        }
    }.getOrDefault(false)

    /** Hands the lights back to the car now, whatever BYDMate thinks it was doing. */
    suspend fun release(): String = try {
        releaseInner()
    } catch (t: Throwable) {
        Log.w(TAG, "give back failed", t)
        "give back failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    private suspend fun releaseInner(): String {
        runCatching { stopFeed() }
        status = if (bydPlayerPlaying()) {
            // A stop would switch it off for BYD's player too: switch the car's own rhythm (back) on.
            val r = send("rhythm_start", "")
            running = true
            "BYD player playing: the car's own rhythm switched (back) on, BYDMate's beat feed off ($r)"
        } else {
            val r = send("rhythm_stop", "")
            running = false
            "given back to the car: $r. If BYD's player then stays without rhythm, pause and play it once"
        }
        return status
    }

    private fun musicPlaying(): Boolean = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.activePlaybackConfigurations.any {
            val u = it.audioAttributes.usage
            u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN
        }
    }.getOrDefault(false)

    suspend fun start(withFeed: Boolean = feed): String {
        val r = send("rhythm_start", "")
        running = true
        val f = if (withFeed) startFeed() else "band feed off"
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
        appendLine("music playing now: ${musicPlaying()}; BYD player playing: ${bydPlayerPlaying()}")
        appendLine("mode: $mode; beat feed: ${if (visualizer != null) "on" else "off"}; tempo: ${if (bpm > 0) "$bpm BPM" else "-"}")
        latestBands?.let { appendLine("last levels: ${it.joinToString(" ")}") }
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
        visualizer?.let { v -> runCatching { v.setDataCaptureListener(null, 0, false, false) }; runCatching { v.enabled = false }; runCatching { v.release() } }
        visualizer = null
        latestBands = null
    }

    /** 16 log-spaced bands, 60 Hz .. 12 kHz, as levels 1..15 against each band's recent peak. */
    private fun bands(fft: ByteArray, sampleHz: Int): IntArray {
        val n = fft.size
        val bins = n / 2
        val binHz = sampleHz.toFloat() / n
        val rel = FloatArray(BANDS)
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
            rel[b] = ((db - FLOOR_DB) / (peaks[b] - FLOOR_DB)).coerceIn(0f, 1f)
        }
        val shaped: FloatArray = when (mode) {
            MODE_BASS -> FloatArray(BANDS) { rel.slice(0..3).max() }
            MODE_TREBLE -> FloatArray(BANDS) { rel.slice(10 until BANDS).average().toFloat() }
            MODE_BEAT -> FloatArray(BANDS) { beat(rel) }
            else -> rel
        }
        // Fast rise, slow fall, and a floor: the lamps follow the music without blacking out.
        for (i in 0 until BANDS) {
            val v = shaped[i]
            smooth[i] = if (v > smooth[i]) v else smooth[i] * RELEASE + v * (1 - RELEASE)
        }
        return IntArray(BANDS) { (FLOOR_LEVEL + smooth[it].toDouble().pow(1.2) * (15 - FLOOR_LEVEL)).toInt().coerceIn(1, 15) }
    }

    /** Flashes on each bass hit (an energy jump over the recent average), then fades; tracks the tempo. */
    private fun beat(rel: FloatArray): Float {
        val e = rel.slice(0..3).average().toFloat()
        val now = System.currentTimeMillis()
        val hit = e > energyAvg * BEAT_JUMP && e > BEAT_MIN && now - lastBeatAt > BEAT_MIN_GAP_MS
        energyAvg = energyAvg * 0.9f + e * 0.1f
        if (hit) {
            if (lastBeatAt > 0) {
                val gap = now - lastBeatAt
                if (gap in 250..2000) {
                    beatGaps.addLast(gap)
                    while (beatGaps.size > 12) beatGaps.removeFirst()
                    bpm = (60_000 / beatGaps.sorted()[beatGaps.size / 2]).toInt()
                }
            }
            lastBeatAt = now
            beatLevel = 1f
        } else {
            beatLevel *= BEAT_DECAY
        }
        return beatLevel
    }

    companion object {
        private const val TAG = "MusicRhythm"
        const val KEY_ENABLED = "music_rhythm_enabled"
        const val KEY_FEED = "music_rhythm_feed_v3"
        const val KEY_MODE = "music_rhythm_mode"
        const val MODE_SPECTRUM = "SPECTRUM"
        const val MODE_BASS = "BASS"
        const val MODE_TREBLE = "TREBLE"
        const val MODE_BEAT = "BEAT"
        private const val BEAT_JUMP = 1.35f
        private const val BEAT_MIN = 0.25f
        private const val BEAT_MIN_GAP_MS = 250L
        private const val BEAT_DECAY = 0.88f
        private const val RELEASE = 0.75f
        private const val FLOOR_LEVEL = 4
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
