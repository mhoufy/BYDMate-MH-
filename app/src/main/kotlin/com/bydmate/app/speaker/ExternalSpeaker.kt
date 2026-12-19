package com.bydmate.app.speaker

import android.content.Context
import android.util.Log
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.vehicle.HelperClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin

/**
 * Exterior speaker features (personal build): lock/unlock chimes, a forward low-speed pedestrian
 * warning, playing a chosen file and a live megaphone. The speaker itself is driven by the
 * shell-uid helper ([com.bydmate.app.helper.ExtSpeakerDaemon]); this class decides when.
 *
 * Every sound is our own: the chimes and the hum are generated here, and the pedestrian warning
 * can instead use the car's own exterior sound (BYD's ESS sources). File and megaphone only
 * work in P, so nothing but the warning ever plays outside while driving.
 */
@Singleton
class ExternalSpeaker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val helper: HelperClient,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private var scope: CoroutineScope? = null
    @Volatile private var lastLock: Int? = null
    @Volatile private var pedOn = false
    @Volatile private var pedSound = ""
    @Volatile private var lastFreqSent = 0
    @Volatile var lastData: DiParsData? = null
        private set

    init {
        instance = this
    }

    val enabled get() = prefs.getBoolean(KEY_ENABLED, false)
    val lockSounds get() = prefs.getBoolean(KEY_LOCK_SOUNDS, true)
    val pedEnabled get() = prefs.getBoolean(KEY_PED, true)
    val pedKmh get() = prefs.getInt(KEY_PED_KMH, DEFAULT_PED_KMH)
    // The car's own outside clips (AVAS/Power/Sci-fi) do not exist on this car: only the hum or your file.
    val pedSoundPref: String
        get() = (prefs.getString(KEY_PED_SOUND, SOUND_HUM) ?: SOUND_HUM).let { if (it == SOUND_FILE) it else SOUND_HUM }

    /** "My sound" without a chosen file plays the hum. */
    private val effectivePedSound: String
        get() = pedSoundPref.let { if (it == SOUND_FILE && !hasCustom(KIND_WARNING)) SOUND_HUM else it }

    /** Ambient light following any music player (Settings > Sounds). */
    val rhythm: MusicRhythm by lazy { MusicRhythm(context) { c, a -> send(c, a) } }

    fun start(scope: CoroutineScope) {
        runCatching { com.bydmate.app.parked.ParkedCheckIn.schedule(context) }
        this.scope = scope
    }

    fun stop() {
        val s = scope ?: return
        s.launch(Dispatchers.IO) { LocalAudio.stopAll(); send("ess_off"); if (rhythm.running) rhythm.stop() }
        pedOn = false
    }

    /** Called on every vehicle poll (about once a second while the car is on). */
    fun onPollSnapshot(data: DiParsData) {
        lastData = data
        rhythm.tick()
        val s = scope ?: return
        if (!enabled) {
            if (pedOn) s.launch(Dispatchers.IO) { pedestrian(false, null) }
            lastLock = data.lockFL
            return
        }
        val lock = data.lockFL
        val prev = lastLock
        lastLock = lock
        // Only key/handle locking: the car also unlocks by itself on P and locks by itself when
        // driving off, both while it is switched on (powerState 2) — those stay silent.
        val carOn = data.powerState == POWER_DRIVE
        if (lockSounds && !carOn && prev != null && lock != null && prev != lock) {
            if (prev == LOCK_UNLOCKED && lock == LOCK_LOCKED) s.launch(Dispatchers.IO) { playChime(locked = true) }
            if (prev == LOCK_LOCKED && lock == LOCK_UNLOCKED) s.launch(Dispatchers.IO) { playChime(locked = false) }
        }
        // Forward creep in D only: the car already sounds its own reverse warning.
        val speed = data.speed
        // Silent while standing still; starts once the car moves and grows louder with speed.
        val want = pedEnabled && data.gear == GEAR_D && speed != null && speed in 1 until pedKmh
        if (want && speed != null) LocalAudio.setLevel(levelFor(speed))
        if (want != pedOn || (want && pedSound != effectivePedSound)) {
            s.launch(Dispatchers.IO) { pedestrian(want, speed) }
        } else if (want && pedSound == SOUND_HUM && speed != null) {
            val hz = humHz(speed)
            if (kotlin.math.abs(hz - lastFreqSent) >= 8) {
                lastFreqSent = hz
                LocalAudio.toneHz = hz.toDouble()
            }
        }
    }

    private suspend fun pedestrian(on: Boolean, speed: Int?) = mutex.withLock {
        // The car's own AVAS runs by itself once switched on in Settings: nothing to drive here.
        if (pedSoundPref == SOUND_AVAS && !pedOn) return@withLock
        // Turn off whatever source was running before switching.
        if (pedOn) {
            if (pedSound == SOUND_HUM || pedSound == SOUND_FILE) {
                if (pedSound == SOUND_HUM) LocalAudio.toneOff() else LocalAudio.stopPlayer()
                pedOn = false
                routeOffSoon()
            } else {
                send("ess_off")
            }
            pedOn = false
        }
        if (!on) return@withLock
        val sound = pedSoundPref
        LocalAudio.setLevel(levelFor(speed ?: 1))
        if (sound == SOUND_FILE && hasCustom(KIND_WARNING)) {
            applyWarningOutput()
            LocalAudio.play(customFile(KIND_WARNING).absolutePath, loop = true)
            pedOn = true
            pedSound = sound
            if (pedOutside) holdRouteWhile { pedOn && pedSound == SOUND_FILE }
        } else if (sound == SOUND_HUM || sound == SOUND_FILE) {
            // "My sound" without a file chosen yet falls back to the hum.
            applyWarningOutput()
            lastFreqSent = humHz(speed ?: 0)
            LocalAudio.toneOn(lastFreqSent.toDouble())
            pedOn = true
            pedSound = SOUND_HUM
            if (pedOutside) holdRouteWhile { pedOn && pedSound == SOUND_HUM }
        } else {
            send("ess_on", "$sound:high")
            pedSound = sound
            pedOn = true
        }
    }

    private fun humHz(speed: Int) = 200 + speed.coerceIn(0, 40) * 6

    /** 35% at walking pace up to 100% at the warning's top speed. */
    private fun levelFor(speed: Int): Float =
        0.35f + 0.65f * ((speed - 1).toFloat() / (pedKmh - 1).coerceAtLeast(1)).coerceIn(0f, 1f)

    val pedGainDb: Int get() = prefs.getInt(KEY_PED_GAIN_DB, DEFAULT_PED_GAIN_DB)
    val pedOutside: Boolean get() = prefs.getString(KEY_PED_OUTPUT, OUTPUT_OUTSIDE) != OUTPUT_CABIN

    /** The D warning's own output and volume (cabin lets the driver hear it while choosing). */
    private suspend fun applyWarningOutput(): String {
        LocalAudio.setGainDb(pedGainDb)
        LocalAudio.outside = pedOutside
        LocalAudio.boostDb = minOf(BOOST_BASE_DB + pedGainDb, WARNING_BOOST_CAP_DB).coerceAtLeast(0)
        if (!pedOutside) {
            LocalAudio.usage = USAGE_CABIN
            return "cabin"
        }
        val r = routeOn(ROUTE_FIRST_HOLD_MS)
        kotlinx.coroutines.delay(ROUTE_SETTLE_MS)
        return r
    }

    private var heartbeat: kotlinx.coroutines.Job? = null
    private val ownScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** Opens the outside route for [holdMs]; the helper switches it off by itself afterwards. */
    private suspend fun routeOn(holdMs: Long): String = send("ext_route", "navi:on:$holdMs")

    /** For continuous sounds (hum, megaphone): keep re-holding the route while [active]. */
    private fun holdRouteWhile(active: () -> Boolean) {
        heartbeat?.cancel()
        heartbeat = ownScope.launch {
            while (active()) {
                routeOn(ROUTE_HEARTBEAT_HOLD_MS)
                kotlinx.coroutines.delay(ROUTE_HEARTBEAT_MS)
            }
        }
    }

    private suspend fun routeOffSoon() {
        heartbeat?.cancel()
        kotlinx.coroutines.delay(ROUTE_TAIL_MS)
        send("ext_route", "off")
    }

    val outsideOutput get() = prefs.getString(KEY_OUTPUT, OUTPUT_OUTSIDE) != OUTPUT_CABIN
    val gainDb get() = prefs.getInt(KEY_GAIN_DB, 0)

    /**
     * Where our own sounds go before each play: outside (navigation usage through the outside
     * route) or the cabin speakers (plain media usage) to check a sound first; plus the dB gain.
     * The pedestrian warning always goes outside.
     */
    private suspend fun applyOutput(forceOutside: Boolean = false, boostCapDb: Int = Int.MAX_VALUE): String {
        LocalAudio.setLevel(1f)
        LocalAudio.setGainDb(gainDb)
        val out = forceOutside || outsideOutput
        LocalAudio.outside = out
        LocalAudio.boostDb = minOf(BOOST_BASE_DB + gainDb, boostCapDb).coerceAtLeast(0)
        if (!out) {
            LocalAudio.usage = USAGE_CABIN
            return "cabin"
        }
        val r = routeOn(ROUTE_FIRST_HOLD_MS)
        kotlinx.coroutines.delay(ROUTE_SETTLE_MS)
        return r
    }

    /** Plays a file; outside, the route is held for the sound's length plus the output's tail. */
    private suspend fun playNow(path: String): String {
        val route = applyOutput()
        val res = LocalAudio.play(path)
        if (LocalAudio.outside) routeOn(LocalAudio.lastDurationMs + ROUTE_TAIL_MS)
        return "$res\nroute: $route"
    }

    private suspend fun playChime(locked: Boolean) {
        playNow(chimeFile(locked).absolutePath)
    }

    // ---- actions from Settings ----

    val parked: Boolean
        get() {
            val d = lastData ?: return true
            return d.gear == GEAR_P || (d.gear == null && (d.speed ?: 0) == 0)
        }

    suspend fun probe(): String {
        val r = helper.extSpeaker("probe")?.second ?: "The BYDMate helper did not answer (ADB helper not running or outdated)."
        return r + "\n" + audioOutputs()
    }

    /** Android's audio outputs as the app sees them: an outside speaker may show up as its own bus. */
    private fun audioOutputs(): String = runCatching {
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val devs = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        "audio outputs (${devs.size}):\n" + devs.joinToString("\n") { d ->
            "  id=${d.id} type=${d.type} name=${d.productName} address=${d.address}"
        }
    }.getOrElse { "audio outputs: ${it.message}" }

    suspend fun testCarSound(source: String): String {
        val on = send("ess_on", "$source:high")
        kotlinx.coroutines.delay(TEST_MS)
        val off = send("ess_off")
        return "on:\n$on\n\noff:\n$off"
    }

    /** Plays the chosen D warning (your file or the hum) for a few seconds. */
    suspend fun testWarning(): String {
        val route = applyWarningOutput()
        LocalAudio.setLevel(1f)
        if (pedSoundPref != SOUND_FILE || !hasCustom(KIND_WARNING)) {
            if (LocalAudio.outside) routeOn(TEST_MS + ROUTE_TAIL_MS)
            val on = LocalAudio.toneOn(humHz(pedKmh / 2).toDouble())
            kotlinx.coroutines.delay(TEST_MS)
            LocalAudio.toneOff()
            if (LocalAudio.outside) routeOffSoon()
            return "$on\nroute: $route"
        }
        if (LocalAudio.outside) routeOn(TEST_MS + ROUTE_TAIL_MS)
        val r = LocalAudio.play(customFile(KIND_WARNING).absolutePath, loop = true)
        kotlinx.coroutines.delay(TEST_MS)
        LocalAudio.stopPlayer()
        if (LocalAudio.outside) routeOffSoon()
        return "$r\nroute: $route"
    }

    suspend fun testHum(): String {
        val route = applyOutput()
        if (LocalAudio.outside) routeOn(TEST_MS + ROUTE_TAIL_MS)
        val on = LocalAudio.toneOn(300.0)
        kotlinx.coroutines.delay(TEST_MS)
        LocalAudio.toneOff()
        if (LocalAudio.outside) routeOffSoon()
        return "$on\nroute: $route"
    }

    suspend fun testChime(locked: Boolean): String = playNow(chimeFile(locked).absolutePath)

    /** Copies the chosen audio next to the chimes (a place the helper can read) and plays it. */
    suspend fun playFile(open: () -> InputStream?): String {
        if (!parked) return "Only in P."
        val dir = soundDir()
        val f = File(dir, "user_sound")
        open()?.use { input -> f.outputStream().use { input.copyTo(it) } } ?: return "Could not read the file."
        return playNow(f.absolutePath)
    }

    suspend fun megaphone(on: Boolean): String {
        if (on && !parked) return "Only in P."
        if (!on) {
            val r = LocalAudio.micOff()
            if (LocalAudio.outside) routeOffSoon()
            return r
        }
        // No loudness boost beyond a little: the cabin microphone hears the outside speaker.
        val route = applyOutput(boostCapDb = MEGAPHONE_BOOST_CAP_DB)
        val r = LocalAudio.micOn()
        if (LocalAudio.outside) holdRouteWhile { LocalAudio.micActive }
        return "$r\nroute: $route"
    }

    /** Current AVAS settings as the car reports them. */
    suspend fun avasRead(): String = send("avas_read")

    /** Writes one of the car's AVAS settings and returns the read-back. */
    suspend fun avasSet(field: String, value: Int): String = send("avas_set", "$field:$value")

    suspend fun stopAll(): String {
        pedOn = false
        heartbeat?.cancel()
        val r = LocalAudio.stopAll()
        send("ess_off")
        return r + "\n" + send("ext_route", "off")
    }

    private suspend fun send(cmd: String, arg: String = ""): String {
        var r = runCatching { helper.extSpeaker(cmd, arg) }.getOrNull()
        if (r == null) {
            kotlinx.coroutines.delay(RETRY_MS)
            r = runCatching { helper.extSpeaker(cmd, arg) }.getOrNull()
        }
        val text = r?.second ?: run {
            val alive = runCatching { helper.isAlive() }.getOrNull()
            val ver = runCatching { helper.daemonVersion() }.getOrNull()
            "helper did not answer $cmd (helper alive: $alive, helper version: $ver)"
        }
        Log.i(TAG, "$cmd($arg) -> ${r?.first} $text")
        return text
    }

    // ---- our own chimes ----

    private fun soundDir(): File =
        (context.getExternalFilesDir("speaker") ?: File(context.filesDir, "speaker")).apply { mkdirs() }

    /** The driver's own sound for [kind] (lock, unlock, warning), or a missing file. */
    fun customFile(kind: String): File = File(soundDir(), "custom_$kind")

    fun hasCustom(kind: String): Boolean = customFile(kind).let { it.isFile && it.length() > 0 }

    /** Stores the chosen audio as the driver's own [kind] sound and plays it once (as set: cabin/outside). */
    suspend fun setCustom(kind: String, open: () -> InputStream?): String {
        val f = customFile(kind)
        open()?.use { input -> f.outputStream().use { input.copyTo(it) } } ?: return "Could not read the file."
        return "Saved as your $kind sound.\n" + playNow(f.absolutePath)
    }

    fun clearCustom(kind: String): String {
        customFile(kind).delete()
        prefs.edit().remove(KEY_CUSTOM_NAME + kind).apply()
        return "Back to BYDMate's own $kind sound."
    }

    // ---- sound library: the driver's own sounds, kept on this car only (never in the app) ----

    fun libraryDir(): File = File(soundDir(), "library").apply { mkdirs() }

    fun libraryFiles(): List<File> =
        libraryDir().listFiles()?.filter { it.isFile && isAudio(it.name) }?.sortedBy { it.name.lowercase() }.orEmpty()

    fun customName(kind: String): String? = prefs.getString(KEY_CUSTOM_NAME + kind, null)?.takeIf { hasCustom(kind) }

    private fun isAudio(name: String) = name.substringAfterLast('.', "").lowercase() in AUDIO_EXT

    private fun safeName(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{N}._ ()+\\-]"), "_").take(100)

    /** Imports one audio file, or every audio file in a zip (Mac "._" leftovers skipped). Returns the count. */
    fun importToLibrary(name: String, open: () -> InputStream?): Int {
        val input = open() ?: return 0
        input.use { stream ->
            if (!name.endsWith(".zip", true)) {
                if (!isAudio(name)) return 0
                File(libraryDir(), safeName(name)).outputStream().use { stream.copyTo(it) }
                return 1
            }
            var n = 0
            java.util.zip.ZipInputStream(stream).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val base = e.name.substringAfterLast('/')
                    if (e.isDirectory || e.name.contains("__MACOSX") || base.startsWith("._") || !isAudio(base)) continue
                    File(libraryDir(), safeName(base)).outputStream().use { zip.copyTo(it) }
                    n++
                }
            }
            return n
        }
    }

    /** Imports audio files and zips sent with Phone transfer (Download/BYDMate-Transfer). */
    fun importFromTransfer(): String {
        val dir = com.bydmate.app.transfer.PhoneTransfer.folder(context)
        val files = dir.listFiles()?.filter { it.isFile && (isAudio(it.name) || it.name.endsWith(".zip", true)) }.orEmpty()
        if (files.isEmpty()) return "No sounds or zips in ${dir.absolutePath}"
        val n = files.sumOf { f -> runCatching { importToLibrary(f.name) { f.inputStream() } }.getOrDefault(0) }
        return "Imported $n sound(s) from ${files.size} file(s). Library: ${libraryFiles().size} sounds."
    }

    /** Uses a library sound as the [kind] sound. */
    fun assignFromLibrary(kind: String, file: File): String {
        file.copyTo(customFile(kind), overwrite = true)
        prefs.edit().putString(KEY_CUSTOM_NAME + kind, file.nameWithoutExtension).apply()
        return "${file.nameWithoutExtension} is now your $kind sound."
    }

    suspend fun preview(file: File): String = playNow(file.absolutePath)

    /** Empties the library. Sounds already chosen for lock, unlock or the warning keep working (they are copies). */
    fun clearLibrary(): String {
        val n = libraryFiles().size
        libraryDir().listFiles()?.forEach { it.delete() }
        return "Removed $n sound(s) from the library."
    }

    fun deleteFromLibrary(file: File): String {
        file.delete()
        return "Removed ${file.name}"
    }

    private fun chimeFile(locked: Boolean): File {
        val custom = customFile(if (locked) KIND_LOCK else KIND_UNLOCK)
        if (hasCustom(if (locked) KIND_LOCK else KIND_UNLOCK)) return custom
        val f = File(soundDir(), if (locked) "chime_lock.wav" else "chime_unlock.wav")
        if (!f.exists()) {
            // Lock: two falling notes. Unlock: two rising notes. Soft sine with a short fade.
            val notes = if (locked) listOf(988.0, 740.0) else listOf(740.0, 988.0)
            f.writeBytes(wav(notes, noteMs = 160, gapMs = 40))
        }
        return f
    }

    private fun wav(notes: List<Double>, noteMs: Int, gapMs: Int): ByteArray {
        val rate = 22050
        val samples = ArrayList<Short>()
        for (hz in notes) {
            val n = rate * noteMs / 1000
            for (i in 0 until n) {
                val env = minOf(1.0, i / (rate * 0.01), (n - i) / (rate * 0.06))
                samples += (sin(2 * PI * hz * i / rate) * env * 14000).toInt().toShort()
            }
            repeat(rate * gapMs / 1000) { samples += 0 }
        }
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { data.putShort(it) }
        val body = data.array()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + body.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(rate); h.putInt(rate * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(body.size)
        return h.array() + body
    }

    companion object {
        private const val RETRY_MS = 1_000L
        private const val ROUTE_FIRST_HOLD_MS = 4_000L
        private const val ROUTE_SETTLE_MS = 300L
        private const val ROUTE_TAIL_MS = 600L
        private const val ROUTE_HEARTBEAT_MS = 1_500L
        private const val ROUTE_HEARTBEAT_HOLD_MS = 4_000L
        /** The outside route is too quiet unboosted; the dB slider takes this down to +15. */
        private const val BOOST_BASE_DB = 45
        private const val MEGAPHONE_BOOST_CAP_DB = 12
        private const val WARNING_BOOST_CAP_DB = 30
        const val KEY_PED_GAIN_DB = "ped_gain_db"
        const val KEY_PED_OUTPUT = "ped_output"
        const val DEFAULT_PED_GAIN_DB = -12
        private const val TAG = "ExternalSpeaker"
        const val PREFS = "external_speaker"
        const val KEY_ENABLED = "enabled"
        const val KEY_LOCK_SOUNDS = "lock_sounds"
        const val KEY_PED = "pedestrian"
        const val KEY_PED_KMH = "pedestrian_kmh"
        const val KEY_PED_SOUND = "pedestrian_sound"
        const val DEFAULT_PED_KMH = 20
        const val SOUND_POWER = "POWER"
        const val SOUND_SCI_FI = "SCI_FI"
        const val SOUND_HUM = "HUM"
        const val SOUND_AVAS = "AVAS"
        const val SOUND_FILE = "FILE"
        private const val POWER_DRIVE = 2
        const val KIND_LOCK = "lock"
        const val KIND_UNLOCK = "unlock"
        const val KIND_WARNING = "warning"
        private const val KEY_CUSTOM_NAME = "custom_name_"
        private val AUDIO_EXT = setOf("wav", "ogg", "mp3", "m4a", "aac", "flac", "opus")
        const val KEY_OUTPUT = "output"
        const val OUTPUT_OUTSIDE = "outside"
        const val OUTPUT_CABIN = "cabin"
        const val KEY_GAIN_DB = "gain_db"
        private const val USAGE_OUTSIDE = 12 // AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        private const val USAGE_CABIN = 1 // AudioAttributes.USAGE_MEDIA
        const val AVAS_SOURCE = "AUDIO_AVAS_SOUND_SOURCE_SET_SET"
        const val AVAS_SWITCH = "AUDIO_EXTERIOR_SPEAKER_SWITCH_SET"
        private const val GEAR_P = 1
        private const val GEAR_D = 4
        private const val LOCK_UNLOCKED = 1
        private const val LOCK_LOCKED = 2
        private const val TEST_MS = 5_000L

        /** Set once Hilt builds the singleton; the Settings card reaches the controller through it. */
        @Volatile var instance: ExternalSpeaker? = null
            private set
    }
}
