package com.bydmate.app.camera

import android.graphics.Matrix

/**
 * Picture transform of a blind-spot preview window.
 *
 * A TextureView with no transform stretches the whole camera buffer over the view, so everything
 * here is expressed in view coordinates: the matrix turns that stretched buffer back into a
 * centered crop of the source that fills the window without distortion, optionally standing the
 * picture on its side (#207).
 */
object BlindSpotCrop {
    const val MIN_ZOOM_PCT = 100
    const val MAX_ZOOM_PCT = 400

    /** AVM side-camera buffer (Leopard 3, on-car 2026-07-31). */
    const val SOURCE_WIDTH = 1920f
    const val SOURCE_HEIGHT = 1300f

    /**
     * Quarter-turn the picture of [side] gets in a portrait window, in degrees (positive =
     * clockwise). The upright window has to read like the door mirror it stands next to: what is
     * behind the car at the top of the window, the near end at the bottom, the car's own body
     * along the inner edge. Which axis of the buffer runs front-to-rear is not visible from the
     * code, so the sign of each side lives here alone and is CONFIRMED ON THE CAR by Andy (#207) —
     * if a side comes out upside down, flip that one sign and nothing else.
     * NONE never turns: the cluster window keeps its own geometry.
     */
    fun rotationDegrees(side: BlindSpotSide): Float = when (side) {
        BlindSpotSide.RIGHT -> 90f
        BlindSpotSide.LEFT -> -90f
        BlindSpotSide.NONE -> 0f
    }

    /**
     * Transform for a [width]×[height] window. With [rotated] off this is the plain centered crop;
     * with it on the frame is turned by [rotationDegrees] and cropped to the upright window.
     */
    fun cropMatrix(
        rotated: Boolean,
        side: BlindSpotSide,
        width: Int,
        height: Int,
        aim: CropAim = CropAim.CENTER,
    ): Matrix {
        val matrix = Matrix()
        if (width <= 0 || height <= 0) return matrix
        val angle = if (rotated) rotationDegrees(side) else 0f
        val quarterTurn = angle != 0f
        // Size of the picture after the turn: a quarter-turn swaps the buffer's sides.
        val turnedW = if (quarterTurn) SOURCE_HEIGHT else SOURCE_WIDTH
        val turnedH = if (quarterTurn) SOURCE_WIDTH else SOURCE_HEIGHT
        // Centered crop = scale by the larger of the two ratios; the excess falls outside the view.
        // The zoom then enlarges it further, so the window shows a smaller slice of the fisheye.
        val zoom = aim.zoomPct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT) / 100f
        val scale = maxOf(width / turnedW, height / turnedH) * zoom
        // How far the slice centre may move before the window would run past the picture's edge,
        // in picture pixels; the offset sliders are a fraction of that, so no setting shows black.
        val slackX = (turnedW - width / scale).coerceAtLeast(0f) / 2f
        val slackY = (turnedH - height / scale).coerceAtLeast(0f) / 2f
        // The left camera is the mirror image of the right one, so the same slider value aims both
        // windows the same way along the car (towards the rear for a negative value on the right).
        val mirror = if (side == BlindSpotSide.LEFT) -1f else 1f
        val shiftX = slackX * mirror * aim.offsetXPct.coerceIn(-100, 100) / 100f
        val shiftY = slackY * aim.offsetYPct.coerceIn(-100, 100) / 100f
        // View coordinates -> buffer coordinates, turn around the buffer centre, then put that
        // centre in the middle of the window at the crop scale.
        matrix.postScale(SOURCE_WIDTH / width, SOURCE_HEIGHT / height)
        if (quarterTurn) matrix.postRotate(angle, SOURCE_WIDTH / 2f, SOURCE_HEIGHT / 2f)
        matrix.postTranslate(-SOURCE_WIDTH / 2f - shiftX, -SOURCE_HEIGHT / 2f - shiftY)
        matrix.postScale(scale, scale)
        matrix.postTranslate(width / 2f, height / 2f)
        return matrix
    }
}

/**
 * Which slice of the fisheye a window shows: [zoomPct] 100 = the whole centered crop, more = closer;
 * [offsetXPct] / [offsetYPct] from -100 (left / top edge of the picture) to 100 (right / bottom).
 */
data class CropAim(val zoomPct: Int, val offsetXPct: Int, val offsetYPct: Int) {
    companion object {
        val CENTER = CropAim(100, 0, 0)
    }
}
