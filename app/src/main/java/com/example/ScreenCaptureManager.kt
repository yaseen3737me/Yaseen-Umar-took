package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.os.HandlerThread
import android.util.Log
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.nio.ByteBuffer

/**
 * Manages user-authorized screen capture via Android MediaProjection API.
 * Safely extracts frames into Bitmaps locally for computer vision processing.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "DisplayMirror"
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var isCapturing = false
    private var lastFrameTime = 0L
    private var frameIntervalMs = 120L // ~8 fps optimal for performance without GC pressure

    @Volatile
    private var forceNextFrame: Boolean = false

    @Volatile
    private var unthrottledMode: Boolean = false

    @Volatile
    var captureWidth: Int = 0
        private set

    @Volatile
    var captureHeight: Int = 0
        private set

    @Volatile
    var captureDensityDpi: Int = 320
        private set

    var onFrameCaptured: ((Bitmap) -> Unit)? = null
    var onCaptureError: ((String) -> Unit)? = null
    var onCaptureStopped: (() -> Unit)? = null

    private val trailingFrameRunnable = Runnable {
        if (!isCapturing) return@Runnable
        val reader = imageReader ?: return@Runnable
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return@Runnable
        lastFrameTime = System.currentTimeMillis()
        processImage(image)
    }

    fun isRunning(): Boolean = isCapturing

    /**
     * Enables or disables unthrottled frame capture. Call setUnthrottledMode(true) BEFORE
     * hiding overlay menus so the clean frame composited 16ms later is never dropped.
     */
    fun setUnthrottledMode(enabled: Boolean) {
        unthrottledMode = enabled
        if (enabled) {
            forceNextFrame = true
            lastFrameTime = 0L
        }
    }

    /**
     * Ensures the very next frame delivered by VirtualDisplay/ImageReader is captured immediately
     * without being dropped by the frameIntervalMs throttle.
     */
    fun requestImmediateFrame() {
        forceNextFrame = true
        lastFrameTime = 0L
        val handler = captureHandler ?: return
        handler.removeCallbacks(trailingFrameRunnable)
        handler.post(trailingFrameRunnable)
    }

    /**
     * Rebuilds the ImageReader surface and re-attaches it to the active VirtualDisplay
     * when the display pipeline stalls (so the user never needs to restart the tool).
     */
    fun refreshCaptureSurface(width: Int = captureWidth, height: Int = captureHeight, densityDpi: Int = captureDensityDpi) {
        if (!isCapturing || width <= 0 || height <= 0) return
        val handler = captureHandler ?: return
        val vd = virtualDisplay ?: return

        captureWidth = width
        captureHeight = height
        captureDensityDpi = densityDpi

        handler.post {
            try {
                handler.removeCallbacks(trailingFrameRunnable)
                val oldReader = imageReader
                val newReader = createImageReader(width, height, handler)
                imageReader = newReader
                forceNextFrame = true
                lastFrameTime = 0L
                vd.resize(width, height, densityDpi)
                vd.surface = newReader.surface
                handler.postDelayed({
                    try {
                        oldReader?.setOnImageAvailableListener(null, null)
                        oldReader?.close()
                    } catch (ignored: Exception) {}
                }, 80L)
                Log.i(TAG, "Refreshed screen capture surface: ${width}x${height} @ ${densityDpi}dpi")
            } catch (e: Exception) {
                Log.w(TAG, "Error refreshing virtual display surface: ${e.message}")
            }
        }
    }

    /**
     * Starts screen projection using user-authorized MediaProjection.
     */
    @SuppressLint("WrongConstant")
    fun startCapture(
        projection: MediaProjection,
        width: Int = 1280,
        height: Int = 720,
        densityDpi: Int = 320
    ) {
        if (isCapturing) stopCapture()

        try {
            this.mediaProjection = projection
            this.captureWidth = width
            this.captureHeight = height
            this.captureDensityDpi = densityDpi

            // Run image processing on dedicated background HandlerThread (NEVER on Main Looper!)
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            captureHandler = handler

            // IMPORTANT: In Android 14+ (API 34+), projection.registerCallback MUST be registered
            // BEFORE calling createVirtualDisplay, otherwise an IllegalStateException is thrown.
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system")
                    stopCapture()
                    onCaptureStopped?.invoke()
                }
            }
            projectionCallback = callback
            projection.registerCallback(callback, handler)

            val reader = createImageReader(width, height, handler)
            imageReader = reader

            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                flags,
                reader.surface,
                null,
                handler
            )

            isCapturing = true
            Log.i(TAG, "Screen capture initialized: ${width}x${height} @ ${densityDpi}dpi on background thread")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen capture", e)
            onCaptureError?.invoke("Screen capture failed: ${e.message}")
            stopCapture()
        }
    }

    @SuppressLint("WrongConstant")
    private fun createImageReader(width: Int, height: Int, handler: Handler): ImageReader {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        return ImageReader.newInstance(safeW, safeH, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ reader ->
                if (!isCapturing) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                val elapsed = now - lastFrameTime
                if (!unthrottledMode && !forceNextFrame && elapsed < frameIntervalMs) {
                    // Schedule trailing-edge capture so the final clean frame of a UI transition is never lost!
                    val remaining = (frameIntervalMs - elapsed).coerceIn(16L, frameIntervalMs)
                    handler.removeCallbacks(trailingFrameRunnable)
                    handler.postDelayed(trailingFrameRunnable, remaining)
                    return@setOnImageAvailableListener
                }
                handler.removeCallbacks(trailingFrameRunnable)
                forceNextFrame = false
                lastFrameTime = now

                val image = try {
                    reader.acquireLatestImage()
                } catch (e: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                processImage(image)
            }, handler)
        }
    }

    /**
     * Dynamically updates the VirtualDisplay and ImageReader dimensions when the device
     * rotates (e.g., from Portrait launcher to Landscape 8 Ball Pool), preventing letterboxed
     * portrait frames that offset coordinates into the bottom-left corner.
     * Returns true if a resize was triggered.
     */
    fun ensureCaptureDimensions(width: Int, height: Int, densityDpi: Int): Boolean {
        if (!isCapturing || width <= 0 || height <= 0) return false
        if (width == captureWidth && height == captureHeight) return false

        val handler = captureHandler ?: return false
        val vd = virtualDisplay ?: return false

        captureWidth = width
        captureHeight = height
        captureDensityDpi = densityDpi

        handler.post {
            try {
                val oldReader = imageReader
                val newReader = createImageReader(width, height, handler)
                imageReader = newReader
                lastFrameTime = 0L // Allow immediate next frame capture
                vd.resize(width, height, densityDpi)
                vd.surface = newReader.surface
                try {
                    oldReader?.setOnImageAvailableListener(null, null)
                    oldReader?.close()
                } catch (ignored: Exception) {}
                Log.i(TAG, "Resized screen capture to ${width}x${height} @ ${densityDpi}dpi")
            } catch (e: Exception) {
                Log.w(TAG, "Error resizing virtual display: ${e.message}")
            }
        }
        return true
    }

    private fun processImage(image: Image) {
        try {
            val planes = image.planes
            if (planes.isEmpty()) return
            val buffer: ByteBuffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)

            val croppedBitmap = if (rowPadding == 0) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height).also {
                    bitmap.recycle()
                }
            }

            onFrameCaptured?.invoke(croppedBitmap)
        } catch (e: Throwable) {
            Log.w(TAG, "Error decoding captured frame: ${e.message}")
        } finally {
            try {
                image.close()
            } catch (ignored: Exception) {}
        }
    }

    fun setFrameRate(fps: Int) {
        val validFps = fps.coerceIn(2, 30)
        frameIntervalMs = (1000L / validFps)
    }

    fun stopCapture() {
        isCapturing = false
        try {
            virtualDisplay?.release()
            virtualDisplay = null

            imageReader?.close()
            imageReader = null

            projectionCallback?.let { cb ->
                try {
                    mediaProjection?.unregisterCallback(cb)
                } catch (ignored: Exception) {}
            }
            projectionCallback = null

            mediaProjection?.stop()
            mediaProjection = null

            captureThread?.quitSafely()
            captureThread = null
            captureHandler = null
        } catch (e: Exception) {
            Log.w(TAG, "Error cleaning up projection: ${e.message}")
        }
    }
}
