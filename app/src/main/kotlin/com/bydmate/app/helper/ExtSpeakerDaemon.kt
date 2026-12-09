package com.bydmate.app.helper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import dalvik.system.PathClassLoader
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Exterior speaker (personal build), run in the shell-uid helper: the car only lets a privileged
 * process drive its outside speaker. Everything is found by name on the car itself through BYD's
 * own system classes — the amplifier service behind "autoservice"
 * (com.byd.car.feature.amplifier.ICarAmplifierService: setExteriorSpeakerSwitchEnable,
 * setESSEnabled, setESSVolume, setESSAudioSource) and the setting device's outside-broadcast
 * switches — so nothing car-specific is hard-coded and nothing is borrowed from other apps.
 *
 * Verbs (cmd, arg) -> (status, text):
 *   probe                      what this car exposes (for the Settings check)
 *   ess_on  "SOURCE:high|low"  the car's own exterior sound on, e.g. "POWER:high"
 *   ess_off
 *   route_on / route_off       setting-device "outside broadcast" switches
 *   usage   "<int>"            AudioAttributes usage for our own playback (default 12, navigation)
 *   play    "<path>"           play a file through the outside route
 *   tone_on "<hz>" / tone_freq "<hz>" / tone_off   our own synthesized pedestrian hum
 *   mic_on / mic_off           live megaphone: microphone straight to the outside route
 *   stop                       everything of ours off
 */
object ExtSpeakerDaemon {
    private const val TAG = "bydmate_extspk"
    private const val AMP_STUB = "com.byd.car.feature.amplifier.ICarAmplifierService\$Stub"
    private const val AMP_SOURCE = "com.byd.car.feature.amplifier.ESSAudioSource"
    private const val ENUM_PARCEL = "com.byd.car.EnumParcel"
    private const val SETTING_DEVICE = "android.hardware.bydauto.setting.BYDAutoSettingDevice"
    private const val FEATURE_IDS = "android.hardware.bydauto.BYDAutoFeatureIds"
    private val ROUTE_WORDS = listOf("VoiceBroadcast", "OutsideCar", "OutsideVoice", "PASpeaker", "ExternalSpeaker", "ExteriorSpeaker")
    private val FEATURE_WORDS = listOf(
        "AVAS", "EXTERIOR", "EXT_AMP", "PEDESTRIAN", "OUTSIDE", "OUTER", "AMP", "BODYWORK_SPEAKER",
        "SPEAKER", "OUT_VOICE", "EXTERNAL", "MEGAPHONE", "BROADCAST", "HORN", "LOCK_CAR_SOUND", "UE_BROADCAST",
    )
    private val METHOD_WORDS = listOf("amp", "exterior", "outside", "outer", "speaker", "broadcast", "external", "avas", "horn")
    private const val CONSTANTS = "android.hardware.bydauto.BYDAutoConstants"
    /** Car settings BYDMate may write here: only these, never anything else. */
    private val AVAS_WRITABLE = listOf("AUDIO_AVAS_SOUND_SOURCE_SET_SET", "AUDIO_EXTERIOR_SPEAKER_SWITCH_SET")
    private val AVAS_READABLE = listOf(
        "AUDIO_AVAS_SOUND_SOURCE_STATE", "AUDIO_AVAS_SOURCE_TYPE",
        "INSTRUMENT_B_M_PEDESTRIAN_DETECTION_SYSTEM", "TEST_AUDIO_AVAS_SET", "TEST_MCU_AVAS_CONFIGURATION_SET",
    )

    /** (tx, dev, fid, value, write) -> (status, value) through the helper's autoservice link. */
    @Volatile private var io: ((Int, Int, Int, Int, Boolean) -> Pair<Int, Int>)? = null
    private const val RATE = 22050

    @Volatile private var loader: ClassLoader? = null
    @Volatile private var usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var toneThread: Thread? = null
    @Volatile private var toneHz = 300.0
    @Volatile private var micThread: Thread? = null
    /** Linear gain for our own playback, from the dB slider (0 dB = full). */
    @Volatile private var gain = 1f
    @Volatile private var toneTrack: AudioTrack? = null
    @Volatile private var micTrack: AudioTrack? = null

