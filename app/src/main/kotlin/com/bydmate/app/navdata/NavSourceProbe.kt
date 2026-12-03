package com.bydmate.app.navdata

/**
 * Personal build: counts where navigation data comes from, per app and per path, so the
 * Settings check can show how Yandex reaches the HUD and why Google Maps does not.
 */
object NavSourceProbe {
    private val a11yEvents = LinkedHashMap<String, Int>()
    private val notifications = LinkedHashMap<String, Int>()
    private val hubLastMs = HashMap<String, Long>()
    private val hubCount = HashMap<String, Int>()
    @Volatile var listenerConnected: Boolean? = null
    @Volatile private var lastGoogleNotif = ""
    @Volatile private var lastGoogleNotifMs = 0L

    fun googleNotification(shape: String) {
        lastGoogleNotif = shape.take(1200)
        lastGoogleNotifMs = System.currentTimeMillis()
    }

    @Synchronized fun a11yEvent(pkg: String) = bump(a11yEvents, pkg)

    @Synchronized fun notification(pkg: String) = bump(notifications, pkg)

    @Synchronized fun hub(source: String, nowMs: Long) {
        hubLastMs[source] = nowMs
        hubCount[source] = (hubCount[source] ?: 0) + 1
    }

    private fun bump(map: LinkedHashMap<String, Int>, pkg: String) {
        val n = (map.remove(pkg) ?: 0) + 1
        map[pkg] = n // re-insert: newest last
        if (map.size > 30) map.remove(map.keys.first())
    }

    private fun isNav(pkg: String) = pkg in NavPackages.GUIDANCE_SOURCES || GoogleMapsNav.isMapsPackage(pkg)

    @Synchronized fun report(nowMs: Long): String = buildString {
        fun ago(ms: Long?) = if (ms == null) "never" else "${(nowMs - ms) / 1000}s ago"
        appendLine("Notification access connected: ${listenerConnected ?: "unknown"}")
        appendLine("HUD data by screen reading: ${hubCount["A11Y"] ?: 0} updates, last ${ago(hubLastMs["A11Y"])}")
        appendLine("HUD data by notification: ${hubCount["NOTIFICATION"] ?: 0} updates, last ${ago(hubLastMs["NOTIFICATION"])}")
        val navA11y = a11yEvents.filterKeys(::isNav)
        val navNotif = notifications.filterKeys(::isNav)
        appendLine("Navigator screen events: ${navA11y.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }}")
        appendLine("Navigator notifications: ${navNotif.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }}")
        appendLine("All apps with screen events: ${a11yEvents.keys.reversed().joinToString(", ").ifEmpty { "none" }}")
        appendLine(
            "Last Google Maps notification (${if (lastGoogleNotifMs == 0L) "never" else "${(nowMs - lastGoogleNotifMs) / 1000}s ago"}): " +
                lastGoogleNotif.ifEmpty { "none" },
        )
        appendLine("All apps with notifications: ${notifications.keys.reversed().joinToString(", ").ifEmpty { "none" }}")
    }
}
