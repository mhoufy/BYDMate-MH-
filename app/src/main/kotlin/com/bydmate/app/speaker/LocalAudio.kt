package com.bydmate.app.speaker

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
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
    @Volatile private var gain = 1f
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var toneThread: Thread? = null
    @Volatile var toneHz = 300.0
    @Volatile private var micThread: Thread? = null
    @Volatile private var toneTrack: AudioTrack? = null
    @Volatile private var micTrack: AudioTrack? = null

    private fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun setGainDb(db: Int): String {
        val d = db.coerceIn(-40, 0)
        gain = Math.pow(10.0, d / 20.0).toFloat()
        player?.runCatching { setVolume(gain, gain) }
        toneTrack?.runCatching { setVolume(gain) }
        micTrack?.runCatching { setVolume(gain) }
        return "gain ${d}dB"
    }

    fun play(path: String): String = try {
        val f = File(path)
        if (!f.canRead()) {
            "cannot read $path"
        } else {
            player?.runCatching { stop(); release() }
            val mp = MediaPlayer()
            mp.setAudioAttributes(attributes())
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { it.release(); if (player === it) player = null }
            mp.prepare()
            mp.setVolume(gain, gain)
            mp.start()
            player = mp
            "playing ${f.name} (${mp.duration} ms, usage $usage)"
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
            at.setVolume(gain)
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
                        p2 += 2 * PI * f * 1.5 / RATE
                        lfo += 2 * PI * 3.0 / RATE
                        val amp = 0.75 + 0.25 * sin(lfo)
                        buf[i] = (((0.6 * sin(p1) + 0.3 * sin(p2)) * amp) * 12000).toInt().toShort()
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

    fun stopAll(): String {
        player?.runCatching { stop(); release() }
        player = null
        toneOff()
        micOff()
        return "stopped"
    }
}
