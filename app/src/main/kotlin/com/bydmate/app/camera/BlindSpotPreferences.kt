package com.bydmate.app.camera

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.util.Size
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/** Shape of a main-screen camera window: the width slider plus the upright flag (#207). */
data class PipShape(val widthPct: Int, val rotated: Boolean, val square: Boolean = false)

/**
 * Blind-spot feature settings. The settings card writes the same SharedPreferences file
 * directly (the projection cards next to it work that way too), so every getter re-reads —
 * a change lands on the next fast-loop tick without any notification plumbing.
 */
@Singleton
class BlindSpotPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val enabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)
    val thresholdKmh: Int get() = prefs.getInt(KEY_THRESHOLD_KMH, DEFAULT_THRESHOLD_KMH)
    val pipWidthPct: Int get() = prefs.getInt(KEY_PIP_WIDTH_PCT, DEFAULT_PIP_WIDTH_PCT)

    /** Longest a single show stays on screen, in seconds; 0 = as long as the signal holds. */
    val maxShowSec: Int
        get() = prefs.getInt(KEY_MAX_SHOW_SEC, DEFAULT_MAX_SHOW_SEC).coerceIn(MIN_MAX_SHOW_SEC, MAX_MAX_SHOW_SEC)

    /** Top-left corner in real display pixels; [UNSET_PX] until the user drags the window. */
    val pipXPx: Int get() = prefs.getInt(KEY_PIP_X_PX, UNSET_PX)
    val pipYPx: Int get() = prefs.getInt(KEY_PIP_Y_PX, UNSET_PX)

    /** Same for the left window (#183); [UNSET_PX] means "mirror the right one". */
    val leftPipXPx: Int get() = prefs.getInt(KEY_LEFT_PIP_X_PX, UNSET_PX)
    val leftPipYPx: Int get() = prefs.getInt(KEY_LEFT_PIP_Y_PX, UNSET_PX)
    val bsdGlow: Boolean get() = prefs.getBoolean(KEY_BSD_GLOW, true)

    /** Opt-in (#183): keep the left camera on the main screen even when a cluster panel exists. */
    val bothOnMain: Boolean get() = prefs.getBoolean(KEY_BOTH_ON_MAIN, false)

    /** Opt-in (#240): both cameras on the cluster panel, the main screen stays free. */
    val bothOnCluster: Boolean get() = prefs.getBoolean(KEY_BOTH_ON_CLUSTER, true)

    /**
     * Personal build: use the cluster only while a map is projected there. The car shows either
     * its own centre view (lanes) or the Android layer, never both, so without a map a camera on
     * the cluster blanks the lane view; the cameras then go to the main screen instead.
     */
    val clusterOnlyWithMap: Boolean get() = prefs.getBoolean(KEY_CLUSTER_ONLY_WITH_MAP, false)

    /** Opt-in (#207): portrait main-screen windows with the picture turned 90°, like a mirror. */
    val pipRotate90: Boolean get() = prefs.getBoolean(KEY_PIP_ROTATE_90, false)

    /** Opt-in: a square main-screen window instead of 16:9. */
    val pipSquare: Boolean get() = prefs.getBoolean(KEY_PIP_SQUARE, false)

    val pipShape: PipShape get() = PipShape(pipWidthPct, pipRotate90, pipSquare)

    /** Slice of the fisheye the windows show: zoom and where it is aimed. */
    val cropAim: CropAim
        get() = CropAim(
            prefs.getInt(KEY_CROP_ZOOM_PCT, DEFAULT_CROP_ZOOM_PCT),
            prefs.getInt(KEY_CROP_X_PCT, 0),
            prefs.getInt(KEY_CROP_Y_PCT, 0),
        )

    /** Show the picture flipped left-right, as a mirror would (car body on the inner side). */
    val mirrorImage: Boolean get() = prefs.getBoolean(KEY_MIRROR_IMAGE, true)

    /** Flatten the fisheye on the GPU instead of the plain crop; on by default in this build. */
    val flatten: Boolean get() = prefs.getBoolean(KEY_FLATTEN, true)

    /** Small cluster windows at the cluster's sides (left camera left, right camera right). */
    val clusterCompact: Boolean get() = prefs.getBoolean(KEY_CLUSTER_COMPACT, true)

    /** Width of a small cluster window, % of the cluster zone width. */
    val clusterCompactPct: Int
        get() = prefs.getInt(KEY_CLUSTER_COMPACT_PCT, DEFAULT_CLUSTER_COMPACT_PCT).coerceIn(15, 50)

    /** Aim of the flat view; read on every frame, so a slider moves a showing picture. */
    val fisheyeView: FisheyeView
        get() = FisheyeView(
            yawDeg = prefs.getInt(KEY_FE_YAW, DEFAULT_FE_YAW).toFloat(),
            pitchDeg = prefs.getInt(KEY_FE_PITCH, DEFAULT_FE_PITCH).toFloat(),
            rollDeg = prefs.getInt(KEY_FE_ROLL, DEFAULT_FE_ROLL).toFloat(),
            viewDeg = prefs.getInt(KEY_FE_VIEW, DEFAULT_FE_VIEW).toFloat(),
            lensDeg = prefs.getInt(KEY_FE_LENS, DEFAULT_FE_LENS).toFloat(),
            mirrorImage = mirrorImage,
        )

    companion object {
        const val PREFS_NAME = "blind_spot"
        const val KEY_ENABLED = "enabled"
        const val KEY_THRESHOLD_KMH = "threshold_kmh"
        const val KEY_PIP_WIDTH_PCT = "pip_width_pct"
        const val KEY_PIP_X_PX = "pip_x_px"
        const val KEY_PIP_Y_PX = "pip_y_px"
        const val KEY_LEFT_PIP_X_PX = "left_pip_x_px"
        const val KEY_LEFT_PIP_Y_PX = "left_pip_y_px"
        const val KEY_BSD_GLOW = "bsd_glow"
        const val KEY_BOTH_ON_MAIN = "both_on_main"
        const val KEY_BOTH_ON_CLUSTER = "both_on_cluster"
        const val KEY_CLUSTER_ONLY_WITH_MAP = "blindspot_cluster_only_with_map"
        const val KEY_PIP_ROTATE_90 = "pip_rotate_90"
        const val KEY_MAX_SHOW_SEC = "max_show_sec"
        const val KEY_PIP_SQUARE = "pip_square"
        const val KEY_CROP_ZOOM_PCT = "crop_zoom_pct"
        const val KEY_CROP_X_PCT = "crop_x_pct"
        const val KEY_CROP_Y_PCT = "crop_y_pct"
        const val DEFAULT_CROP_ZOOM_PCT = 100
        const val KEY_FLATTEN = "fisheye_flatten"
        const val KEY_MIRROR_IMAGE = "mirror_image"
        const val KEY_FE_YAW = "fisheye_yaw"
        const val KEY_FE_PITCH = "fisheye_pitch"
        const val KEY_FE_ROLL = "fisheye_roll"
        const val KEY_FE_VIEW = "fisheye_view"
        const val KEY_FE_LENS = "fisheye_lens"
        // Tuned on the car (2026-12-03, third pass).
        const val DEFAULT_FE_YAW = 55
        const val DEFAULT_FE_PITCH = 15
        const val DEFAULT_FE_ROLL = 35
        const val DEFAULT_FE_VIEW = 80
        const val DEFAULT_FE_LENS = 220
        const val KEY_CLUSTER_COMPACT = "cluster_compact"
        const val KEY_CLUSTER_COMPACT_PCT = "cluster_compact_pct"
        const val DEFAULT_CLUSTER_COMPACT_PCT = 40

        /** Position is stored in absolute pixels, so "never placed" needs its own value. */
        const val UNSET_PX = -1

        const val DEFAULT_THRESHOLD_KMH = 20
        const val DEFAULT_PIP_WIDTH_PCT = 26

        /** 0 = show from standstill: the fast loop and the warm camera then stay armed whenever the
         *  car is on and out of reverse, which is what a driver who picks 0 is asking for. */
        const val MIN_THRESHOLD_KMH = 0
        const val MAX_THRESHOLD_KMH = 60
        const val MIN_PIP_WIDTH_PCT = 20
        const val MAX_PIP_WIDTH_PCT = 60
        const val DEFAULT_MAX_SHOW_SEC = 0
        const val MIN_MAX_SHOW_SEC = 0
        const val MAX_MAX_SHOW_SEC = 60

        /** The settings card's main switch: writes it and traces the flip, old to new. */
        fun setEnabled(prefs: SharedPreferences, on: Boolean) {
            val was = prefs.getBoolean(KEY_ENABLED, false)
            prefs.edit().putBoolean(KEY_ENABLED, on).apply()
            Trace.event(TraceArea.USER, "toggle", "id" to "blindspot", "on" to on, "was" to was)
        }

        /**
         * 16:9 (or square) window sized to [widthPct] % of the display width, upright (#207) or not.
         * An upright window is as tall as a flat one is wide, so a wide slider would run it off
         * the top and bottom of the screen: it is then scaled down whole, keeping 16:9, to
         * exactly the display height.
         */
        fun pipSize(displayW: Int, displayH: Int, shape: PipShape): Size {
            val width = (displayW * shape.widthPct / 100f).roundToInt()
            val height = if (shape.square) width else width * 9 / 16
            val size = if (shape.rotated) Size(height, width) else Size(width, height)
            if (size.height <= displayH || displayH <= 0) return size
            return Size((size.width * displayH.toFloat() / size.height).roundToInt(), displayH)
        }

        /** Right edge, vertically centered: the PiP sits away from the navigation card. */
        fun defaultPipRect(displayW: Int, displayH: Int, shape: PipShape): Rect {
            val size = pipSize(displayW, displayH, shape)
            val left = (displayW - size.width).coerceAtLeast(0)
            val top = ((displayH - size.height) / 2).coerceAtLeast(0)
            return Rect(left, top, left + size.width, top + size.height)
        }

        /** The saved corner clamped to the screen, or the default slot while nothing was placed. */
        fun placedPipRect(displayW: Int, displayH: Int, shape: PipShape, x: Int, y: Int): Rect {
            if (x == UNSET_PX || y == UNSET_PX) return defaultPipRect(displayW, displayH, shape)
            val size = pipSize(displayW, displayH, shape)
            val left = x.coerceIn(0, (displayW - size.width).coerceAtLeast(0))
            val top = y.coerceIn(0, (displayH - size.height).coerceAtLeast(0))
            return Rect(left, top, left + size.width, top + size.height)
        }

        /** Reflection of a main-screen rect across the vertical axis of the screen. */
        fun mirrorRect(rect: Rect, displayW: Int): Rect {
            val left = (displayW - rect.right).coerceAtLeast(0)
            return Rect(left, rect.top, left + rect.width(), rect.bottom)
        }

        /**
         * Left window (#183): its own corner once the driver placed it, the mirror of [rightRect]
         * until then — so a driver who only tunes the right camera gets a symmetric pair.
         * The controller and the drag overlay both come here, so the two always agree.
         */
        fun leftPipRect(
            displayW: Int,
            displayH: Int,
            shape: PipShape,
            leftX: Int,
            leftY: Int,
            rightRect: Rect,
        ): Rect =
            if (leftX == UNSET_PX || leftY == UNSET_PX) mirrorRect(rightRect, displayW)
            else placedPipRect(displayW, displayH, shape, leftX, leftY)
    }
}
