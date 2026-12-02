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

    fun onEvent(service: AccessibilityService, event: AccessibilityEvent?) {
        if (!NavA11yFeed.enabled) {
            stopTimer()
            return
        }
        if (event?.packageName?.toString() != GoogleMapsNav.PACKAGE) return
        this.service = service
        startTimer()
        val now = System.currentTimeMillis()
        if (now - lastReadMs < DEBOUNCE_MS) return
        lastReadMs = now
        val root = findRoot(service) ?: climb(runCatching { event.source }.getOrNull()) ?: return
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
        val shape = strings.joinToString(" | ").take(MAX_LOG_CHARS)
        if (shape != lastLogged) {
            lastLogged = shape
            Log.i(TAG, "screen: [$shape] -> $fields")
        }
        fields ?: return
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
        if (active?.packageName?.toString() == GoogleMapsNav.PACKAGE) return active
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
            if (root.packageName?.toString() == GoogleMapsNav.PACKAGE) return root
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
