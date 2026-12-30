package ru.queuejw.lumetro.live_mobile

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Size
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

/** One projection per consent. No surface is attached between requests. */
internal class ScreenCapture(private val projection: MediaProjection, stopped: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = stopped()
    }

    init {
        projection.registerCallback(callback, main)
    }

    fun capture(size: Size, density: Int, done: (String?) -> Unit) {
        val width = size.width
        val height = size.height
        val source = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = source
        val timeout = Runnable {
            if (reader === source) {
                cancel()
                done(null)
            }
        }
        source.setOnImageAvailableListener({ images ->
            if (reader !== images) return@setOnImageAvailableListener
            val bitmap = images.acquireLatestImage()?.use { image ->
                val plane = image.planes[0]
                val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, height, Bitmap.Config.ARGB_8888)
                val pixels = plane.buffer
                // Some devices omit the padding after the last row.
                if (pixels.remaining() >= padded.byteCount) padded.copyPixelsFromBuffer(pixels)
                else {
                    val full = java.nio.ByteBuffer.allocateDirect(padded.byteCount)
                    full.put(pixels).rewind()
                    padded.copyPixelsFromBuffer(full)
                }
                Bitmap.createBitmap(padded, 0, 0, width, height)
            } ?: return@setOnImageAvailableListener
            main.removeCallbacks(timeout)
            cancel()
            thread(name = "Live screenshot") {
                val output = ByteArrayOutputStream()
                val encoded = if (bitmap.compress(Bitmap.CompressFormat.JPEG, 78, output) && output.size() <= 1024 * 1024)
                    Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP) else null
                bitmap.recycle()
                main.post { done(encoded) }
            }
        }, main)
        // A competing recorder can leave the projection active but no longer delivering frames.
        main.postDelayed(timeout, 750)
        try {
            val current = display
            if (current == null) {
                display = projection.createVirtualDisplay("Live Mobile", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, source.surface, null, main)
            } else {
                current.resize(width, height, density)
                current.surface = source.surface
            }
        } catch (_: SecurityException) {
            main.removeCallbacks(timeout)
            cancel()
            done(null)
        }
    }

    fun cancel() {
        val source = reader ?: return
        display?.surface = null
        source.close()
        reader = null
    }

    fun close() {
        main.removeCallbacksAndMessages(null)
        display?.release()
        reader?.close()
        reader = null
        projection.unregisterCallback(callback)
        projection.stop()
    }
}
