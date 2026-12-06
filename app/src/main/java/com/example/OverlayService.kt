package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import kotlin.math.abs
import kotlin.math.max
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.example.model.Ball
import com.example.model.CalibrationData
import com.example.model.DisplaySettings
import com.example.model.GuidelineStyle
import com.example.model.Point2D
import com.example.model.ShotCandidate
import com.example.model.SpinParameters
import com.example.model.TableBounds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 8 Ball Pool Aim Extension Overlay Service.
 * Implements:
 * 1. Interactive 2D Cue Spin Pad & Power Gauge
 * 2. Auto-Shot Recommendation (Best Pot Solver)
 * 5. Multi-Ball Combo & Carom Predictor
 * 6. Cushion & Table Felt Calibration Profiles
 * 7. Smart Stealth & Display Customization
 */
class OverlayService : Service() {

    companion object {
        const val CHANNEL_ID = "display_assist_channel"
        const val NOTIFICATION_ID = 8801
        const val ACTION_START_PROJECTION = "com.example.action.START_PROJECTION"
        const val ACTION_STOP_OVERLAY = "com.example.action.STOP_OVERLAY"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        var isServiceRunning = false
            private set
    }

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("OverlayService", "Caught unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob() + coroutineExceptionHandler)
    private lateinit var windowManager: WindowManager

    // Core engines
    private lateinit var calibrationManager: CalibrationManager
    private lateinit var physicsEngine: PhysicsEngine
    private lateinit var trajectoryEngine: TrajectoryPredictionEngine
    private lateinit var bankShotCalculator: BankShotCalculator
    private lateinit var shotCandidateGenerator: ShotCandidateGenerator
    private lateinit var tableDetector: TableDetector
    private lateinit var ballDetector: BallDetector
    private lateinit var captureManager: ScreenCaptureManager

    // Floating Views
    private var overlayCanvasView: TransparentOverlayView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null

    private var floatingPillView: FrameLayout? = null
    private var floatingPillLayoutParams: WindowManager.LayoutParams? = null

    // Feature 1: Floating Spin Pad Window
    private var spinPadWindowView: View? = null
    private var isSpinPadOpen = false

    // State
    private val bitmapLock = Any()
    @Volatile
    private var latestBitmap: Bitmap? = null
    @Volatile
    private var latestBitmapTimestampMs: Long = 0L
    @Volatile
    private var isDetectingTable = false
    @Volatile
    private var isSolving = false
    @Volatile
    private var isSolvedShotLocked = false
    private var isMenuExpanded = false
    private val BUTTON_SIZE_DP = 54
    private val MENU_SIZE_DP = 280

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private var isScanning = false
    private var currentAimAngle = 0f
    private var currentTargetStubAngle: Float? = null
    private var currentSpin = SpinParameters()
    private var currentShotPower = 0.85f

    // Feature 2: Best Shot Candidates
    private var rankedCandidates: List<ShotCandidate> = emptyList()
    private var currentCandidateIndex = 0

    // Feature 6: Table Profiles
    private var profileIndex = 0

    // Feature 7: Display Settings
    private var displaySettings: DisplaySettings = DisplaySettings()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        calibrationManager = CalibrationManager(this)
        val calibration = calibrationManager.loadCalibration()
        displaySettings = calibrationManager.loadDisplaySettings()

        physicsEngine = PhysicsEngine(calibration)
        trajectoryEngine = TrajectoryPredictionEngine(physicsEngine, calibration)
        bankShotCalculator = BankShotCalculator(physicsEngine, calibration)
        shotCandidateGenerator = ShotCandidateGenerator(physicsEngine, trajectoryEngine, bankShotCalculator, calibration)
        tableDetector = TableDetector()
        ballDetector = BallDetector()
        captureManager = ScreenCaptureManager(this, serviceScope)

        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        setupTransparentOverlayCanvas()
        setupFloatingButtonWidget()

        startLiveAimTrackingLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != 0 && data != null) {
                    val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val projection = mpManager.getMediaProjection(resultCode, data)
                    if (projection != null) {
                        val (validWidth, validHeight, validDensity) = getCurrentScreenMetrics()

                        captureManager.onFrameCaptured = { bitmap ->
                            synchronized(bitmapLock) {
                                val prev = latestBitmap
                                latestBitmap = bitmap
                                latestBitmapTimestampMs = System.currentTimeMillis()
                                if (prev != null && prev != bitmap && !prev.isRecycled) {
                                    try {
                                        prev.recycle()
                                    } catch (ignored: Throwable) {}
                                }
                            }
                        }
                        captureManager.startCapture(projection, validWidth, validHeight, validDensity)
                    }
                }
            }
            ACTION_STOP_OVERLAY -> {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (w, h, density) = getCurrentScreenMetrics()
        captureManager.ensureCaptureDimensions(w, h, density)
    }

    private fun getCurrentScreenMetrics(): Triple<Int, Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val (width, height, density) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            val d = resources.configuration.densityDpi.takeIf { it > 0 } ?: metrics.densityDpi
            val w = max(bounds.width(), metrics.widthPixels)
            val h = if (bounds.width() >= bounds.height()) {
                kotlin.math.min(bounds.height(), metrics.heightPixels.takeIf { it > 0 } ?: bounds.height())
            } else {
                max(bounds.height(), metrics.heightPixels)
            }
            Triple(w, h, d)
        } else {
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
        val validWidth = if (width > 0) width else 1280
        val validHeight = if (height > 0) height else 720
        val validDensity = if (density > 0) density else 320
        return Triple(validWidth, validHeight, validDensity)
    }

    /**
     * Thread-safely extracts a downscaled copy of the latest captured screen frame,
     * automatically cropping out black letterbox bars if the VirtualDisplay buffer was
     * still in portrait mode while the physical screen is in landscape mode.
     */
    private fun extractNormalizedScreenBitmap(targetScreenW: Int, targetScreenH: Int, maxDimLimit: Int = 960): Bitmap? {
        return synchronized(bitmapLock) {
            val b = latestBitmap
            if (b == null || b.isRecycled || b.width <= 0 || b.height <= 0) {
                return@synchronized null
            }
            try {
                val isScreenLandscape = targetScreenW > targetScreenH
                val isBmpPortrait = b.width < b.height

                // If the screen is landscape (8 Ball Pool) but the frame buffer was captured in
                // portrait before VirtualDisplay finished resizing, Android letterboxes the
                // landscape screen into the vertical center of the portrait bitmap.
                val (cropX, cropY, cropW, cropH) = if (isScreenLandscape && isBmpPortrait && targetScreenW > 0 && targetScreenH > 0) {
                    val activeH = (b.width.toFloat() * (targetScreenH.toFloat() / targetScreenW.toFloat()))
                        .toInt()
                        .coerceIn(1, b.height)
                    val topY = ((b.height - activeH) / 2).coerceAtLeast(0)
                    arrayOf(0, topY, b.width, activeH)
                } else if (!isScreenLandscape && !isBmpPortrait && targetScreenW > 0 && targetScreenH > 0) {
                    val activeW = (b.height.toFloat() * (targetScreenW.toFloat() / targetScreenH.toFloat()))
                        .toInt()
                        .coerceIn(1, b.width)
                    val leftX = ((b.width - activeW) / 2).coerceAtLeast(0)
                    arrayOf(leftX, 0, activeW, b.height)
                } else {
                    arrayOf(0, 0, b.width, b.height)
                }

                val subBmp = if (cropX == 0 && cropY == 0 && cropW == b.width && cropH == b.height) {
                    b
                } else {
                    Bitmap.createBitmap(b, cropX, cropY, cropW, cropH)
                }

                val maxDim = max(subBmp.width, subBmp.height)
                val result = if (maxDim > maxDimLimit) {
                    val s = maxDimLimit.toFloat() / maxDim.toFloat()
                    val targetW = (subBmp.width * s).toInt().coerceAtLeast(1)
                    val targetH = (subBmp.height * s).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(subBmp, targetW, targetH, true)
                } else {
                    subBmp.copy(subBmp.config ?: Bitmap.Config.ARGB_8888, false)
                }

                if (subBmp !== b && subBmp !== result && !subBmp.isRecycled) {
                    subBmp.recycle()
                }
                result
            } catch (t: Throwable) {
                Log.w("OverlayService", "Failed to snapshot screen bitmap", t)
                null
            }
        }
    }

    /**
     * Initializes the full-screen transparent canvas overlay for drawing guidelines.
     */
    private fun setupTransparentOverlayCanvas() {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        overlayLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val (initW, initH, _) = getCurrentScreenMetrics()
        val (initNudgeX, initNudgeY) = calibrationManager.getScreenOffset()
        val savedManualBounds = calibrationManager.getManualTableBoundsForScreen(initW, initH)
        if (savedManualBounds != null) {
            val savedCalib = calibrationManager.saveManualTableBounds(savedManualBounds, initW, initH)
            physicsEngine.updateCalibration(savedCalib)
            trajectoryEngine.updateCalibration(savedCalib)
            bankShotCalculator.updateCalibration(savedCalib)
            shotCandidateGenerator.updateCalibration(savedCalib)
        }

        overlayCanvasView = TransparentOverlayView(this).apply {
            displaySettings = this@OverlayService.displaySettings
            calibration = calibrationManager.loadCalibration()
            nudgeOffsetX = initNudgeX
            nudgeOffsetY = initNudgeY
            onAimAdjusted = { adjustedAngle ->
                isSolvedShotLocked = false
                recommendedCandidate = null
                currentAimAngle = adjustedAngle
                currentTargetStubAngle = null
                recalculateAimExtension()
            }
            onCueBallMoved = { newCuePos ->
                isSolvedShotLocked = false
                recommendedCandidate = null
                currentTargetStubAngle = null
                val curCue = cueBall
                if (curCue != null) {
                    val updatedCue = curCue.copy(position = newCuePos)
                    cueBall = updatedCue
                    allDetectedBalls = allDetectedBalls.map {
                        if (it.id == updatedCue.id || it.isCueBall) updatedCue else it
                    }
                    recalculateAimExtension()
                }
            }
            onOffsetNudged = { dx, dy ->
                nudgeOverlayAlignment(dx, dy)
            }
            onOffsetReset = {
                resetOverlayAlignment()
            }
            onTableBoundsConfirmed = { confirmedBounds ->
                val (w, h, _) = getCurrentScreenMetrics()
                val ovW = width.takeIf { it > 0 } ?: w
                val ovH = height.takeIf { it > 0 } ?: h
                val updatedCalib = calibrationManager.saveManualTableBounds(confirmedBounds, ovW, ovH)
                calibration = updatedCalib
                physicsEngine.updateCalibration(updatedCalib)
                trajectoryEngine.updateCalibration(updatedCalib)
                bankShotCalculator.updateCalibration(updatedCalib)
                shotCandidateGenerator.updateCalibration(updatedCalib)

                isTableSelectionMode = false
                updateOverlayTouchability(isPassThroughMode)
                invalidate()

                detectTableAndExtendAim(wasTableSelectionActive = true)
            }
            onTableBoundsResetRequested = {
                val (w, h, _) = getCurrentScreenMetrics()
                val ovW = width.takeIf { it > 0 } ?: w
                val ovH = height.takeIf { it > 0 } ?: h
                calibrationManager.clearManualTableBounds()
                getDefaultLandscapeTableBounds(ovW, ovH)
            }
            onTableSelectionCancelled = {
                isTableSelectionMode = false
                updateOverlayTouchability(isPassThroughMode)
                invalidate()
            }
            onBounceCalibrationUpdated = { updatedCalib ->
                calibration = updatedCalib
                physicsEngine.updateCalibration(updatedCalib)
                trajectoryEngine.updateCalibration(updatedCalib)
                bankShotCalculator.updateCalibration(updatedCalib)
                shotCandidateGenerator.updateCalibration(updatedCalib)
                recalculateAimExtension()
            }
            onBounceTrainingSaved = { confirmedCalib ->
                calibrationManager.saveBounceTraining(
                    bounceAngleFactor = confirmedCalib.bounceAngleFactor,
                    cushionInsetOffset = confirmedCalib.cushionInsetOffset,
                    collisionThrowDegrees = confirmedCalib.collisionThrowDegrees,
                    cueDeflectionOffsetDegrees = confirmedCalib.cueDeflectionOffsetDegrees,
                    ghostRadiusScale = confirmedCalib.ghostRadiusScale
                )
                calibration = confirmedCalib
                physicsEngine.updateCalibration(confirmedCalib)
                trajectoryEngine.updateCalibration(confirmedCalib)
                bankShotCalculator.updateCalibration(confirmedCalib)
                shotCandidateGenerator.updateCalibration(confirmedCalib)
                isBounceTrainingMode = false
                updateOverlayTouchability(isPassThroughMode)
                recalculateAimExtension()
                Toast.makeText(
                    this@OverlayService,
                    "✓ Trained bounce & throw lines saved!",
                    Toast.LENGTH_SHORT
                ).show()
            }
            onBounceTrainingResetRequested = {
                val resetCalib = calibrationManager.resetBounceTraining().copy(
                    tableBounds = calibration.tableBounds,
                    ballRadius = calibration.ballRadius,
                    pocketRadius = calibration.pocketRadius
                )
                calibration = resetCalib
                physicsEngine.updateCalibration(resetCalib)
                trajectoryEngine.updateCalibration(resetCalib)
                bankShotCalculator.updateCalibration(resetCalib)
                shotCandidateGenerator.updateCalibration(resetCalib)
                recalculateAimExtension()
                Toast.makeText(
                    this@OverlayService,
                    "Bounce & throw physics reset to 8BP defaults",
                    Toast.LENGTH_SHORT
                ).show()
                resetCalib
            }
            onBounceTrainingClosed = {
                isBounceTrainingMode = false
                updateOverlayTouchability(isPassThroughMode)
                invalidate()
            }
        }

        windowManager.addView(overlayCanvasView, overlayLayoutParams)
    }

    /**
     * Shifts all detected balls, cue ball, table bounds, and trajectory by (dx, dy) pixels in real time
     * and persists the offset for all future app launches.
     */
    private fun nudgeOverlayAlignment(dx: Float, dy: Float, labelView: TextView? = null) {
        val (curX, curY) = calibrationManager.getScreenOffset()
        val newX = (curX + dx).coerceIn(-300f, 300f)
        val newY = (curY + dy).coerceIn(-300f, 300f)
        val appliedDx = newX - curX
        val appliedDy = newY - curY
        calibrationManager.saveScreenOffset(newX, newY)

        overlayCanvasView?.let { ov ->
            ov.nudgeOffsetX = newX
            ov.nudgeOffsetY = newY
            if (ov.allDetectedBalls.isNotEmpty()) {
                ov.allDetectedBalls = ov.allDetectedBalls.map { b ->
                    b.copy(position = Point2D(b.position.x + appliedDx, b.position.y + appliedDy))
                }
            }
            ov.cueBall = ov.cueBall?.let { c ->
                c.copy(position = Point2D(c.position.x + appliedDx, c.position.y + appliedDy))
            }
            ov.pointedBall = ov.pointedBall?.let { p ->
                p.copy(position = Point2D(p.position.x + appliedDx, p.position.y + appliedDy))
            }
            if (ov.isAimActive) {
                recalculateAimExtension()
            } else {
                ov.invalidate()
            }
        }

        labelView?.text = formatOffsetText(newX, newY)
    }

    private fun resetOverlayAlignment(labelView: TextView? = null) {
        val (curX, curY) = calibrationManager.getScreenOffset()
        val appliedDx = -curX
        val appliedDy = -curY
        calibrationManager.resetScreenOffset()

        overlayCanvasView?.let { ov ->
            ov.nudgeOffsetX = 0f
            ov.nudgeOffsetY = 0f
            if (ov.allDetectedBalls.isNotEmpty()) {
                ov.allDetectedBalls = ov.allDetectedBalls.map { b ->
                    b.copy(position = Point2D(b.position.x + appliedDx, b.position.y + appliedDy))
                }
            }
            ov.cueBall = ov.cueBall?.let { c ->
                c.copy(position = Point2D(c.position.x + appliedDx, c.position.y + appliedDy))
            }
            ov.pointedBall = ov.pointedBall?.let { p ->
                p.copy(position = Point2D(p.position.x + appliedDx, p.position.y + appliedDy))
            }
            if (ov.isAimActive) {
                recalculateAimExtension()
            } else {
                ov.invalidate()
            }
        }

        labelView?.text = formatOffsetText(0f, 0f)
        Toast.makeText(this, "Ball ring offset reset to (0, 0)", Toast.LENGTH_SHORT).show()
    }

    private fun formatOffsetText(ox: Float, oy: Float): String {
        val xi = ox.toInt()
        val yi = oy.toInt()
        val xs = if (xi >= 0) "+$xi" else "$xi"
        val ys = if (yi >= 0) "+$yi" else "$yi"
        return "X:$xs Y:$ys"
    }

    private fun getDefaultLandscapeTableBounds(screenW: Int, screenH: Int): TableBounds {
        val w = screenW.toFloat().coerceAtLeast(600f)
        val h = screenH.toFloat().coerceAtLeast(400f)
        val tableH = h * 0.65f
        val tableW = (tableH * 1.98f).coerceAtMost(w * 0.66f)
        val left = (w - tableW) / 2f
        val top = h * 0.225f
        return TableBounds(left, top, left + tableW, top + tableH)
    }

    private fun startManualTableSelectionMode() {
        val ov = overlayCanvasView ?: return
        if (isMenuExpanded) {
            closeSquareMenu()
        }

        val (realW, realH, _) = getCurrentScreenMetrics()
        val ovW = ov.width.takeIf { it > 0 } ?: realW
        val ovH = ov.height.takeIf { it > 0 } ?: realH

        val initialBounds = calibrationManager.getManualTableBoundsForScreen(ovW, ovH)
            ?: ov.calibration.tableBounds.takeIf {
                it.width > 220f && it.height > 120f && it.right <= ovW + 20f && it.bottom <= ovH + 20f
            }
            ?: getDefaultLandscapeTableBounds(ovW, ovH)

        ov.isBounceTrainingMode = false
        ov.editingTableBounds = initialBounds
        ov.isTableSelectionMode = true
        // Make overlay touchable while adjusting table borders
        updateOverlayTouchability(passThrough = false)
        ov.invalidate()

        Toast.makeText(
            this,
            "📐 Drag corners/edges to fit table cushions, then tap ✓ SAVE & DETECT",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun startBounceTrainingMode() {
        val ov = overlayCanvasView ?: return
        if (isMenuExpanded) {
            closeSquareMenu()
        }

        if (ov.cueBall == null || !ov.isAimActive) {
            detectTableAndExtendAim(enterBounceTrainingAfter = true)
            return
        }

        ov.isTableSelectionMode = false
        ov.isBounceTrainingMode = true
        updateOverlayTouchability(passThrough = false)
        recalculateAimExtension()

        Toast.makeText(
            this,
            "🎯 Drag 🟢BOUNCE, 🟣RAIL, 🟠THROW, or ⚡TANGENT handles to train lines, then tap ✓ SAVE",
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * Initializes the movable floating button pill widget.
     */
    /**
     * Initializes the small round floating movable button widget.
     */
    private fun setupFloatingButtonWidget() {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val btnPx = dpToPx(BUTTON_SIZE_DP)
        floatingPillLayoutParams = WindowManager.LayoutParams(
            btnPx,
            btnPx,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 120
        }

        val frame = FrameLayout(this)
        renderFloatingUI(frame)

        floatingPillView = frame
        windowManager.addView(floatingPillView, floatingPillLayoutParams)
    }

    private fun openSquareMenu() {
        isMenuExpanded = true
        val menuPx = dpToPx(MENU_SIZE_DP)
        val displayMetrics = resources.displayMetrics
        val maxX = (displayMetrics.widthPixels - menuPx - dpToPx(8)).coerceAtLeast(0)
        val maxY = (displayMetrics.heightPixels - menuPx - dpToPx(8)).coerceAtLeast(0)
        floatingPillLayoutParams?.x = (floatingPillLayoutParams?.x ?: 0).coerceIn(0, maxX)
        floatingPillLayoutParams?.y = (floatingPillLayoutParams?.y ?: 0).coerceIn(0, maxY)
        floatingPillLayoutParams?.width = menuPx
        floatingPillLayoutParams?.height = menuPx

        floatingPillView?.let { frame ->
            renderFloatingUI(frame)
            windowManager.updateViewLayout(frame, floatingPillLayoutParams)
        }
    }

    private fun closeSquareMenu() {
        isMenuExpanded = false
        val btnPx = dpToPx(BUTTON_SIZE_DP)
        floatingPillLayoutParams?.width = btnPx
        floatingPillLayoutParams?.height = btnPx

        floatingPillView?.let { frame ->
            renderFloatingUI(frame)
            windowManager.updateViewLayout(frame, floatingPillLayoutParams)
        }
    }

    /**
     * Renders either:
     * - A small round floating movable button (when collapsed)
     * - A square floating menu with toggles for every on/off feature (when opened)
     */
    private fun renderFloatingUI(container: FrameLayout) {
        container.removeAllViews()

        if (!isMenuExpanded) {
            renderRoundFloatingButton(container)
        } else {
            renderSquareMenu(container)
        }
    }

    /**
     * Renders a small round, glowing, movable floating button with an 8-ball icon.
     */
    private fun renderRoundFloatingButton(container: FrameLayout) {
        val btnPx = dpToPx(BUTTON_SIZE_DP)

        val buttonLayout = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(btnPx, btnPx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xF00A0E1A.toInt()) // Sleek dark metallic glass
                setStroke(dpToPx(2), 0xFF00E676.toInt()) // Vibrant emerald glowing ring
            }
        }

        // Center 8-ball icon
        val iconView = TextView(this).apply {
            text = "🎱"
            textSize = 22f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        buttonLayout.addView(iconView)

        // Status indicator dot at top-right
        val dot = View(this).apply {
            val dotPx = dpToPx(8)
            layoutParams = FrameLayout.LayoutParams(dotPx, dotPx).apply {
                gravity = Gravity.TOP or Gravity.END
                setMargins(0, dpToPx(3), dpToPx(3), 0)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF00E676.toInt())
            }
        }
        buttonLayout.addView(dot)

        // Draggable & clickable touch listener
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        buttonLayout.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = floatingPillLayoutParams?.x ?: 0
                    initialY = floatingPillLayoutParams?.y ?: 0
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (dx * dx + dy * dy > 36)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        floatingPillLayoutParams?.x = initialX + dx
                        floatingPillLayoutParams?.y = initialY + dy
                        windowManager.updateViewLayout(floatingPillView, floatingPillLayoutParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        openSquareMenu()
                    }
                    true
                }
                else -> false
            }
        }

        container.addView(buttonLayout)
    }

    /**
     * Renders a clean square menu with title, quick actions, and individual toggle switches
     * for every on/off feature.
     */
    private fun renderSquareMenu(container: FrameLayout) {
        val rootSquare = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable().apply {
                setColor(0xF80B1120.toInt()) // Deep dark slate glass
                cornerRadius = dpToPx(18).toFloat()
                setStroke(dpToPx(2), 0xFF00E676.toInt()) // Emerald glowing border
            }
        }

        // 1. Header Bar with Drag Handle and Close Button
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(12), dpToPx(8), dpToPx(10), dpToPx(6))
            background = GradientDrawable().apply {
                setColor(0x3300E676.toInt())
                cornerRadii = floatArrayOf(
                    dpToPx(16).toFloat(), dpToPx(16).toFloat(),
                    dpToPx(16).toFloat(), dpToPx(16).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        val headerTitle = TextView(this).apply {
            text = "🎱 AIM ELZIN"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
        }
        header.addView(headerTitle)

        val dragHandle = TextView(this).apply {
            text = "⠿"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 13f
            setPadding(dpToPx(4), 0, dpToPx(8), 0)
        }
        header.addView(dragHandle)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFFF5252.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            setOnClickListener {
                closeSquareMenu()
            }
        }
        header.addView(closeBtn)

        // Dragging listener on header bar to move square menu
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        header.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = floatingPillLayoutParams?.x ?: 0
                    initialY = floatingPillLayoutParams?.y ?: 0
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    floatingPillLayoutParams?.x = initialX + dx
                    floatingPillLayoutParams?.y = initialY + dy
                    windowManager.updateViewLayout(floatingPillView, floatingPillLayoutParams)
                    true
                }
                else -> true
            }
        }
        rootSquare.addView(header)

        // 2. Quick Actions Row: [ 🎯 DETECT ] [ ⭐ SOLVE ] [ ✕ CLEAR ]
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(2))
        }

        val detectBtn = createActionButton("🎯 DETECT", 0xFF00C853.toInt()) {
            detectTableAndExtendAim()
        }
        actionsRow.addView(detectBtn)

        val solveBtn = createActionButton("⭐ SOLVE", 0xFFFF8F00.toInt()) {
            solveBestShot()
        }
        actionsRow.addView(solveBtn)

        val clearBtn = createActionButton("✕ CLEAR", 0xFF334155.toInt()) {
            isSolvedShotLocked = false
            overlayCanvasView?.clearAim()
            rankedCandidates = emptyList()
            Toast.makeText(this@OverlayService, "Aim lines cleared", Toast.LENGTH_SHORT).show()
        }
        actionsRow.addView(clearBtn)

        rootSquare.addView(actionsRow)

        // 2b. Manual Table Selection & Interactive Bounce Trainer Row (Saved across launches)
        val tableRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(4))
        }
        val hasSavedTable = calibrationManager.hasSavedManualBounds()
        val tableBtnText = if (hasSavedTable) "📐 BORDERS ✓" else "📐 SET BORDERS"
        val tableBtnColor = if (hasSavedTable) 0xFF0284C7.toInt() else 0xFF2563EB.toInt()
        val setTableBtn = createActionButton(tableBtnText, tableBtnColor) {
            startManualTableSelectionMode()
        }
        tableRow.addView(setTableBtn)

        val trainBounceBtn = createActionButton("🎯 TRAIN BOUNCE", 0xFF7C3AED.toInt()) {
            startBounceTrainingMode()
        }
        tableRow.addView(trainBounceBtn)
        rootSquare.addView(tableRow)

        // Divider
        val divider1 = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(1)
            ).apply { setMargins(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(2)) }
            setBackgroundColor(0x33475569.toInt())
        }
        rootSquare.addView(divider1)

        // 3. ScrollView containing Classified Feature Toggles
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.0f
            )
            isFillViewport = true
        }

        val togglesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(2), 0, dpToPx(4))
        }

        // --- CATEGORY 1: TRAJECTORY & PHYSICS ---
        togglesContainer.addView(createCategoryHeader("TRAJECTORY & PHYSICS"))

        togglesContainer.addView(createToggleRow(
            icon = "🎯",
            title = "Aim & Cushion Lines",
            subtitle = "Primary cue ray & rail bounces",
            initialChecked = overlayCanvasView?.isAimGuidelinesEnabled ?: true
        ) { isChecked ->
            overlayCanvasView?.isAimGuidelinesEnabled = isChecked
            overlayCanvasView?.invalidate()
        })

        togglesContainer.addView(createToggleRow(
            icon = "⚡",
            title = "Cue Ball Deflection",
            subtitle = "90° tangent path after impact",
            initialChecked = overlayCanvasView?.isCueDeflectionEnabled ?: true
        ) { isChecked ->
            overlayCanvasView?.isCueDeflectionEnabled = isChecked
            overlayCanvasView?.invalidate()
        })

        togglesContainer.addView(createToggleRow(
            icon = "🔮",
            title = "Combo & Carom Paths",
            subtitle = "Secondary ball-to-ball routes",
            initialChecked = overlayCanvasView?.isComboPredictionEnabled ?: true
        ) { isChecked ->
            overlayCanvasView?.isComboPredictionEnabled = isChecked
            overlayCanvasView?.invalidate()
        })

        // --- CATEGORY 2: CONTROLS & DISPLAY ---
        togglesContainer.addView(createCategoryHeader("CONTROLS & DISPLAY"))

        togglesContainer.addView(createToggleRow(
            icon = "👆",
            title = "Touch Game Pass",
            subtitle = "ON: Play game • OFF: Drag aim",
            initialChecked = overlayCanvasView?.isPassThroughMode ?: false
        ) { isChecked ->
            overlayCanvasView?.isPassThroughMode = isChecked
            updateOverlayTouchability(isChecked)
            overlayCanvasView?.invalidate()
        })

        togglesContainer.addView(createToggleRow(
            icon = "✨",
            title = "Neon Laser Style",
            subtitle = "Laser beam vs 8BP dotted line",
            initialChecked = displaySettings.style == GuidelineStyle.NEON_LASER
        ) { isChecked ->
            val nextStyle = if (isChecked) GuidelineStyle.NEON_LASER else GuidelineStyle.CLASSIC_8BP
            displaySettings = displaySettings.copy(style = nextStyle)
            calibrationManager.saveDisplaySettings(displaySettings)
            overlayCanvasView?.displaySettings = displaySettings
            overlayCanvasView?.invalidate()
        })

        // --- CATEGORY 3: BALL RING ALIGNMENT NUDGE ---
        togglesContainer.addView(createCategoryHeader("BALL RING ALIGNMENT (X/Y NUDGE)"))
        togglesContainer.addView(createAlignmentNudgeRow())

        // --- CATEGORY 4: BOUNCE & THROW LINE TRAINING ---
        togglesContainer.addView(createCategoryHeader("BOUNCE & THROW LINE TRAINING"))
        togglesContainer.addView(createBounceFineTuneRow())

        scrollView.addView(togglesContainer)
        rootSquare.addView(scrollView)

        // Divider
        val divider2 = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(1)
            ).apply { setMargins(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(2)) }
            setBackgroundColor(0x33475569.toInt())
        }
        rootSquare.addView(divider2)

        // 4. Footer Row: [ ⚙ Profile ] [ 🛑 Stop Tool ]
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(6))
        }

        val profiles = calibrationManager.getProfiles()
        val curProfile = profiles.getOrNull(profileIndex) ?: profiles.first()
        val profileBtn = createActionButton("⚙ ${curProfile.name.take(10)}", 0xFF475569.toInt()) {
            cycleTableProfile(it as Button)
        }
        footer.addView(profileBtn)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1.0f)
        }
        footer.addView(spacer)

        val exitBtn = createActionButton("🛑 Stop Tool", 0xFFDC2626.toInt()) {
            stopSelf()
        }
        footer.addView(exitBtn)

        rootSquare.addView(footer)
        container.addView(rootSquare)
    }

    private fun createCategoryHeader(title: String): View {
        return TextView(this).apply {
            text = title
            setTextColor(0xFF00E676.toInt())
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(2))
        }
    }

    private fun createBounceFineTuneRow(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(6))
        }

        val curCalib = overlayCanvasView?.calibration ?: calibrationManager.loadCalibration()
        val statusTv = TextView(this).apply {
            text = formatBounceStatus(curCalib)
            setTextColor(0xFFA78BFA.toInt())
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpToPx(2), 0, dpToPx(2), dpToPx(4))
        }
        col.addView(statusTv)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makeTuneBtn(label: String, strokeHex: Int, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 9f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(dpToPx(3), dpToPx(5), dpToPx(3), dpToPx(5))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply {
                    setMargins(dpToPx(2), 0, dpToPx(2), 0)
                }
                background = GradientDrawable().apply {
                    setColor(0xFF1E293B.toInt())
                    cornerRadius = dpToPx(6).toFloat()
                    setStroke(dpToPx(1), strokeHex)
                }
                setOnClickListener { onClick() }
            }
        }

        fun adjustBounceParams(dBounce: Float, dThrow: Float, reset: Boolean = false) {
            val ov = overlayCanvasView ?: return
            val base = ov.calibration
            val updated = if (reset) {
                calibrationManager.resetBounceTraining().copy(
                    tableBounds = base.tableBounds,
                    ballRadius = base.ballRadius,
                    pocketRadius = base.pocketRadius
                )
            } else {
                val nextBounce = (base.bounceAngleFactor + dBounce).coerceIn(0.65f, 1.35f)
                val nextThrow = (base.collisionThrowDegrees + dThrow).coerceIn(-12f, 12f)
                calibrationManager.saveBounceTraining(
                    bounceAngleFactor = nextBounce,
                    cushionInsetOffset = base.cushionInsetOffset,
                    collisionThrowDegrees = nextThrow,
                    cueDeflectionOffsetDegrees = base.cueDeflectionOffsetDegrees,
                    ghostRadiusScale = base.ghostRadiusScale
                )
                base.copy(
                    bounceAngleFactor = nextBounce,
                    collisionThrowDegrees = nextThrow
                )
            }
            ov.calibration = updated
            physicsEngine.updateCalibration(updated)
            trajectoryEngine.updateCalibration(updated)
            bankShotCalculator.updateCalibration(updated)
            shotCandidateGenerator.updateCalibration(updated)
            statusTv.text = formatBounceStatus(updated)
            if (ov.isAimActive) {
                recalculateAimExtension()
            } else {
                ov.invalidate()
            }
        }

        row.addView(makeTuneBtn("-Bnc", 0xFF00E676.toInt()) { adjustBounceParams(-0.02f, 0f) })
        row.addView(makeTuneBtn("+Bnc", 0xFF00E676.toInt()) { adjustBounceParams(0.02f, 0f) })
        row.addView(makeTuneBtn("-Thr", 0xFFFFB300.toInt()) { adjustBounceParams(0f, -0.5f) })
        row.addView(makeTuneBtn("+Thr", 0xFFFFB300.toInt()) { adjustBounceParams(0f, 0.5f) })
        row.addView(makeTuneBtn("Reset", 0xFF94A3B8.toInt()) { adjustBounceParams(0f, 0f, reset = true) })

        col.addView(row)
        return col
    }

    private fun formatBounceStatus(c: CalibrationData): String {
        val bncPct = (c.bounceAngleFactor * 100f).toInt()
        val thrStr = String.format(java.util.Locale.US, "%+.1f°", c.collisionThrowDegrees)
        val railStr = String.format(java.util.Locale.US, "%+.1fpx", c.cushionInsetOffset)
        return "Bounce: $bncPct% • Throw: $thrStr • Rail: $railStr"
    }

    private fun createAlignmentNudgeRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(6))
        }

        val (initOx, initOy) = calibrationManager.getScreenOffset()
        val statusTv = TextView(this).apply {
            text = formatOffsetText(initOx, initOy)
            setTextColor(0xFF38BDF8.toInt())
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dpToPx(4), 0, dpToPx(4), 0)
        }

        fun makeNudgeBtn(label: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(dpToPx(4), dpToPx(5), dpToPx(4), dpToPx(5))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply {
                    setMargins(dpToPx(2), 0, dpToPx(2), 0)
                }
                background = GradientDrawable().apply {
                    setColor(0xFF1E293B.toInt())
                    cornerRadius = dpToPx(6).toFloat()
                    setStroke(dpToPx(1), 0xFF00E5FF.toInt())
                }
                setOnClickListener { onClick() }
            }
        }

        row.addView(makeNudgeBtn("◀X") { nudgeOverlayAlignment(-4f, 0f, statusTv) })
        row.addView(makeNudgeBtn("X▶") { nudgeOverlayAlignment(4f, 0f, statusTv) })
        row.addView(makeNudgeBtn("▲Y") { nudgeOverlayAlignment(0f, -4f, statusTv) })
        row.addView(makeNudgeBtn("Y▼") { nudgeOverlayAlignment(0f, 4f, statusTv) })
        row.addView(makeNudgeBtn("0,0") { resetOverlayAlignment(statusTv) })
        row.addView(statusTv)

        return row
    }

    private fun createToggleRow(
        icon: String,
        title: String,
        subtitle: String,
        initialChecked: Boolean,
        onCheckedChange: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(10), dpToPx(4), dpToPx(10), dpToPx(4))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
        }

        val titleTv = TextView(this).apply {
            text = "$icon  $title"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }
        textCol.addView(titleTv)

        val subTv = TextView(this).apply {
            text = subtitle
            setTextColor(0xFF94A3B8.toInt())
            textSize = 9f
        }
        textCol.addView(subTv)

        val toggle = Switch(this).apply {
            isChecked = initialChecked

            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            )
            val thumbColors = intArrayOf(
                0xFF00E676.toInt(), // Vibrant Emerald On
                0xFF94A3B8.toInt()  // Slate Off
            )
            val trackColors = intArrayOf(
                0x7700E676.toInt(), // Translucent Emerald On
                0x33475569.toInt()  // Dark Slate Off
            )
            thumbTintList = ColorStateList(states, thumbColors)
            trackTintList = ColorStateList(states, trackColors)

            setOnCheckedChangeListener { _, isChecked ->
                onCheckedChange(isChecked)
            }
        }

        row.addView(textCol)
        row.addView(toggle)
        return row
    }

    private fun createActionButton(label: String, colorHex: Int, onClick: (View) -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            background = GradientDrawable().apply {
                setColor(colorHex)
                cornerRadius = dpToPx(8).toFloat()
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dpToPx(2), 0, dpToPx(2), 0) }
            layoutParams = lp
            setOnClickListener(onClick)
        }
    }

    /**
     * Feature 1: Toggles the Interactive 2D Cue Ball Spin Pad & Power Gauge Dialog.
     */
    private fun toggleSpinPadWindow() {
        if (isSpinPadOpen) {
            hideSpinPadWindow()
        } else {
            showSpinPadWindow()
        }
    }

    private fun showSpinPadWindow() {
        if (spinPadWindowView != null) return

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(20, 16, 20, 16)
            background = GradientDrawable().apply {
                setColor(0xF80A0E1A.toInt())
                cornerRadius = 24f
                setStroke(2, 0xFF0284C7.toInt())
            }
        }

        // Header with title and close button
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12 }
        }

        val title = TextView(this).apply {
            text = "🎱 2D CUE SPIN & POWER"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(title)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFFF5252.toInt())
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12, 0, 4, 0)
            setOnClickListener { hideSpinPadWindow() }
        }
        header.addView(closeBtn)
        card.addView(header)

        // Interactive 2D Spin Ball
        val spinPad = SpinPadView(this).apply {
            setSpin(currentSpin)
            layoutParams = LinearLayout.LayoutParams(220, 220).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = 10
            }
        }
        card.addView(spinPad)

        // Readout Text
        val readout = TextView(this).apply {
            text = "English: ${(currentSpin.sideSpin * 100).toInt()}% • Spin: ${(currentSpin.topSpin * 100).toInt()}%"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }
        card.addView(readout)

        spinPad.onSpinChanged = { newSpin ->
            currentSpin = newSpin
            readout.text = "English: ${(newSpin.sideSpin * 100).toInt()}% • Spin: ${(newSpin.topSpin * 100).toInt()}%"
            recalculateAimExtension()
        }

        // Quick Preset Chips (Center, Top, Draw, Left, Right)
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        val presets = listOf(
            Pair("Center", SpinParameters(0f, 0f)),
            Pair("Top ⬆", SpinParameters(0.85f, 0f)),
            Pair("Draw ⬇", SpinParameters(-0.85f, 0f)),
            Pair("Left ⬅", SpinParameters(0f, -0.75f)),
            Pair("Right ➡", SpinParameters(0f, 0.75f))
        )

        for ((name, pSpin) in presets) {
            val chip = Button(this).apply {
                text = name
                setTextColor(Color.WHITE)
                textSize = 9.5f
                setPadding(8, 4, 8, 4)
                background = GradientDrawable().apply {
                    setColor(0xFF1E293B.toInt())
                    cornerRadius = 8f
                }
                val chipLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(2, 0, 2, 0) }
                layoutParams = chipLp
                setOnClickListener {
                    spinPad.setSpin(pSpin)
                    currentSpin = pSpin
                    readout.text = "English: ${(pSpin.sideSpin * 100).toInt()}% • Spin: ${(pSpin.topSpin * 100).toInt()}%"
                    recalculateAimExtension()
                }
            }
            presetRow.addView(chip)
        }
        card.addView(presetRow)

        // Shot Power Selector Row (30%, 60%, 85%, 100%)
        val powerLabel = TextView(this).apply {
            text = "SHOT POWER"
            setTextColor(0xFF64748B.toInt())
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 4 }
        }
        card.addView(powerLabel)

        val powerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val powers = listOf(Pair("Soft 30%", 0.35f), Pair("Med 65%", 0.65f), Pair("Firm 85%", 0.85f), Pair("Max 100%", 1.0f))
        for ((pName, pVal) in powers) {
            val pBtn = Button(this).apply {
                text = pName
                setTextColor(Color.WHITE)
                textSize = 9.5f
                setPadding(8, 4, 8, 4)
                background = GradientDrawable().apply {
                    setColor(if (kotlin.math.abs(currentShotPower - pVal) < 0.1f) 0xFF00C853.toInt() else 0xFF1E293B.toInt())
                    cornerRadius = 8f
                }
                val pLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(2, 0, 2, 0) }
                layoutParams = pLp
                setOnClickListener {
                    currentShotPower = pVal
                    overlayCanvasView?.shotPower = pVal
                    recalculateAimExtension()
                    Toast.makeText(this@OverlayService, "Power: $pName", Toast.LENGTH_SHORT).show()
                    hideSpinPadWindow()
                }
            }
            powerRow.addView(pBtn)
        }
        card.addView(powerRow)

        spinPadWindowView = card
        windowManager.addView(spinPadWindowView, lp)
        isSpinPadOpen = true
    }

    private fun hideSpinPadWindow() {
        spinPadWindowView?.let {
            windowManager.removeView(it)
            spinPadWindowView = null
        }
        isSpinPadOpen = false
    }

    /**
     * Feature 2: Solves table and recommends best shot (highest probability legal pot).
     * Immediately solves if balls are already detected on screen, or scans fresh table state first if needed.
     */
    private fun solveBestShot(fromFreshDetection: Boolean = false) {
        if (isSolving) {
            Toast.makeText(this, "Calculating best shot...", Toast.LENGTH_SHORT).show()
            return
        }

        val ov = overlayCanvasView ?: return

        // 1. If a solved shot is already locked and user taps Solve again, cycle to the next ranked shot
        if (!fromFreshDetection && isSolvedShotLocked && rankedCandidates.size > 1 && ov.isAimActive) {
            if (isMenuExpanded) {
                closeSquareMenu()
            }
            currentCandidateIndex = (currentCandidateIndex + 1) % rankedCandidates.size
            applyCandidate(currentCandidateIndex)
            return
        }

        val cue = ov.cueBall
        val balls = ov.allDetectedBalls

        // 2. If no balls are detected yet, perform a fresh clean table scan and auto-solve immediately after
        if (!fromFreshDetection && (cue == null || balls.size < 2)) {
            detectTableAndExtendAim(autoSolveAfter = true)
            return
        }

        if (cue == null || balls.size < 2) {
            Toast.makeText(this, "Need Cue Ball + at least 1 Object Ball to calculate shot.", Toast.LENGTH_SHORT).show()
            return
        }

        if (isMenuExpanded) {
            closeSquareMenu()
        }
        isSolving = true

        serviceScope.launch(Dispatchers.Default) {
            try {
                val candidates = shotCandidateGenerator.generateCandidates(
                    cueBall = cue,
                    allBalls = balls,
                    tableBounds = ov.calibration.tableBounds
                )

                withContext(Dispatchers.Main) {
                    rankedCandidates = candidates
                    currentCandidateIndex = 0
                    if (candidates.isNotEmpty()) {
                        applyCandidate(0)
                    } else {
                        Toast.makeText(this@OverlayService, "No clear potting paths found. Adjust cue or re-detect.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                Log.e("OverlayService", "Error solving shot", e)
            } finally {
                isSolving = false
            }
        }
    }

    private fun applyCandidate(index: Int) {
        val ov = overlayCanvasView ?: return
        if (rankedCandidates.isEmpty()) {
            Toast.makeText(this, "No shot candidates found.", Toast.LENGTH_SHORT).show()
            return
        }

        val safeIndex = index.coerceIn(0, rankedCandidates.size - 1)
        val cand = rankedCandidates[safeIndex]
        isSolvedShotLocked = true
        ov.recommendedCandidate = cand
        currentAimAngle = cand.cueAimAngle
        ov.aimAngleDegrees = cand.cueAimAngle
        ov.pointedBall = ov.allDetectedBalls.firstOrNull { it.id == cand.targetBallId }
        ov.isAimActive = true

        // Directly apply pre-computed candidate trajectory without blocking the Main thread!
        ov.currentTrajectory = cand.trajectory
        ov.currentSpin = currentSpin
        ov.shotPower = currentShotPower
        ov.invalidate()

        val rankStr = "#${safeIndex + 1}/${rankedCandidates.size}"
        Toast.makeText(this, "⭐ Best Shot $rankStr: ${cand.description} (${cand.predictedSuccessRate.toInt()}%)", Toast.LENGTH_SHORT).show()
    }

    /**
     * Feature 6: Cycles table physics profiles (Standard, Pro Fast, Tight Dead, Break Spin).
     */
    private fun cycleTableProfile(btn: Button) {
        val profiles = calibrationManager.getProfiles()
        profileIndex = (profileIndex + 1) % profiles.size
        val nextProfile = profiles[profileIndex]

        val baseCalib = calibrationManager.applyProfile(nextProfile.id)
        val currentOvCalib = overlayCanvasView?.calibration
        val updatedCalib = if (currentOvCalib != null && currentOvCalib.tableBounds.width > 0f) {
            baseCalib.copy(
                tableBounds = currentOvCalib.tableBounds,
                ballRadius = currentOvCalib.ballRadius,
                pocketRadius = currentOvCalib.pocketRadius
            )
        } else {
            baseCalib
        }
        physicsEngine.updateCalibration(updatedCalib)
        trajectoryEngine.updateCalibration(updatedCalib)
        bankShotCalculator.updateCalibration(updatedCalib)
        shotCandidateGenerator.updateCalibration(updatedCalib)
        overlayCanvasView?.calibration = updatedCalib

        btn.text = "⚙ ${nextProfile.name.take(10)}"
        recalculateAimExtension()
        Toast.makeText(this, "Table Profile: ${nextProfile.name}", Toast.LENGTH_SHORT).show()
    }

    /**
     * Feature 7: Cycles guideline display styles (8BP Dotted, Laser Beam, Minimal Stealth).
     */
    private fun cycleGuidelineStyle(btn: Button) {
        val styles = GuidelineStyle.values()
        val nextIndex = (displaySettings.style.ordinal + 1) % styles.size
        val nextStyle = styles[nextIndex]

        displaySettings = displaySettings.copy(style = nextStyle)
        calibrationManager.saveDisplaySettings(displaySettings)
        overlayCanvasView?.displaySettings = displaySettings
        overlayCanvasView?.invalidate()

        btn.text = "👁 ${nextStyle.displayName.take(6)}"
        Toast.makeText(this, "Style: ${nextStyle.displayName}", Toast.LENGTH_SHORT).show()
    }

    /**
     * Scans the current screen frame, identifies table, balls, and extends aim.
     */
    private fun detectTableAndExtendAim(
        autoSolveAfter: Boolean = false,
        wasTableSelectionActive: Boolean = false,
        enterBounceTrainingAfter: Boolean = false
    ) {
        val ov = overlayCanvasView ?: return
        if (isDetectingTable) return
        isDetectingTable = true

        if (!autoSolveAfter) {
            isSolvedShotLocked = false
        }

        val captureRequestStartMs = System.currentTimeMillis()

        // 0. Enable unthrottled capture BEFORE hiding menu/overlay so the clean frame composited
        //    16ms after hiding the menu is never dropped by the 120ms frame throttle!
        captureManager.setUnthrottledMode(true)

        // 1. Auto-minimize the square control panel first so it never covers the pool table
        val wasMenuExpanded = isMenuExpanded
        if (isMenuExpanded) {
            closeSquareMenu()
        }

        // Temporarily hide active overlay lines, rings, and floating button while capturing a clean table frame
        val hadActiveAim = ov.isAimActive || ov.allDetectedBalls.isNotEmpty() || ov.isBounceTrainingMode
        ov.isBounceTrainingMode = false
        ov.isAimActive = false
        ov.allDetectedBalls = emptyList()
        ov.currentTrajectory = null
        ov.recommendedCandidate = null
        ov.triggerFramePulse()
        floatingPillView?.alpha = 0f

        // 2. Ensure ScreenCaptureManager matches current landscape/portrait screen dimensions
        val (realW, realH, realDensity) = getCurrentScreenMetrics()
        val resized = captureManager.ensureCaptureDimensions(realW, realH, realDensity)

        serviceScope.launch(Dispatchers.Default) {
            var procBmp: Bitmap? = null
            try {
                // Allow window manager to remove menu / selection grid / old overlay rings first
                val hideDelay = if (wasMenuExpanded || wasTableSelectionActive || resized || hadActiveAim) 115L else 60L
                delay(hideDelay)

                // Request an immediate frame and pulse 2x2 corner on overlay so SurfaceFlinger flushes a clean frame
                captureManager.requestImmediateFrame()
                ov.triggerFramePulse()
                delay(75L)

                // Query physical display metrics AND the overlay view's exact window origin on screen
                val screenState = withContext(Dispatchers.Main) {
                    val (rw, rh, rd) = getCurrentScreenMetrics()
                    val loc = IntArray(2)
                    ov.getLocationOnScreen(loc)
                    val vw = ov.width.takeIf { it > 0 } ?: rw
                    val vh = ov.height.takeIf { it > 0 } ?: rh
                    intArrayOf(rw, rh, loc[0], loc[1], vw, vh, rd)
                }
                val curRealW = screenState[0]
                val curRealH = screenState[1]
                val winLocX = screenState[2]
                val winLocY = screenState[3]
                val ovW = screenState[4]
                val ovH = screenState[5]
                val curDensity = screenState[6]

                // Wait for a fresh frame captured after we hid the overlay UI; if stalled, self-heal VirtualDisplay surface
                var surfaceRefreshed = false
                for (attempt in 0..4) {
                    val isFreshAndMatching = synchronized(bitmapLock) {
                        val b = latestBitmap
                        b != null && !b.isRecycled &&
                            ((b.width >= b.height) == (curRealW >= curRealH)) &&
                            (latestBitmapTimestampMs >= captureRequestStartMs || attempt >= 3)
                    }
                    if (isFreshAndMatching) break
                    if (attempt == 2 && !surfaceRefreshed) {
                        val hasAnyValidBmp = synchronized(bitmapLock) {
                            val b = latestBitmap
                            b != null && !b.isRecycled && ((b.width >= b.height) == (curRealW >= curRealH))
                        }
                        if (!hasAnyValidBmp) {
                            surfaceRefreshed = true
                            captureManager.refreshCaptureSurface(curRealW, curRealH, curDensity)
                            delay(100L)
                        }
                    }
                    captureManager.requestImmediateFrame()
                    ov.triggerFramePulse()
                    delay(75L)
                }

                // Restore floating button visibility immediately once frame is captured
                withContext(Dispatchers.Main) {
                    floatingPillView?.alpha = 1f
                }

                procBmp = extractNormalizedScreenBitmap(curRealW, curRealH, maxDimLimit = 1200)
                if (procBmp == null || procBmp.isRecycled) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@OverlayService,
                            "Screen capture refreshing... Tap Detect again in a moment.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }

                val bmpW = procBmp.width.toFloat().coerceAtLeast(1f)
                val bmpH = procBmp.height.toFloat().coerceAtLeast(1f)

                // Exact physical screen scaling (MediaProjection captures the full curRealW x curRealH display)
                val scaleX = curRealW.toFloat() / bmpW
                val scaleY = curRealH.toFloat() / bmpH
                val scaleAvg = (scaleX + scaleY) * 0.5f

                // Window cutout offset + user's fine-tune X/Y nudge
                val winOffsetX = winLocX.toFloat()
                val winOffsetY = winLocY.toFloat()
                val (nudgeX, nudgeY) = calibrationManager.getScreenOffset()

                // Use user-saved manual table borders if available; otherwise auto-detect
                val savedManualBounds = calibrationManager.getManualTableBoundsForScreen(ovW, ovH)
                var screenTableBounds: TableBounds
                var screenBallRadius: Float
                var screenPocketRadius: Float
                var bmpTableBounds: TableBounds
                var bmpBallRadius: Float
                var bmpPocketRadius: Float

                if (savedManualBounds != null) {
                    screenTableBounds = savedManualBounds
                    screenBallRadius = (screenTableBounds.height / 39.5f).coerceIn(12f, 36f)
                    screenPocketRadius = (screenBallRadius * 1.80f).coerceIn(22f, 72f)
                    bmpTableBounds = TableBounds(
                        left = ((screenTableBounds.left - nudgeX + winOffsetX) / scaleX).coerceIn(0f, bmpW - 1f),
                        top = ((screenTableBounds.top - nudgeY + winOffsetY) / scaleY).coerceIn(0f, bmpH - 1f),
                        right = ((screenTableBounds.right - nudgeX + winOffsetX) / scaleX).coerceIn(1f, bmpW),
                        bottom = ((screenTableBounds.bottom - nudgeY + winOffsetY) / scaleY).coerceIn(1f, bmpH)
                    )
                    bmpBallRadius = (screenBallRadius / scaleAvg).coerceIn(6f, 34f)
                    bmpPocketRadius = (screenPocketRadius / scaleAvg).coerceIn(10f, 64f)
                } else {
                    val tableRes = tableDetector.detectTable(procBmp)
                    bmpTableBounds = tableRes.tableBounds
                    bmpBallRadius = tableRes.estimatedBallRadius
                    bmpPocketRadius = tableRes.estimatedPocketRadius
                    screenTableBounds = TableBounds(
                        left = bmpTableBounds.left * scaleX - winOffsetX + nudgeX,
                        top = bmpTableBounds.top * scaleY - winOffsetY + nudgeY,
                        right = bmpTableBounds.right * scaleX - winOffsetX + nudgeX,
                        bottom = bmpTableBounds.bottom * scaleY - winOffsetY + nudgeY
                    )
                    screenBallRadius = (bmpBallRadius * scaleAvg).coerceIn(12f, 36f)
                    screenPocketRadius = (bmpPocketRadius * scaleAvg).coerceIn(22f, 72f)
                }

                var rawBalls = ballDetector.detectBalls(
                    bitmap = procBmp,
                    tableBounds = bmpTableBounds,
                    expectedRadius = bmpBallRadius,
                    pocketRadius = bmpPocketRadius
                )

                // If saved manual bounds were misaligned and yielded fewer than 2 balls, auto-detect table bounds
                if (rawBalls.size < 2 && savedManualBounds != null) {
                    val tableRes = tableDetector.detectTable(procBmp)
                    val autoBalls = ballDetector.detectBalls(
                        bitmap = procBmp,
                        tableBounds = tableRes.tableBounds,
                        expectedRadius = tableRes.estimatedBallRadius,
                        pocketRadius = tableRes.estimatedPocketRadius
                    )
                    if (autoBalls.size > rawBalls.size) {
                        rawBalls = autoBalls
                        bmpTableBounds = tableRes.tableBounds
                        bmpBallRadius = tableRes.estimatedBallRadius
                        bmpPocketRadius = tableRes.estimatedPocketRadius
                        screenTableBounds = TableBounds(
                            left = bmpTableBounds.left * scaleX - winOffsetX + nudgeX,
                            top = bmpTableBounds.top * scaleY - winOffsetY + nudgeY,
                            right = bmpTableBounds.right * scaleX - winOffsetX + nudgeX,
                            bottom = bmpTableBounds.bottom * scaleY - winOffsetY + nudgeY
                        )
                        screenBallRadius = (bmpBallRadius * scaleAvg).coerceIn(12f, 36f)
                        screenPocketRadius = (bmpPocketRadius * scaleAvg).coerceIn(22f, 72f)
                    }
                }

                // Use the measured consensus ball radius from BallDetector if available
                val detectedBmpRadius = rawBalls.firstOrNull()?.radius ?: bmpBallRadius
                screenBallRadius = (detectedBmpRadius * scaleAvg).coerceIn(12f, 36f)
                screenPocketRadius = (screenBallRadius * 1.80f).coerceIn(22f, 72f)

                val chosenCueId = (rawBalls.firstOrNull { it.isCueBall } ?: rawBalls.firstOrNull())?.id ?: -1

                // Map detected balls directly into overlay canvas coordinates (with cutout & nudge compensation)
                val balls = rawBalls.map { b ->
                    val isCue = (b.id == chosenCueId)
                    b.copy(
                        position = Point2D(
                            b.position.x * scaleX - winOffsetX + nudgeX,
                            b.position.y * scaleY - winOffsetY + nudgeY
                        ),
                        radius = screenBallRadius,
                        isCueBall = isCue
                    )
                }

                val cue = balls.firstOrNull { it.isCueBall } ?: balls.firstOrNull()
                val rawCue = rawBalls.firstOrNull { it.id == chosenCueId } ?: rawBalls.firstOrNull()

                // Compute aim direction and trajectory on background thread
                val aimRes = if (rawCue != null && rawBalls.isNotEmpty()) {
                    ballDetector.detectLiveAim(
                        bitmap = procBmp,
                        cueBall = rawCue,
                        allBalls = rawBalls,
                        tableBounds = bmpTableBounds,
                        allowNearestBallFallback = true
                    )
                } else null

                val aimAngle = aimRes?.aimAngle ?: if (cue != null) {
                    val target = balls.filter { !it.isCueBall }.minByOrNull { it.position.distanceTo(cue.position) }
                    target?.let { cue.position.angleTo(it.position) } ?: 0f
                } else 0f

                val detectedStubAngle = aimRes?.targetStubAngle

                // Update physics engine calibration with detected table geometry before predicting shot
                val updatedCalib = ov.calibration.copy(
                    tableBounds = screenTableBounds,
                    ballRadius = screenBallRadius,
                    pocketRadius = screenPocketRadius
                )
                physicsEngine.updateCalibration(updatedCalib)
                trajectoryEngine.updateCalibration(updatedCalib)
                bankShotCalculator.updateCalibration(updatedCalib)
                shotCandidateGenerator.updateCalibration(updatedCalib)

                val initialTraj = if (cue != null && screenTableBounds.width > 0f) {
                    trajectoryEngine.predictShot(
                        cueBall = cue,
                        aimDirection = Point2D.fromAngle(aimAngle),
                        shotForce = currentShotPower,
                        spin = currentSpin,
                        allBalls = balls,
                        tableBounds = screenTableBounds,
                        overrideObjectBallAngle = detectedStubAngle
                    )
                } else null

                val targetBall = if (aimRes?.targetBall != null) {
                    val targetId = aimRes.targetBall.id
                    balls.firstOrNull { it.id == targetId }
                } else {
                    val collidedId = initialTraj?.collisionPoints?.firstOrNull { !it.isCushion && (it.ball2Id ?: 0) > 0 }?.ball2Id
                    if (collidedId != null) {
                        balls.firstOrNull { it.id == collidedId }
                    } else {
                        balls.filter { !it.isCueBall }.minByOrNull { cue?.position?.distanceTo(it.position) ?: Float.MAX_VALUE }
                    }
                }

                withContext(Dispatchers.Main) {
                    ov.nudgeOffsetX = nudgeX
                    ov.nudgeOffsetY = nudgeY
                    if (cue != null && balls.isNotEmpty()) {
                        ov.calibration = updatedCalib
                        ov.allDetectedBalls = balls
                        ov.cueBall = cue
                        ov.pointedBall = targetBall

                        currentAimAngle = aimAngle
                        currentTargetStubAngle = detectedStubAngle
                        ov.aimAngleDegrees = aimAngle

                        ov.recommendedCandidate = null
                        rankedCandidates = emptyList()
                        ov.isAimActive = true
                        if (initialTraj != null) {
                            ov.currentTrajectory = initialTraj
                            ov.aimAngleDegrees = currentAimAngle
                            ov.currentSpin = currentSpin
                            ov.shotPower = currentShotPower
                            ov.invalidate()
                        } else {
                            recalculateAimExtension()
                        }

                        if (enterBounceTrainingAfter) {
                            startBounceTrainingMode()
                        } else if (autoSolveAfter && balls.size >= 2) {
                            solveBestShot(fromFreshDetection = true)
                        } else {
                            val objCount = (balls.size - 1).coerceAtLeast(0)
                            val ballName = if ((ov.pointedBall?.number ?: 0) > 0) "Ball #${ov.pointedBall?.number}" else "Target Ball"
                            Toast.makeText(
                                this@OverlayService,
                                "✓ Locked Cue + $objCount Balls ($ballName)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        Toast.makeText(
                            this@OverlayService,
                            "No 8 Ball Pool balls detected. Make sure table is visible.",
                            Toast.LENGTH_SHORT
                        ).show()
                        ov.clearAim()
                    }
                }
            } catch (t: Throwable) {
                Log.e("OverlayService", "Error during table detection", t)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@OverlayService, "Detection error, please try again", Toast.LENGTH_SHORT).show()
                }
            } finally {
                captureManager.setUnthrottledMode(false)
                isDetectingTable = false
                withContext(Dispatchers.Main) {
                    floatingPillView?.alpha = 1f
                }
                try {
                    if (procBmp != null && !procBmp.isRecycled) {
                        procBmp.recycle()
                    }
                } catch (ignored: Throwable) {}
            }
        }
    }

    /**
     * Continuous background loop: when aim is active, tracks in-game cue aim changes live.
     * Uses 1080p-class capture (so the 2px native aiming line is never blurred) and never falls
     * back to a random nearest ball if no aiming line is found on a frame.
     */
    private fun startLiveAimTrackingLoop() {
        serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                var snapBmp: Bitmap? = null
                try {
                    val ov = overlayCanvasView
                    if (ov != null && ov.isAimActive && !ov.isBounceTrainingMode && !ov.isTableSelectionMode &&
                        !isDetectingTable && !isScanning && !isSolving && !isSolvedShotLocked && !isMenuExpanded
                    ) {
                        isScanning = true
                        val cue = ov.cueBall
                        val allBalls = ov.allDetectedBalls
                        val tb = ov.calibration.tableBounds
                        val (realW, realH, _) = getCurrentScreenMetrics()

                        if (cue != null && allBalls.size >= 2 && realW > 0 && realH > 0) {
                            val (winLocX, winLocY) = withContext(Dispatchers.Main) {
                                val loc = IntArray(2)
                                ov.getLocationOnScreen(loc)
                                Pair(loc[0].toFloat(), loc[1].toFloat())
                            }
                            val (nudgeX, nudgeY) = calibrationManager.getScreenOffset()

                            snapBmp = extractNormalizedScreenBitmap(realW, realH, maxDimLimit = 1080)
                            if (snapBmp != null && !snapBmp.isRecycled) {
                                val toBmpX = snapBmp.width.toFloat() / realW.toFloat()
                                val toBmpY = snapBmp.height.toFloat() / realH.toFloat()
                                val toBmpScale = (toBmpX + toBmpY) * 0.5f

                                val scaledCue = cue.copy(
                                    position = Point2D(
                                        (cue.position.x - nudgeX + winLocX) * toBmpX,
                                        (cue.position.y - nudgeY + winLocY) * toBmpY
                                    ),
                                    radius = (cue.radius * toBmpScale).coerceAtLeast(6f)
                                )
                                val scaledBalls = allBalls.map { b ->
                                    b.copy(
                                        position = Point2D(
                                            (b.position.x - nudgeX + winLocX) * toBmpX,
                                            (b.position.y - nudgeY + winLocY) * toBmpY
                                        ),
                                        radius = (b.radius * toBmpScale).coerceAtLeast(6f)
                                    )
                                }
                                val scaledBounds = TableBounds(
                                    left = (tb.left - nudgeX + winLocX) * toBmpX,
                                    top = (tb.top - nudgeY + winLocY) * toBmpY,
                                    right = (tb.right - nudgeX + winLocX) * toBmpX,
                                    bottom = (tb.bottom - nudgeY + winLocY) * toBmpY
                                )

                                val aimRes = ballDetector.detectLiveAim(
                                    bitmap = snapBmp,
                                    cueBall = scaledCue,
                                    allBalls = scaledBalls,
                                    tableBounds = scaledBounds,
                                    allowNearestBallFallback = false
                                )
                                if (aimRes != null && !isSolvedShotLocked && !isDetectingTable && !ov.isBounceTrainingMode) {
                                    val rawDiff = abs(aimRes.aimAngle - currentAimAngle)
                                    val angleDiff = kotlin.math.min(rawDiff, 360f - rawDiff)
                                    val updatedScreenCuePos = aimRes.refinedCuePosition?.let { rPt ->
                                        Point2D(
                                            rPt.x / toBmpX - winLocX + nudgeX,
                                            rPt.y / toBmpY - winLocY + nudgeY
                                        )
                                    } ?: cue.position
                                    val cueMoved = updatedScreenCuePos.distanceTo(cue.position) > 1.2f
                                    val stubChanged = aimRes.targetStubAngle != null &&
                                        (currentTargetStubAngle == null || abs(aimRes.targetStubAngle - (currentTargetStubAngle ?: 0f)) > 0.35f)

                                    if (angleDiff > 0.15f || cueMoved || stubChanged) {
                                        currentAimAngle = aimRes.aimAngle
                                        currentTargetStubAngle = aimRes.targetStubAngle
                                        val updatedCue = if (cueMoved) cue.copy(position = updatedScreenCuePos) else cue
                                        val updatedAllBalls = if (cueMoved) {
                                            allBalls.map { if (it.id == cue.id || it.isCueBall) updatedCue else it }
                                        } else {
                                            allBalls
                                        }
                                        val matchedTarget = aimRes.targetBall?.let { tbTarget ->
                                            updatedAllBalls.firstOrNull { it.id == tbTarget.id }
                                        }
                                        val traj = trajectoryEngine.predictShot(
                                            cueBall = updatedCue,
                                            aimDirection = Point2D.fromAngle(aimRes.aimAngle),
                                            shotForce = currentShotPower,
                                            spin = currentSpin,
                                            allBalls = updatedAllBalls,
                                            tableBounds = tb,
                                            overrideObjectBallAngle = aimRes.targetStubAngle
                                        )
                                        withContext(Dispatchers.Main) {
                                            if (!isSolvedShotLocked && !isDetectingTable && !ov.isBounceTrainingMode) {
                                                if (cueMoved) {
                                                    ov.cueBall = updatedCue
                                                    ov.allDetectedBalls = updatedAllBalls
                                                }
                                                ov.aimAngleDegrees = aimRes.aimAngle
                                                if (matchedTarget != null) {
                                                    ov.pointedBall = matchedTarget
                                                }
                                                ov.currentTrajectory = traj
                                                ov.invalidate()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w("OverlayService", "Non-fatal exception in live aim loop: ${t.message}")
                } finally {
                    isScanning = false
                    try {
                        if (snapBmp != null && !snapBmp.isRecycled) {
                            snapBmp.recycle()
                        }
                    } catch (ignored: Throwable) {}
                }
                delay(140)
            }
        }
    }

    /**
     * Calculates the extended trajectory for the pointed ball, cue ball deflection, and combo paths.
     */
    private fun recalculateAimExtension() {
        val ov = overlayCanvasView ?: return
        val cue = ov.cueBall ?: return
        val tb = ov.calibration.tableBounds
        if (tb.width <= 0f) return

        val aimDir = Point2D.fromAngle(currentAimAngle)

        val traj = trajectoryEngine.predictShot(
            cueBall = cue,
            aimDirection = aimDir,
            shotForce = currentShotPower,
            spin = currentSpin,
            allBalls = ov.allDetectedBalls,
            tableBounds = tb,
            overrideObjectBallAngle = currentTargetStubAngle
        )

        ov.currentTrajectory = traj
        ov.aimAngleDegrees = currentAimAngle
        ov.currentSpin = currentSpin
        ov.shotPower = currentShotPower
        ov.invalidate()
    }

    private fun updateOverlayTouchability(passThrough: Boolean) {
        overlayLayoutParams?.let { lp ->
            if (passThrough) {
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            windowManager.updateViewLayout(overlayCanvasView, lp)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aim Elzin Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live ball trajectory predictions over 8 Ball Pool"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, OverlayService::class.java).apply {
            action = ACTION_STOP_OVERLAY
        }
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("8BP Aim Extension Active")
            .setContentText("Tap [Detect Aim] to extend target ball aim.")
            .setSmallIcon(R.drawable.app_launcher_icon_1792263508571)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Overlay", stopPending)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        captureManager.stopCapture()
        serviceScope.cancel()

        hideSpinPadWindow()
        overlayCanvasView?.let { windowManager.removeView(it) }
        floatingPillView?.let { windowManager.removeView(it) }

        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
    }
}
