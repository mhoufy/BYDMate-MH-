package com.bydmate.app.speaker

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.LoudnessEnhancer
import android.os.Parcel
import android.util.Log
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * BYDMate's own sounds, played from the app process (normal Android audio). The helper only
 * switches the car's outside speaker; playing inside the helper process stopped the helper.
 */
object LocalAudio {
    private const val TAG = "LocalAudio"
    private const val RATE = 22050

    @Volatile var usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE

    /** Outside: the car's navigation stream (heard outside while the helper holds the route on). */
    @Volatile var outside = false

    /** Loudness boost for the outside route, dB (its output is too quiet unboosted). */
    @Volatile var boostDb = 45
    private val enhancers = mutableListOf<LoudnessEnhancer>()
    @Volatile var lastDurationMs = 0

    /** 0..1 on top of the volume: the D warning grows with speed. */
    @Volatile var level = 1f
        private set

    private fun vol(): Float = (if (outside) 1f else gain) * level

    fun setLevel(l: Float) {
        level = l.coerceIn(0f, 1f)
        val v = vol()
        player?.runCatching { setVolume(v, v) }
        toneTrack?.runCatching { setVolume(v) }
    }
    @Volatile private var gain = 1f
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var toneThread: Thread? = null
    @Volatile var toneHz = 300.0
    @Volatile private var micThread: Thread? = null
    @Volatile private var toneTrack: AudioTrack? = null
    @Volatile private var micTrack: AudioTrack? = null