    fun handle(context: Context?, cmd: String, arg: String): Pair<Int, String> = try {
        when (cmd) {
            "probe" -> 0 to probe(context)
            "avas_read" -> 0 to avasRead()
            "avas_set" -> avasSet(arg)
            "ext_route" -> extRoute(arg)
            "rhythm_probe" -> 0 to rhythmProbe(context)
            "rhythm_start" -> rhythmStart()
            "rhythm_stop" -> rhythmStop()
            "rhythm_bands" -> rhythmBands(context, arg)
            "ess_on" -> ess(true, arg)
            "ess_off" -> ess(false, "")
            "route_on" -> route(context, true)
            "route_off" -> route(context, false)
            "usage" -> { usage = arg.toIntOrNull() ?: usage; 0 to "usage=$usage" }
            "gain" -> {
                val db = arg.toFloatOrNull()?.coerceIn(-40f, 0f) ?: 0f
                gain = Math.pow(10.0, db / 20.0).toFloat()
                player?.runCatching { setVolume(gain, gain) }
                toneTrack?.runCatching { setVolume(gain) }
                micTrack?.runCatching { setVolume(gain) }
                0 to "gain ${db}dB"
            }
            "play" -> play(arg)
            "tone_on" -> { toneHz = arg.toDoubleOrNull() ?: toneHz; toneOn(); 0 to "tone on ${toneHz}Hz" }
            "tone_freq" -> { toneHz = arg.toDoubleOrNull() ?: toneHz; 0 to "tone ${toneHz}Hz" }
            "tone_off" -> { toneOff(); 0 to "tone off" }
            "mic_on" -> micOn()
            "mic_off" -> { micOff(); 0 to "mic off" }
            "stop" -> { stopAll(); 0 to "stopped; " + routeOff("stop") }
            else -> -2 to "unknown verb $cmd"
        }
    } catch (t: Throwable) {
        Log.w(TAG, "$cmd($arg) failed", t)
        -1 to "$cmd failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    // ---- BYD classes, found on the car ----

    /** Boot class path first; else BYD system APKs/jars that may carry the amplifier classes. */
    private fun cls(name: String): Class<*>? {
        runCatching { return Class.forName(name) }
        loader?.let { l -> runCatching { return l.loadClass(name) } }
        val candidates = sequenceOf("/system/framework", "/system/app", "/system/priv-app", "/vendor/app", "/product/app")
            .flatMap { root -> File(root).walkTopDown().maxDepth(2).filter { it.isFile } }
            .filter { f ->
                val n = f.name.lowercase()
                (n.endsWith(".jar") || n.endsWith(".apk")) &&
                    (n.contains("auto") || n.contains("car") || n.contains("byd") || n.contains("amplifier"))
            }
        for (f in candidates) {
            val l = runCatching { PathClassLoader(f.absolutePath, ExtSpeakerDaemon::class.java.classLoader) }.getOrNull() ?: continue
            val c = runCatching { l.loadClass(name) }.getOrNull()
            if (c != null) {
                loader = l
                Log.i(TAG, "found $name in ${f.absolutePath}")
                return c
            }
        }
        return null
    }

    private fun autoservice(): IBinder? = runCatching {
        Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "autoservice") as IBinder?
    }.getOrNull()

    private fun amplifier(): Any? {
        val binder = autoservice() ?: return null
        val stub = cls(AMP_STUB) ?: return null
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }

    private fun sourceValue(name: String, paramType: Class<*>): Any? {
        val enumCls = cls(AMP_SOURCE) ?: return null
        val constant = enumCls.enumConstants?.firstOrNull { (it as Enum<*>).name == name.uppercase() }
            ?: enumCls.enumConstants?.firstOrNull()
            ?: return null
        if (paramType.isAssignableFrom(enumCls)) return constant
        val ep = cls(ENUM_PARCEL) ?: return null
        return ep.getDeclaredMethod("wrap", Enum::class.java).apply { isAccessible = true }.invoke(null, constant)
    }

