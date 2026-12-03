package com.bydmate.app.navdata

import android.app.Notification
import kotlin.math.roundToInt

/**
 * Google Maps turn-by-turn guidance from its navigation notification (English interface).
 *
 * While Google Maps navigates it keeps an ongoing notification whose texts are, in the layouts
 * seen so far: the distance to the next maneuver ("300 m"), the instruction ("Turn right onto
 * Tahrir St") and a summary line ("12 min · 5.3 km · 8:45 AM"). Which extra carries which
 * text has moved between versions, so each text is recognised by its shape, not its slot.
 * The maneuver code comes from the instruction words; the notification has no code of its own.
 */
object GoogleMapsNav {
    const val PACKAGE = "com.google.android.apps.maps"

    /** Google Maps under any of its package names (Maps Go, repackaged installs included). */
    fun isMapsPackage(pkg: String?): Boolean =
        pkg != null && (pkg == PACKAGE || pkg.startsWith("com.google.android.apps.maps") ||
            // ReVanced and other rebuilds keep the "…android.apps.maps" ending.
            pkg.endsWith(".android.apps.maps") ||
            (pkg.contains("google") && pkg.contains("maps")))

    data class Fields(
        val distanceMeters: Int,
        val instruction: String,
        val road: String,
        val etaSeconds: Int,
        val totalDistMeters: Int,
        val maneuverGaode: Int,
    )

