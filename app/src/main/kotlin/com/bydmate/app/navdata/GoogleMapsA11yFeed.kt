package com.bydmate.app.navdata

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Google Maps guidance read from its navigation screen through the accessibility service,
 * for cars where notification access does not work (personal build). Runs only while the HUD
 * feed is on ([NavA11yFeed.enabled]); reads at most every [DEBOUNCE_MS] on events, and every
 * [TIMER_READ_MS] while a route is active so a standing car keeps its arrow.
 *
 * Every distinct screen text set is logged once (tag GoogleMapsA11y) so a diagnostic recording
 * shows exactly what Google Maps exposes when a turn is not understood.
 */
object GoogleMapsA11yFeed {
    private const val TAG = "GoogleMapsA11y"
    private const val DEBOUNCE_MS = 700L
    private const val TIMER_READ_MS = 5_000L
    private const val MAX_NODES = 400
    private const val MAX_LOG_CHARS = 1500

    @Volatile private var lastReadMs = 0L
    @Volatile private var lastLogged = ""
    @Volatile private var timer: Handler? = null
    @Volatile private var service: AccessibilityService? = null

    // What the check button in Settings shows: the last thing this reader saw and did.
    @Volatile private var events = 0L
    @Volatile private var lastEventMs = 0L
    @Volatile private var lastRootMs = 0L
    @Volatile private var lastNoRootMs = 0L
    @Volatile private var lastTexts: List<String> = emptyList()
    @Volatile private var lastFields: GoogleMapsNav.Fields? = null
    @Volatile private var lastFeedMs = 0L

    @Volatile private var mapsPackage = ""
    // Apps the accessibility service heard from lately, newest first: shows the real package
    // name of a repackaged Google Maps when nothing matches.
    private val recentApps = ArrayDeque<String>()

    @Synchronized private fun noteApp(pkg: String) {
        if (recentApps.firstOrNull() == pkg) return
        recentApps.remove(pkg)
        recentApps.addFirst(pkg)
        while (recentApps.size > 10) recentApps.removeLast()
    }

    @Synchronized private fun recentAppsText(): String = recentApps.joinToString(", ")

    /** Plain-text status for the Settings check, newest facts first. */
    fun status(nowMs: Long = System.currentTimeMillis()): String {
        fun ago(ms: Long) = if (ms == 0L) "never" else "${(nowMs - ms) / 1000}s ago"
        val hub = NavGuidanceHub.snapshot(nowMs)
        return buildString {
            appendLine("HUD reader on: ${NavA11yFeed.enabled}")
            appendLine("Accessibility service connected: ${service != null}")
            appendLine("Google Maps events: $events (last ${ago(lastEventMs)}) ${mapsPackage}")
            appendLine("HUD route: ${NavGuidanceHub.routeSummary(nowMs)}")
            append(NavSourceProbe.report(nowMs))
            appendLine("Screen read: ${ago(lastRootMs)}; window not found: ${ago(lastNoRootMs)}")
            appendLine("Parsed: ${lastFields ?: "nothing recognised"} (fed to HUD ${ago(lastFeedMs)})")
            appendLine("HUD guidance: active=${hub.active} maneuver=${hub.maneuverGaode} dist=${hub.distanceMeters} road=${hub.road}")
            appendLine("Screen texts (${lastTexts.size}):")
            lastTexts.take(40).forEachIndexed { i, t -> appendLine("${i + 1}. ${t.take(120)}") }
        }
    }

    fun onEvent(service: AccessibilityService, event: AccessibilityEvent?) {
        this.service = service
        val pkg = event?.packageName?.toString()
        if (pkg != null) {
            noteApp(pkg)
            NavSourceProbe.a11yEvent(pkg)
        }
        if (GoogleMapsNav.isMapsPackage(pkg)) {
            events++
            lastEventMs = System.currentTimeMillis()
            mapsPackage = pkg!!
        }
        if (!NavA11yFeed.enabled) {
            stopTimer()
            return
        }
        if (!GoogleMapsNav.isMapsPackage(pkg)) return
        startTimer()
        val now = System.currentTimeMillis()
        if (now - lastReadMs < DEBOUNCE_MS) return
        lastReadMs = now
        val root = findRoot(service) ?: climb(runCatching { event?.source }.getOrNull()) ?: run {
            lastNoRootMs = now
            return
        }
        read(root, now)
    }

    private fun read(root: AccessibilityNodeInfo, now: Long) {
        val strings = ArrayList<String>()
        try {
            collect(root, strings, intArrayOf(0))
        } finally {
            @Suppress("DEPRECATION") runCatching { root.recycle() }
        }
        val fields = GoogleMapsNav.parseScreen(strings)
        lastRootMs = now
        lastTexts = strings.toList()
        lastFields = fields
        val shape = strings.joinToString(" | ").take(MAX_LOG_CHARS)
        if (shape != lastLogged) {
            lastLogged = shape
            Log.i(TAG, "screen: [$shape] -> $fields")
        }
        fields ?: return
        lastFeedMs = now
        NavGuidanceHub.update(
            NavGuidance(
                maneuverGaode = fields.maneuverGaode,
                distanceMeters = fields.distanceMeters,
                road = fields.road,
                etaSeconds = fields.etaSeconds,
                totalDistMeters = fields.totalDistMeters,
                maneuverRaw = if (fields.instruction.isNotEmpty()) "gmaps:${fields.instruction}" else "",
            ),
            NavGuidanceHub.Source.A11Y,
            now,
        )
    }

    /** Texts and descriptions in tree order (depth first), bounded. */
    private fun collect(node: AccessibilityNodeInfo, out: MutableList<String>, count: IntArray) {
        if (count[0]++ > MAX_NODES) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != out.lastOrNull() }?.let { out += it }
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                collect(child, out, count)
            } finally {
                @Suppress("DEPRECATION") runCatching { child.recycle() }
            }
        }
    }

    private fun findRoot(service: AccessibilityService): AccessibilityNodeInfo? {
        val active = runCatching { service.rootInActiveWindow }.getOrNull()
        if (GoogleMapsNav.isMapsPackage(active?.packageName?.toString())) return active
        @Suppress("DEPRECATION") runCatching { active?.recycle() }
        val windows = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                val all = service.windowsOnAllDisplays
                (0 until all.size()).flatMap { all.valueAt(it) }
            } else {
                service.windows
            }
        }.getOrNull() ?: return null
        for (w in windows) {
            val root = runCatching { w.root }.getOrNull() ?: continue
            if (GoogleMapsNav.isMapsPackage(root.packageName?.toString())) return root
            @Suppress("DEPRECATION") runCatching { root.recycle() }
        }
        return null
    }

    private fun climb(start: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var node = start ?: return null
        repeat(64) {
            val parent = runCatching { node.parent }.getOrNull() ?: return node
            @Suppress("DEPRECATION") runCatching { node.recycle() }
            node = parent
        }
        return node
    }

    private fun startTimer() {
        if (timer != null) return
        val handler = Handler(Looper.getMainLooper())
        timer = handler
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (timer !== handler) return
                val s = service
                val now = System.currentTimeMillis()
                if (!NavA11yFeed.enabled || s == null) {
                    stopTimer()
                    return
                }
                if (NavGuidanceHub.snapshot(now).active && now - lastReadMs >= TIMER_READ_MS) {
                    lastReadMs = now
                    runCatching { findRoot(s)?.let { read(it, now) } }
                }
                handler.postDelayed(this, TIMER_READ_MS)
            }
        }, TIMER_READ_MS)
    }

    private fun stopTimer() {
        timer?.removeCallbacksAndMessages(null)
        timer = null
    }
}