    /** Calls the first one-argument method named [name] on [target], adapting [value] to its type. */
    private fun call1(target: Any, name: String, value: Any): String {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == 1 }
            ?: return "$name: not found"
        val p = m.parameterTypes[0]
        val arg: Any? = when {
            p == java.lang.Boolean.TYPE || p == java.lang.Boolean::class.java -> value == true || value == 1
            p == Integer.TYPE || p == Integer::class.java -> if (value == true) 1 else if (value == false) 0 else value
            value is String -> sourceValue(value, p)
            else -> value
        }
        val r = m.invoke(target, arg)
        return "$name(${arg}) = $r"
    }

    private fun ess(on: Boolean, arg: String): Pair<Int, String> {
        val amp = amplifier() ?: return -1 to "amplifier service not available"
        val parts = arg.split(":")
        val source = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "POWER"
        val high = parts.getOrNull(1) != "low"
        val log = mutableListOf<String>()
        val hasEss = amp.javaClass.methods.any { it.name == "setESSEnabled" }
        if (!hasEss) log += "this car's amplifier has no built-in outside sound player (no setESS*); only the speaker switch is tried"
        if (on) {
            log += runCatching { call1(amp, "setExteriorSpeakerSwitchEnable", true) }.getOrElse { "switch: ${it.cause ?: it}" }
            log += runCatching { call1(amp, "setESSEnabled", true) }.getOrElse { "ess: ${it.cause ?: it}" }
            log += runCatching { call1(amp, "setESSVolume", high) }.getOrElse { "volume: ${it.cause ?: it}" }
            log += runCatching { call1(amp, "setESSAudioSource", source) }.getOrElse { "source: ${it.cause ?: it}" }
        } else {
            log += runCatching { call1(amp, "setESSEnabled", false) }.getOrElse { "ess: ${it.cause ?: it}" }
            log += runCatching { call1(amp, "setExteriorSpeakerSwitchEnable", false) }.getOrElse { "switch: ${it.cause ?: it}" }
        }
        Log.i(TAG, "ess(${if (on) "on" else "off"} $arg): $log")
        return 0 to log.joinToString("\n")
    }

    private fun settingDevice(context: Context?): Any? {
        val c = cls(SETTING_DEVICE) ?: return null
        return runCatching { c.getMethod("getInstance", Context::class.java).invoke(null, context) }.getOrNull()
    }

    private fun route(context: Context?, on: Boolean): Pair<Int, String> {
        val dev = settingDevice(context) ?: return -1 to "setting device not available"
        val hits = dev.javaClass.methods.filter { m ->
            m.name.startsWith("set") && m.parameterTypes.size == 1 && ROUTE_WORDS.any { m.name.contains(it, true) }
        }
        if (hits.isEmpty()) return -1 to "no outside-broadcast switch on this car"
        val log = hits.map { m -> runCatching { call1(dev, m.name, on) }.getOrElse { "${m.name}: ${it.cause ?: it}" } }
        Log.i(TAG, "route($on): $log")
        return 0 to log.joinToString("\n")
    }

    private fun probe(context: Context?): String = buildString {
        appendLine("autoservice: ${autoservice() != null}")
        val stub = cls(AMP_STUB)
        appendLine("amplifier classes: ${stub != null}${loader?.let { " (system apk)" } ?: ""}")
        val amp = runCatching { amplifier() }.getOrNull()
        appendLine("amplifier service: ${amp != null}")
        amp?.javaClass?.methods
            ?.filter { it.declaringClass.name.contains("amplifier", true) || it.name.contains("ESS") || it.name.contains("Speaker") }
            ?.map { m -> m.name + "(" + m.parameterTypes.joinToString { it.simpleName } + ")" }
            ?.distinct()?.sorted()
            ?.forEach { appendLine("  $it") }
        if (amp != null) {
            for (g in listOf("isESSEnabled", "isESSVolumeHigh", "getESSAudioSource", "isExteriorSpeakerSwitchEnable")) {
                val m = amp.javaClass.methods.firstOrNull { it.name == g && it.parameterTypes.isEmpty() } ?: continue
                appendLine("  $g = ${runCatching { m.invoke(amp) }.getOrElse { it.cause ?: it }}")
            }
        }
        cls(AMP_SOURCE)?.enumConstants?.let { appendLine("sound sources: ${it.joinToString { e -> (e as Enum<*>).name }}") }
        val dev = settingDevice(context)
        appendLine("setting device: ${dev != null}")
        dev?.javaClass?.methods?.filter { m -> ROUTE_WORDS.any { m.name.contains(it, true) } }
            ?.map { it.name + "(" + it.parameterTypes.joinToString { p -> p.simpleName } + ")" }?.distinct()?.sorted()
            ?.forEach { appendLine("  $it") }
        cls(FEATURE_IDS)?.declaredFields
            ?.filter { f -> FEATURE_WORDS.any { f.name.contains(it) } }
            ?.mapNotNull { f -> runCatching { f.isAccessible = true; "${f.name}=0x%08X".format(f.getInt(null)) }.getOrNull() }
            ?.take(120)?.let { if (it.isNotEmpty()) appendLine("feature ids:\n  " + it.joinToString("\n  ")) }
        cls(CONSTANTS)?.declaredFields?.filter { it.name.startsWith("BYDAUTO_DEVICE_") }
            ?.mapNotNull { f -> runCatching { f.isAccessible = true; "${f.name.removePrefix("BYDAUTO_DEVICE_")}=${f.getInt(null)}" }.getOrNull() }
            ?.let { appendLine("all car devices: ${it.joinToString()}") }
        // Car device classes (bodywork, audio, setting...) and their speaker/amplifier methods.
        for (n in listOf("bodywork.BYDAutoBodyworkDevice", "audio.BYDAutoAudioDevice", "setting.BYDAutoSettingDevice",
            "multimedia.BYDAutoMultimediaDevice", "light.BYDAutoLightDevice", "special.BYDAutoSpecialDevice")) {
            val c = cls("android.hardware.bydauto.$n")
            if (c == null) { appendLine("$n: not found"); continue }
            val ms = c.methods.filter { m -> METHOD_WORDS.any { m.name.contains(it, true) } }
                .map { it.name + "(" + it.parameterTypes.joinToString { p -> p.simpleName } + ")" }.distinct().sorted()
            appendLine("$n: ${ms.size} matching methods")
            ms.take(60).forEach { appendLine("  $it") }
        }
        ROUTE_NAMES.keys.forEach { r -> appendLine("outside route $r: ${routeId(r)?.second ?: "not on this car"}") }
        append(avasRead())
        appendLine("playback usage: $usage")
    }

    // ---- the car's own AVAS (pedestrian sound) settings ----

    private fun fid(name: String): Int? = runCatching {
        cls(FEATURE_IDS)?.getDeclaredField(name)?.apply { isAccessible = true }?.getInt(null)
    }.getOrNull()

    /** Device ids to try for audio settings: the car's own AUDIO and SETTING device constants. */
    private fun devices(): List<Pair<String, Int>> {
        val c = cls(CONSTANTS) ?: return emptyList()
        return c.declaredFields.filter { f ->
            f.name.startsWith("BYDAUTO_DEVICE_") && (f.name.contains("AUDIO") || f.name.contains("SETTING") || f.name.contains("MULTIMEDIA"))
        }.mapNotNull { f -> runCatching { f.isAccessible = true; f.name.removePrefix("BYDAUTO_DEVICE_") to f.getInt(null) }.getOrNull() }
    }

    private fun avasRead(): String = buildString {
        val link = io ?: return "helper link not ready"
        val devs = devices()
        appendLine("devices: ${devs.joinToString { "${it.first}=${it.second}" }.ifEmpty { "none found" }}")
        for (name in AVAS_READABLE + AVAS_WRITABLE) {
            val f = fid(name) ?: continue
            val reads = devs.joinToString { (dn, d) ->
                val (st, v) = runCatching { link(5, d, f, 0, false) }.getOrDefault(-1 to 0)
                "$dn:${if (st == 0) v.toString() else "err$st/$v"}"
            }
            appendLine("$name = $reads")
        }
    }

    /** arg "FIELD:value[:DEVICE]" — only the AVAS/exterior-speaker settings are accepted. */
    // ---- the car's ambient-light music rhythm (personal build) ----
    // How the car does it, as documented in the DiPlay project (GPL-3.0, BydCarMusicRhythm.kt); written
    // here independently. BYD's audio service starts its own rhythm for its media centre:
    // IAudioService.startAudioOutput("com.byd.mediacenter", token), stopped with stopAudioOutput.
    // On units whose audio service makes no spectrum itself, the lamp controller takes 16 band levels
    // (1..15) through BYDAutoDeviceManager.setIntArray(audioDeviceType, ids, values), the ids starting
    // at 774897672, 4 apart.

    private const val MEDIA_CENTRE = "com.byd.mediacenter"
    private const val BAND_COUNT = 16
    private const val BAND_FIRST_ID = 774897672
    private const val BAND_STEP = 4
    private val rhythmToken = android.os.Binder()
    @Volatile private var rhythmOn = false
    @Volatile private var bandFeed: Pair<Any, java.lang.reflect.Method>? = null
    @Volatile private var bandType = 0

    private fun audioService(): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "audio") as android.os.IBinder
        return checkNotNull(Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder))
    }

    private fun rhythmProbe(context: Context?): String = buildString {
        val svc = runCatching { audioService() }.getOrElse { return "audio service: ${it.message}" }
        val ms = svc.javaClass.methods.filter { it.name.contains("AudioOutput") }
            .map { it.name + "(" + it.parameterTypes.joinToString { p -> p.simpleName } + ")" }
        appendLine("audio service rhythm calls: ${ms.ifEmpty { listOf("none") }.joinToString()}")
        appendLine("band feed: ${runCatching { feed(context); "ready (audio device type $bandType)" }.getOrElse { "unavailable: ${it.message}" }}")
        appendLine("rhythm running: $rhythmOn")
    }

    private fun rhythmStart(): Pair<Int, String> {
        if (rhythmOn) return 0 to "rhythm already on"
        return try {
            val svc = audioService()
            svc.javaClass.getMethod("startAudioOutput", String::class.java, android.os.IBinder::class.java)
                .invoke(svc, MEDIA_CENTRE, rhythmToken)
            rhythmOn = true
            0 to "rhythm on"
        } catch (t: Throwable) {
            -1 to "rhythm start failed: ${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message}"
        }
    }

    /** Always asks the car to stop, even after a helper restart forgot that it was on. */
    private fun rhythmStop(): Pair<Int, String> {
        return try {
            val svc = audioService()
            val two = runCatching {
                svc.javaClass.getMethod("stopAudioOutput", String::class.java, android.os.IBinder::class.java)
            }.getOrNull()
            if (two != null) two.invoke(svc, MEDIA_CENTRE, rhythmToken)
            else svc.javaClass.getMethod("stopAudioOutput", String::class.java).invoke(svc, MEDIA_CENTRE)
            rhythmOn = false
            0 to "rhythm off"
        } catch (t: Throwable) {
            rhythmOn = false
            -1 to "rhythm stop failed: ${(t.cause ?: t).message}"
        }
    }

    private fun feed(context: Context?): Pair<Any, java.lang.reflect.Method> {
        bandFeed?.let { return it }
        val ctx = checkNotNull(context) { "no context" }
        val mc = Class.forName("android.hardware.bydauto.BYDAutoDeviceManager")
        val manager = checkNotNull(mc.getMethod("getInstance", Context::class.java).invoke(null, ctx))
        val set = mc.methods.first {
            it.name == "setIntArray" && it.parameterTypes.contentEquals(
                arrayOf(Int::class.javaPrimitiveType, IntArray::class.java, IntArray::class.java))
        }
        val ac = Class.forName("android.hardware.bydauto.audio.BYDAutoAudioDevice")
        val dev = checkNotNull(ac.getMethod("getInstance", Context::class.java).invoke(null, ctx))
        bandType = (ac.getMethod("getDevicetype").invoke(dev) as Number).toInt()
        return (manager to set).also { bandFeed = it }
    }

    private val bandIds = IntArray(BAND_COUNT) { BAND_FIRST_ID + BAND_STEP * it }

    private fun rhythmBands(context: Context?, arg: String): Pair<Int, String> {
        val v = arg.trim().split(' ').mapNotNull { it.toIntOrNull() }
        if (v.size != BAND_COUNT || v.any { it !in 1..15 }) return -1 to "need 16 values 1..15"
        return try {
            val (m, set) = feed(context)
            val r = (set.invoke(m, bandType, bandIds, v.toIntArray()) as Number).toInt()
            (if (r == 0) 0 else -1) to "bands -> $r"
        } catch (t: Throwable) {
            -1 to "bands failed: ${(t.cause ?: t).message}"
        }
    }

    // ---- the outside route (personal build) ----
    // Documented by the BYD Assistant NG project (GPL-3.0, docs/byd-internals/exterior-speaker.md):
    // while the navigation route is on, the car's navigation stream is heard outside only; the media
    // route sends the whole music output outside. Values 0/1 only, on the audio device.
    // This helper owns the switch: every switch-on carries a hold time, and it switches the route
    // off by itself when the hold runs out (at most ROUTE_MAX_MS), so it never stays on by accident.

    private const val ROUTE_MAX_MS = 60_000L
    private const val NAVI_ROUTE_RAW_ID = 0xAA000282.toInt()
    private val ROUTE_NAMES = mapOf(
        "navi" to "ADAS_UE_BROADCAST_POSITION_SET",
        "media" to "AUDIO_LOCK_CAR_SOUND_EFFECT_PLAYBACK_STATUS_SET",
    )
    private const val AUDIO_DEVICE = 1002
    private const val AC_DEVICE_FALLBACK = 1000
    @Volatile private var routeOn: String? = null
    @Volatile private var routeOffAt = 0L
    @Volatile private var routeWatch: Thread? = null

    private fun routeId(route: String): Pair<Int, String>? {
        val name = ROUTE_NAMES[route] ?: return null
        fid(name)?.let { return it to "$name=0x%08X".format(it) }
        return if (route == "navi") NAVI_ROUTE_RAW_ID to "$name not named on this car; raw id 0x%08X".format(NAVI_ROUTE_RAW_ID) else null
    }

    private fun writeRoute(route: String, value: Int): String {
        val link = io ?: return "helper link not ready"
        val (id, label) = routeId(route) ?: return "$route route: not on this car"
        val devs = if (route == "media") listOf(AUDIO_DEVICE, AC_DEVICE_FALLBACK) else listOf(AUDIO_DEVICE)
        val out = StringBuilder(label)
        for (d in devs) {
            val (st, v) = runCatching { link(6, d, id, value, true) }.getOrDefault(-1 to 0)
            out.append("; dev $d write $value -> status $st ($v)")
            if (st == 0) break
        }
        Log.i(TAG, "route $route=$value: $out")
        return out.toString()
    }

    /** arg "navi:on:holdMs" | "media:on:holdMs" | "off" */
    private fun extRoute(arg: String): Pair<Int, String> {
        val p = arg.split(":")
        if (p.firstOrNull() == "off") return 0 to routeOff("asked")
        val route = p.getOrNull(0).orEmpty()
        if (route !in ROUTE_NAMES) return -1 to "unknown route $route"
        val hold = (p.getOrNull(2)?.toLongOrNull() ?: 5_000L).coerceIn(500L, ROUTE_MAX_MS)
        val prev = routeOn
        if (prev != null && prev != route) routeOff("switching")
        val text = if (routeOn == route) "held" else writeRoute(route, 1)
        routeOn = route
        routeOffAt = System.currentTimeMillis() + hold
        ensureWatch()
        return 0 to text
    }

    @Synchronized
    private fun routeOff(why: String): String {
        val r = routeOn ?: return "route already off"
        routeOn = null
        val text = writeRoute(r, 0)
        Log.i(TAG, "route off ($why): $text")
        return text
    }

    private fun ensureWatch() {
        if (routeWatch?.isAlive == true) return
        routeWatch = Thread({
            while (true) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                if (routeOn != null && System.currentTimeMillis() > routeOffAt) routeOff("hold ran out")
            }
        }, "ExtRouteWatch").apply { isDaemon = true; start() }
    }

    private fun avasSet(arg: String): Pair<Int, String> {
        val link = io ?: return -1 to "helper link not ready"
        val parts = arg.split(":")
        val name = parts.getOrNull(0).orEmpty()
        if (name !in AVAS_WRITABLE) return -1 to "not allowed: $name"
        val value = parts.getOrNull(1)?.toIntOrNull() ?: return -1 to "no value"
        val f = fid(name) ?: return -1 to "$name not on this car"
        val devs = devices().let { all ->
            parts.getOrNull(2)?.let { want -> all.filter { it.first == want } }?.takeIf { it.isNotEmpty() } ?: all
        }
        val log = devs.map { (dn, d) ->
            val (st, v) = runCatching { link(6, d, f, value, true) }.getOrDefault(-1 to 0)
            "$dn: write $value -> status $st ($v)"
        }
        Log.i(TAG, "avas_set $arg: $log")
        return 0 to (log.joinToString("\n") + "\n\nafter:\n" + avasRead())
    }

    // ---- our own playback ----

    private fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun play(path: String): Pair<Int, String> {
        val f = File(path)
        if (!f.canRead()) return -1 to "cannot read $path"
        player?.runCatching { stop(); release() }
        val mp = MediaPlayer()
        mp.setAudioAttributes(attributes())
        mp.setDataSource(f.absolutePath)
        mp.setOnCompletionListener { it.release(); if (player === it) player = null }
        mp.prepare()
        mp.setVolume(gain, gain)
        mp.start()
        player = mp
        return 0 to "playing ${f.name} (${mp.duration} ms)"
    }

    private fun track(bufferBytes: Int): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(attributes())
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        )
        .setBufferSizeInBytes(bufferBytes)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    /** A soft two-tone hum whose pitch follows [toneHz]; our own sound, nothing sampled. */
    private fun toneOn() {
        if (toneThread != null) return
        val t = Thread {
            val buf = ShortArray(RATE / 20)
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val at = track(maxOf(min, buf.size * 4))
            at.setVolume(gain)
            toneTrack = at
            at.play()
            var phase1 = 0.0
            var phase2 = 0.0
            var lfo = 0.0
            try {
                while (toneThread === Thread.currentThread()) {
                    val f = toneHz
                    for (i in buf.indices) {
                        phase1 += 2 * PI * f / RATE
                        phase2 += 2 * PI * f * 1.5 / RATE
                        lfo += 2 * PI * 3.0 / RATE
                        val amp = 0.75 + 0.25 * sin(lfo)
                        val s = (0.6 * sin(phase1) + 0.3 * sin(phase2)) * amp
                        buf[i] = (s * 12000).toInt().toShort()
                    }
                    if (phase1 > 2 * PI * 1000) phase1 %= 2 * PI
                    if (phase2 > 2 * PI * 1000) phase2 %= 2 * PI
                    at.write(buf, 0, buf.size)
                }
            } finally {
                runCatching { at.stop(); at.release() }
            }
        }
        toneThread = t
        t.start()
    }

    private fun toneOff() {
        toneThread = null
    }

    private fun micOn(): Pair<Int, String> {
        if (micThread != null) return 0 to "mic already on"
        val inRate = 16000
        val minIn = AudioRecord.getMinBufferSize(inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minIn <= 0) return -1 to "microphone unavailable"
        val t = Thread {
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minIn * 2)
            val out = AudioTrack.Builder()
                .setAudioAttributes(attributes())
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(inRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setBufferSizeInBytes(minIn * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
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
            } catch (e: Throwable) {
                Log.w(TAG, "megaphone failed", e)
            } finally {
                runCatching { rec.stop(); rec.release() }
                runCatching { out.stop(); out.release() }
            }
        }
        micThread = t
        t.start()
        return 0 to "mic on"
    }

    private fun micOff() {
        micThread = null
    }

    private fun stopAll() {
        player?.runCatching { stop(); release() }
        player = null
        toneOff()
        micOff()
    }

    /** Binder glue: request writeString(cmd), writeString(arg) -> reply writeInt(status), writeString(text). */
    fun transact(
        context: Context?,
        data: Parcel,
        reply: Parcel?,
        link: (Int, Int, Int, Int, Boolean) -> Pair<Int, Int>,
    ) {
        io = link
        val cmd = data.readString().orEmpty()
        val arg = data.readString().orEmpty()
        val (status, text) = handle(context, cmd, arg)
        reply?.writeInt(status)
        reply?.writeString(text)
    }
}