    private const val UNITS = "km|kilomet(?:er|re)s?|m|met(?:er|re)s?|mi|miles?|ft|feet|foot|yd|yards?"
    private val DIST = Regex("""(\d+(?:[.,]\d+)?)\s*($UNITS)(?![\p{L}])""", RegexOption.IGNORE_CASE)
    private val DIST_ONLY = Regex("""^\s*(?:in\s+)?\d+(?:[.,]\d+)?\s*($UNITS)\s*$""", RegexOption.IGNORE_CASE)
    private val HOURS = Regex("""(\d+)\s*(?:h|hr|hrs|hour|hours)(?![\p{L}])""", RegexOption.IGNORE_CASE)
    private val MINUTES = Regex("""(\d+)\s*(?:min|mins|minute|minutes)(?![\p{L}])""", RegexOption.IGNORE_CASE)
    private val ROAD_AFTER = Regex("""\b(?:onto|on to|on|toward|towards|to stay on|into)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val HIGHWAY_EXIT = Regex("""\b(?:take|use)\s+exit\b|\bexit\s+\d+[a-z]?\b""", RegexOption.IGNORE_CASE)
    private val ROUNDABOUT = Regex("""roundabout|traffic circle""", RegexOption.IGNORE_CASE)
    private val HEAD = Regex("""^\s*(?:head|drive|go)\s+(?:north|south|east|west|northeast|northwest|southeast|southwest)\b""", RegexOption.IGNORE_CASE)
    private val MERGE = Regex("""\bmerge\b""", RegexOption.IGNORE_CASE)
    private val TOWARD_ONLY = Regex("""^\s*(?:toward|towards)\b""", RegexOption.IGNORE_CASE)

    /** True for Google's navigation notification (not its other notifications). */
    fun isNavigation(notification: Notification): Boolean =
        notification.category == Notification.CATEGORY_NAVIGATION ||
            (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0

    /** All texts of the notification that could carry guidance, first-seen order, no duplicates. */
    fun texts(notification: Notification): List<String> {
        val e = notification.extras ?: return emptyList()
        val keys = listOf(
            Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
        )
        val out = LinkedHashSet<String>()
        for (k in keys) e.getCharSequence(k)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
            line?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        }
        return out.toList()
    }

    /** Null when the texts hold neither a distance nor an instruction (not guidance). */
    fun parse(texts: List<String>): Fields? {
        if (texts.isEmpty()) return null
        val summary = texts.firstOrNull { isSummary(it) }
        val distanceText = texts.firstOrNull { DIST_ONLY.matches(it) }
        val instruction = texts.firstOrNull { it != summary && it != distanceText && !isClock(it) } ?: ""
        // Some layouts put "300 m · Turn right" in one line: take the distance from there too.
        val distance = distanceText?.let { meters(it) }
            ?: instruction.takeIf { it.isNotEmpty() }?.let { leadingDistance(it) }
            ?: 0
        val cleanInstruction = stripLeadingDistance(instruction)
        if (distance == 0 && cleanInstruction.isEmpty()) return null
        return Fields(
            distanceMeters = distance,
            instruction = cleanInstruction,
            road = road(cleanInstruction),
            etaSeconds = summary?.let { durationSeconds(it) } ?: 0,
            totalDistMeters = summary?.let { meters(it) } ?: 0,
            maneuverGaode = maneuver(cleanInstruction),
        )
    }

    /** Instruction words -> Gaode code; 0 when not understood. */
    fun maneuver(instruction: String): Int {
        val lower = instruction.lowercase().replace(' ', ' ').trim()
        if (lower.isEmpty()) return 0
        val left = Regex("""\bleft\b""").containsMatchIn(lower)
        val right = Regex("""\bright\b""").containsMatchIn(lower)
        // A motorway exit ("Take exit 23 toward ...") is not a roundabout exit: a side exit.
        if (HIGHWAY_EXIT.containsMatchIn(lower) && !ROUNDABOUT.containsMatchIn(lower)) {
            return when {
                left -> NavManeuverCodes.GAODE_SLIGHT_LEFT
                else -> NavManeuverCodes.GAODE_SLIGHT_RIGHT
            }
        }
        if (HEAD.containsMatchIn(lower) || TOWARD_ONLY.containsMatchIn(lower)) return NavManeuverCodes.GAODE_STRAIGHT
        if (MERGE.containsMatchIn(lower) && !left && !right) return NavManeuverCodes.GAODE_STRAIGHT
        if (MERGE.containsMatchIn(lower)) {
            return if (left) NavManeuverCodes.GAODE_SLIGHT_LEFT else NavManeuverCodes.GAODE_SLIGHT_RIGHT
        }
        return NavManeuverCodes.fromA11yDescription(lower)
    }

    private fun isSummary(s: String): Boolean =
        (MINUTES.containsMatchIn(s) || HOURS.containsMatchIn(s)) && (s.contains('·') || DIST.containsMatchIn(s))

    private fun isClock(s: String): Boolean = Regex("""^\s*\d{1,2}:\d{2}(\s*[AaPp][Mm])?\s*$""").matches(s)

    private fun meters(s: String): Int? {
        val m = DIST.find(s) ?: return null
        val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].lowercase()
        val factor = when {
            unit == "km" || unit.startsWith("kilomet") -> 1000.0
            unit == "mi" || unit.startsWith("mile") -> 1609.344
            unit == "ft" || unit == "feet" || unit == "foot" -> 0.3048
            unit == "yd" || unit.startsWith("yard") -> 0.9144
            else -> 1.0
        }
        return (value * factor).roundToInt()
    }

    private val LEADING_DIST = Regex("""^\s*(?:in\s+)?(\d+(?:[.,]\d+)?\s*(?:$UNITS))(?![\p{L}])\s*[·,:\-]?\s*""", RegexOption.IGNORE_CASE)

    private fun leadingDistance(s: String): Int? = LEADING_DIST.find(s)?.let { meters(it.groupValues[1]) }

    private fun stripLeadingDistance(s: String): String = s.replace(LEADING_DIST, "").trim()

    private fun road(instruction: String): String =
        ROAD_AFTER.find(instruction)?.groupValues?.get(1)?.trim()?.trimEnd('.') ?: ""

    private fun durationSeconds(s: String): Int {
        val h = HOURS.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = MINUTES.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return h * 3600 + m * 60
    }

    private val DURATION_ONLY = Regex("""^\s*(?:\d+\s*(?:h|hr|hrs|hour|hours)\s*)?(?:\d+\s*(?:min|mins|minute|minutes))?\s*$""", RegexOption.IGNORE_CASE)
    private val MANEUVER_WORDS = Regex(
        """\b(turn|left|right|roundabout|exit|u-turn|head|continue|keep|merge|destination|arrive|straight|slight|sharp|fork|ramp)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val THEN = Regex("""^\s*then\b""", RegexOption.IGNORE_CASE)

    /**
     * Guidance from the texts and descriptions of Google Maps' navigation screen, in tree order
     * (top banner first). The banner holds the step distance, the instruction or street and an
     * arrow whose description may name the turn; the bottom sheet the time and distance left.
     * Null when nothing on screen looks like guidance (Google Maps not navigating).
     */
    fun parseScreen(strings: List<String>): Fields? {
        val items = strings.map { it.replace('\u00A0', ' ').trim() }.filter { it.isNotEmpty() && !THEN.containsMatchIn(it) }
        if (items.isEmpty()) return null
        val sentence = items.firstOrNull { MANEUVER_WORDS.containsMatchIn(it) && maneuver(stripLeadingDistance(it)) != 0 }
        val distIdx = items.indexOfFirst { DIST_ONLY.matches(it) }
        val stepDistance = when {
            distIdx >= 0 -> meters(items[distIdx]) ?: 0
            sentence != null -> meters(sentence) ?: 0
            else -> 0
        }
        val instruction = sentence?.let { stripLeadingDistance(it).replace(Regex("""^,\s*"""), "") } ?: ""
        val code = maneuver(instruction)
        if (code == 0 && distIdx < 0) return null
        val road = road(instruction).ifEmpty {
            items.getOrNull(distIdx + 1)
                ?.takeIf { distIdx >= 0 && it.any(Char::isLetter) && !DIST.containsMatchIn(it) && !isSummary(it) && !MANEUVER_WORDS.containsMatchIn(it) }
                ?: ""
        }
        val lastDistIdx = items.indexOfLast { DIST_ONLY.matches(it) }
        val total = when {
            lastDistIdx > distIdx -> meters(items[lastDistIdx]) ?: 0
            else -> items.firstOrNull { isSummary(it) }?.let { meters(it) } ?: 0
        }
        val eta = items.firstOrNull { (MINUTES.containsMatchIn(it) || HOURS.containsMatchIn(it)) && DURATION_ONLY.matches(it) }
            ?.let { durationSeconds(it) }
            ?: items.firstOrNull { isSummary(it) }?.let { durationSeconds(it) }
            ?: 0
        return Fields(stepDistance, instruction, road, eta, total, code)
    }
}