    private fun attributes(): AudioAttributes = if (outside) naviAttributes() else AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * The car's navigation stream: usage media, content type 6 and flags 0x4800 (as documented by
     * the BYD Assistant NG project). The public builder does not take the last two, so they are
     * written into the parcelled form, whose first four ints are usage, content type, source, flags.
     */
    private fun naviAttributes(): AudioAttributes {
        val base = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val p = Parcel.obtain()
        return try {
            base.writeToParcel(p, 0)
            p.setDataPosition(4); p.writeInt(NAVI_CONTENT_TYPE)
            p.setDataPosition(12); p.writeInt(NAVI_FLAGS)
            p.setDataPosition(0)
            AudioAttributes.CREATOR.createFromParcel(p)
        } catch (t: Throwable) {
            Log.w(TAG, "navi attributes failed", t)
            base
        } finally {
            p.recycle()
        }
    }

    private const val NAVI_CONTENT_TYPE = 6
    private const val NAVI_FLAGS = 0x4800

    /** Loudness boost on a playing session, outside only. */
    private fun boost(sessionId: Int) {
        if (!outside || boostDb <= 0) return
        runCatching {
            val le = LoudnessEnhancer(sessionId)
            le.setTargetGain(boostDb * 100)
            le.enabled = true
            synchronized(enhancers) { enhancers += le }
        }.onFailure { Log.w(TAG, "loudness boost failed", it) }
    }

    private fun releaseBoosts() = synchronized(enhancers) {
        enhancers.forEach { runCatching { it.release() } }
        enhancers.clear()
    }

    fun describe(): String = "output ${if (outside) "outside (navigation stream, +${boostDb} dB)" else "cabin (usage $usage)"}"

    fun setGainDb(db: Int): String {
        val d = db.coerceIn(-40, 0)
        gain = Math.pow(10.0, d / 20.0).toFloat()
        player?.runCatching { setVolume(vol(), vol()) }
        toneTrack?.runCatching { setVolume(vol()) }
        micTrack?.runCatching { setVolume(gain) }
        return "gain ${d}dB"
    }

    fun stopPlayer() {
        player?.runCatching { stop(); release() }
        player = null
    }

    fun play(path: String, loop: Boolean = false): String = try {
        val f = File(path)
        if (!f.canRead()) {
            "cannot read $path"
        } else {
            player?.runCatching { stop(); release() }
            val mp = MediaPlayer()
            mp.setAudioAttributes(attributes())
            mp.setDataSource(f.absolutePath)
            mp.isLooping = loop
            if (!loop) mp.setOnCompletionListener { it.release(); if (player === it) player = null }
            mp.prepare()
            mp.setVolume(vol(), vol())
            boost(mp.audioSessionId)
            mp.start()
            player = mp
            lastDurationMs = mp.duration
            "playing ${f.name} (${mp.duration} ms, ${describe()})"
        }
    } catch (t: Throwable) {
        Log.w(TAG, "play failed", t)
        "play failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    private fun track(rate: Int, bufferBytes: Int): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(attributes())
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        )
        .setBufferSizeInBytes(bufferBytes)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    /** A soft two-tone hum whose pitch follows [toneHz]; generated, nothing sampled. */
    fun toneOn(hz: Double? = null): String {
        hz?.let { toneHz = it }
        if (toneThread != null) return "tone ${toneHz}Hz"
        val t = Thread({
            val buf = ShortArray(RATE / 20)
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val at = runCatching { track(RATE, maxOf(min, buf.size * 4)) }.getOrElse {
                Log.w(TAG, "tone failed", it); toneThread = null; return@Thread
            }
            at.setVolume(vol())
            boost(at.audioSessionId)
            toneTrack = at
            var p1 = 0.0
            var p2 = 0.0
            var lfo = 0.0
            try {
                at.play()
                while (toneThread === Thread.currentThread()) {
                    val f = toneHz
                    for (i in buf.indices) {
                        p1 += 2 * PI * f / RATE
                        p2 += 2 * PI * f * 1.004 / RATE
                        lfo += 2 * PI * 0.6 / RATE
                        val amp = 0.8 + 0.2 * sin(lfo)
                        val tone = 0.5 * sin(p1) + 0.12 * sin(2 * p1) + 0.05 * sin(3 * p1) + 0.3 * sin(p2)
                        buf[i] = (tone * amp * 9000).toInt().toShort()
                    }
                    if (p1 > 2 * PI * 1000) p1 %= 2 * PI
                    if (p2 > 2 * PI * 1000) p2 %= 2 * PI
                    if (lfo > 2 * PI * 1000) lfo %= 2 * PI
                    at.write(buf, 0, buf.size)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "tone failed", e)
            } finally {
                toneTrack = null
                runCatching { at.stop(); at.release() }
            }
        }, "BYDMateTone")
        toneThread = t
        t.start()
        return "tone on ${toneHz}Hz (usage $usage)"
    }

    fun toneOff(): String { toneThread = null; return "tone off" }

    /** Megaphone: microphone straight to the speaker. Needs the microphone permission. */
    fun micOn(): String {
        if (micThread != null) return "mic already on"
        val inRate = 16000
        val minIn = AudioRecord.getMinBufferSize(inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minIn <= 0) return "microphone unavailable"
        val t = Thread({
            try {
                @Suppress("MissingPermission")
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minIn * 2)
                val out = track(inRate, minIn * 2)
                val buf = ShortArray(minIn / 2)
                out.setVolume(gain)
                boost(out.audioSessionId)
                micTrack = out
                try {
                    rec.startRecording()
                    out.play()
                    while (micThread === Thread.currentThread()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) out.write(buf, 0, n)
                    }
                } finally {
                    micTrack = null
                    runCatching { rec.stop(); rec.release() }
                    runCatching { out.stop(); out.release() }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "megaphone failed", e)
                micThread = null
            }
        }, "BYDMateMegaphone")
        micThread = t
        t.start()
        return "mic on"
    }

    fun micOff(): String { micThread = null; return "mic off" }

    val micActive: Boolean get() = micThread != null

    fun stopAll(): String {
        player?.runCatching { stop(); release() }
        player = null
        toneOff()
        micOff()
        releaseBoosts()
        return "stopped"
    }
}
