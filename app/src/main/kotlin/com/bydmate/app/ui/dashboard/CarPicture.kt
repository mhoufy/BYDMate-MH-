package com.bydmate.app.ui.dashboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max

/**
 * The owner's own car behind the dashboard gauge (personal build), instead of the stock picture.
 *
 * An imported photo is scaled down, its plain studio background (the colour around the edges)
 * made transparent so only the car shows through the faint ghost layer, cropped to the car,
 * and kept as a PNG in the app's own files. Nothing leaves the car.
 */
object CarPicture {
    private const val TAG = "CarPicture"
    private const val FILE_NAME = "dashboard_car.png"
    private const val PREFS = "car_picture"
    private const val KEY_STAMP = "stamp"
    private const val MAX_SIDE = 1400
    /** Sum of |ΔR|+|ΔG|+|ΔB| still counted as the background colour. */
    private const val BG_TOLERANCE = 75
    private val DOWNLOAD_NAMES = listOf("car.png", "car.jpg", "car.jpeg", "car.webp")

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    /** Changes whenever the picture changes, so a screen can reload it. */
    fun stamp(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_STAMP, 0L)

    fun hasCustom(context: Context): Boolean = file(context).exists()

    fun load(context: Context): ImageBitmap? = runCatching {
        val f = file(context)
        if (!f.exists()) null else BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap()
    }.getOrNull()

    fun reset(context: Context) {
        file(context).delete()
        touch(context)
    }

    /** Imports a photo from [open]; false when it could not be read. */
    fun import(context: Context, open: () -> InputStream?): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return false
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE * 2) sample *= 2
        val decoded = open()?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return false
        val scale = MAX_SIDE.toFloat() / max(decoded.width, decoded.height)
        val sized = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
        } else {
            decoded
        }
        val result = cropToContent(removeBackground(sized))
        file(context).outputStream().use { result.compress(Bitmap.CompressFormat.PNG, 100, it) }
        touch(context)
        true
    }.onFailure { Log.w(TAG, "import failed: ${it.message}") }.getOrDefault(false)

    /** For cars without a file picker: car.png / car.jpg in the Download folder. */
    fun importFromDownloads(context: Context): Boolean {
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val f = DOWNLOAD_NAMES.map { File(dir, it) }.firstOrNull { it.canRead() } ?: return false
        return import(context) { f.inputStream() }
    }

    private fun touch(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_STAMP, System.currentTimeMillis()).apply()
    }

    /** Flood fill from the edges over pixels close to the edge colour; those become transparent. */
    internal fun removeBackground(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val bg = averageCorners(px, w, h)
        val seen = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0
        fun push(i: Int) {
            if (seen[i] || !close(px[i], bg)) return
            seen[i] = true
            queue[tail++] = i
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (head < tail) {
            val i = queue[head++]
            px[i] = 0
            val x = i % w
            val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun averageCorners(px: IntArray, w: Int, h: Int): Int {
        val corners = intArrayOf(px[0], px[w - 1], px[(h - 1) * w], px[h * w - 1])
        var r = 0
        var g = 0
        var b = 0
        for (c in corners) { r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF }
        return (0xFF shl 24) or ((r / 4) shl 16) or ((g / 4) shl 8) or (b / 4)
    }

    private fun close(c: Int, bg: Int): Boolean =
        abs(((c shr 16) and 0xFF) - ((bg shr 16) and 0xFF)) +
            abs(((c shr 8) and 0xFF) - ((bg shr 8) and 0xFF)) +
            abs((c and 0xFF) - (bg and 0xFF)) <= BG_TOLERANCE

    private fun cropToContent(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) for (x in 0 until w) {
            if ((px[y * w + x] ushr 24) != 0) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < minX || maxY < minY) return src
        return Bitmap.createBitmap(src, minX, minY, maxX - minX + 1, maxY - minY + 1)
    }
}
