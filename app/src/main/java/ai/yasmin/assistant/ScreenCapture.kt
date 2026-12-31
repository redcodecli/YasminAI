package ai.yasmin.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Screen frames as small JPEGs.
 * Android 11+: uses the Accessibility screenshot API (no extra prompt).
 * Android 8-10 (or fallback): uses MediaProjection after the user allows screen capture once.
 */
object ScreenCapture {
    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()
    @Volatile private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var pw = 0
    private var ph = 0
    @Volatile private var lastJpeg: ByteArray? = null

    @Suppress("DEPRECATION")
    fun startProjection(ctx: Context, mp: MediaProjection) {
        stop()
        synchronized(lock) {
            val dm = DisplayMetrics()
            runCatching { ctx.getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(dm) }
            pw = (dm.widthPixels / 2).coerceAtLeast(1)
            ph = (dm.heightPixels / 2).coerceAtLeast(1)
            val density = (dm.densityDpi / 2).coerceAtLeast(1)
            val registered = runCatching {
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() { stop() }
                }, Handler(Looper.getMainLooper()))
            }.isSuccess
            if (!registered) return
            val r = ImageReader.newInstance(pw, ph, PixelFormat.RGBA_8888, 2)
            val display = runCatching {
                mp.createVirtualDisplay(
                    "yasmin",
                    pw,
                    ph,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    r.surface,
                    null,
                    null,
                )
            }.getOrNull()
            if (display == null) {
                runCatching { r.close() }
                runCatching { mp.stop() }
                return
            }
            projection = mp
            reader = r
            vd = display
        }
    }

    fun stop() {
        synchronized(lock) {
            try { vd?.release() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            vd = null; reader = null; projection = null
        }
    }

    fun grabJpeg(): ByteArray? {
        val acc = YasminAccessibilityService.inst
        if (Build.VERSION.SDK_INT >= 30 && acc != null) {
            var out: ByteArray? = null
            val l = CountDownLatch(1)
            try {
                acc.takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        var bmp: Bitmap? = null
                        var copy: Bitmap? = null
                        try {
                            val hb = r.hardwareBuffer
                            try {
                                bmp = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                                copy = bmp?.copy(Bitmap.Config.ARGB_8888, false)
                                if (copy != null) out = toJpeg(copy)
                            } finally {
                                runCatching { hb.close() }
                            }
                        } catch (_: Exception) {
                        } finally {
                            copy?.recycle()
                            bmp?.recycle()
                        }
                        l.countDown()
                    }
                    override fun onFailure(errorCode: Int) { l.countDown() }
                })
                l.await(2, TimeUnit.SECONDS)
            } catch (_: Exception) {}
            if (out != null) { lastJpeg = out; return out }
        }
        return grabProjection() ?: lastJpeg
    }

    private fun grabProjection(): ByteArray? {
        val img = synchronized(lock) { runCatching { reader?.acquireLatestImage() }.getOrNull() }
            ?: return lastJpeg
        var full: Bitmap? = null
        var cropped: Bitmap? = null
        return try {
            val p = img.planes[0]
            if (p.pixelStride <= 0 || pw <= 0 || ph <= 0) return lastJpeg
            val buf = p.buffer
            buf.rewind()
            val rowPad = (p.rowStride - p.pixelStride * pw).coerceAtLeast(0)
            full = Bitmap.createBitmap(pw + rowPad / p.pixelStride, ph, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(buf)
            cropped = Bitmap.createBitmap(full, 0, 0, pw, ph)
            val j = toJpeg(cropped)
            lastJpeg = j
            j
        } catch (_: Throwable) {
            lastJpeg
        } finally {
            if (cropped != null && cropped !== full) cropped.recycle()
            full?.recycle()
            runCatching { img.close() }
        }
    }

    private fun toJpeg(b: Bitmap): ByteArray {
        val s = 800f / max(b.width, b.height).coerceAtLeast(1)
        val sc = if (s < 1f) {
            Bitmap.createScaledBitmap(
                b,
                (b.width * s).toInt().coerceAtLeast(1),
                (b.height * s).toInt().coerceAtLeast(1),
                true,
            )
        } else b
        return try {
            val o = ByteArrayOutputStream()
            sc.compress(Bitmap.CompressFormat.JPEG, 55, o)
            o.toByteArray()
        } finally {
            if (sc !== b) sc.recycle()
        }
    }
}
