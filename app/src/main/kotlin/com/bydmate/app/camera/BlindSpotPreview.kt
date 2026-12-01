package com.bydmate.app.camera

import android.os.SystemClock

/**
 * "Show this camera now" from the settings screen, so the view can be tuned while parked
 * without holding the turn signal. The controller treats an active request like that side's
 * blinker at speed; reverse and the factory 360 view still win over it.
 */
object BlindSpotPreview {
    const val DEFAULT_SECONDS = 30

    @Volatile var side: BlindSpotSide = BlindSpotSide.NONE
        private set

    @Volatile private var until = 0L

    fun request(side: BlindSpotSide, seconds: Int = DEFAULT_SECONDS) {
        this.side = side
        until = SystemClock.elapsedRealtime() + seconds * 1000L
    }

    fun stop() {
        side = BlindSpotSide.NONE
        until = 0L
    }

    /** The side being previewed at [now], or NONE once the request ran out. */
    fun activeSide(now: Long = SystemClock.elapsedRealtime()): BlindSpotSide =
        if (now < until) side else BlindSpotSide.NONE
}
