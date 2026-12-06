package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.example.model.Ball
import com.example.model.BankShotRoute
import com.example.model.CalibrationData
import com.example.model.DisplaySettings
import com.example.model.GuidelineStyle
import com.example.model.Point2D
import com.example.model.ShotCandidate
import com.example.model.SpinParameters
import com.example.model.TableBounds
import com.example.model.TrajectoryResult
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * High-precision Aim Training Overlay for 8 Ball Pool.
 * Features:
 * - Silent and empty until active table & balls are detected.
 * - Multi-ball combo & carom prediction paths in neon violet.
 * - Best pot solver / recommended candidate highlight with golden reticle.
 * - Multiple guideline styles: 8BP Dotted, Neon Laser, Minimal Stealth.
 * - Smart stealth dimming on touch pass-through.
 * - Accurate ghost ball geometry with contact tangent and normal indicators.
 * - Multi-rail cushion reflections with opacity/gradient decay per rebound.
 * - Post-collision cue ball tangent deflection (90-degree rule + spin).
 */
class TransparentOverlayView(context: Context) : View(context) {

    var isAimActive: Boolean = false
    var isPassThroughMode: Boolean = false

    // Feature toggles for on/off switch controls
    var isAimGuidelinesEnabled: Boolean = true
    var isCueDeflectionEnabled: Boolean = true
    var isComboPredictionEnabled: Boolean = true
    var isBestShotSolverEnabled: Boolean = true
    var isTelemetryHUDEnabled: Boolean = true

    var calibration: CalibrationData = CalibrationData(TableBounds(0f, 0f, 0f, 0f))
    var displaySettings: DisplaySettings = DisplaySettings()
    var cueBall: Ball? = null
    var pointedBall: Ball? = null
    var allDetectedBalls: List<Ball> = emptyList()
    var currentTrajectory: TrajectoryResult? = null
    var activeBankRoutes: List<BankShotRoute> = emptyList()
    var recommendedCandidate: ShotCandidate? = null
    var aimAngleDegrees: Float = 0f
    var currentSpin: SpinParameters = SpinParameters()
    var shotPower: Float = 0.85f

    var onAimAdjusted: ((Float) -> Unit)? = null
    var onCueBallMoved: ((Point2D) -> Unit)? = null

    // Manual Table Border Selection System & X/Y Fine-Tune Nudge
    var isTableSelectionMode: Boolean = false
    var editingTableBounds: TableBounds = TableBounds(0f, 0f, 0f, 0f)
    var nudgeOffsetX: Float = 0f
    var nudgeOffsetY: Float = 0f
    var onTableBoundsConfirmed: ((TableBounds) -> Unit)? = null
    var onTableBoundsResetRequested: (() -> TableBounds)? = null
    var onTableSelectionCancelled: (() -> Unit)? = null
    var onOffsetNudged: ((Float, Float) -> Unit)? = null
    var onOffsetReset: (() -> Unit)? = null

    // Interactive Bounce & Post-Impact Line Trainer Mode
    var isBounceTrainingMode: Boolean = false
    var onBounceCalibrationUpdated: ((CalibrationData) -> Unit)? = null
    var onBounceTrainingSaved: ((CalibrationData) -> Unit)? = null
    var onBounceTrainingResetRequested: (() -> CalibrationData)? = null
    var onBounceTrainingClosed: (() -> Unit)? = null

    private enum class TableDragHandle {
        NONE,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT,
        LEFT_EDGE, RIGHT_EDGE, TOP_EDGE, BOTTOM_EDGE,
        MOVE_WHOLE_TABLE,
        BTN_SAVE, BTN_RESET, BTN_CANCEL,
        BTN_NUDGE_LEFT, BTN_NUDGE_RIGHT, BTN_NUDGE_UP, BTN_NUDGE_DOWN, BTN_NUDGE_ZERO
    }

    private enum class BounceDragHandle {
        NONE,
        PRIMARY_AIM,
        CUSHION_BOUNCE_ANGLE,
        CUSHION_RAIL_DEPTH,
        OBJECT_THROW_ANGLE,
        CUE_TANGENT_ANGLE,
        BTN_SAVE,
        BTN_RESET,
        BTN_CLOSE,
        BTN_BOUNCE_MINUS,
        BTN_BOUNCE_PLUS,
        BTN_RAIL_IN,
        BTN_RAIL_OUT,
        BTN_THROW_STEP
    }

    private var activeTableHandle: TableDragHandle = TableDragHandle.NONE
    private var activeBounceHandle: BounceDragHandle = BounceDragHandle.NONE
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private val saveBtnRect = RectF()
    private val resetBtnRect = RectF()
    private val cancelBtnRect = RectF()
    private val nudgeLeftBtnRect = RectF()
    private val nudgeRightBtnRect = RectF()
    private val nudgeUpBtnRect = RectF()
    private val nudgeDownBtnRect = RectF()
    private val nudgeZeroBtnRect = RectF()

    // Bounce trainer dynamic handle positions & button rects
    private var trainAimHandlePt: Point2D? = null
    private var trainBounceAngleHandlePt: Point2D? = null
    private var trainBounceVertexPt: Point2D? = null
    private var trainBounceIncidentStartPt: Point2D? = null
    private var trainBounceNormalVec: Point2D? = null
    private var trainObjThrowHandlePt: Point2D? = null
    private var trainCueTangentHandlePt: Point2D? = null

    private val trainSaveBtnRect = RectF()
    private val trainResetBtnRect = RectF()
    private val trainCloseBtnRect = RectF()
    private val trainBounceMinusRect = RectF()
    private val trainBouncePlusRect = RectF()
    private val trainRailInRect = RectF()
    private val trainRailOutRect = RectF()
    private val trainThrowStepRect = RectF()

    private var isDraggingCueBall: Boolean = false

    // --- Paint Definitions ---

    // Primary Cue Aim Line (Cue Ball -> Ghost Ball)
    private val cueAimGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4400E5FF.toInt() // Soft cyan glow
        strokeWidth = 12f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val cueAimCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA00E5FF.toInt()
        strokeWidth = 2.5f
        style = Paint.Style.STROKE
    }

    // 8BP Signature Dotted Guideline Dots
    private val cueDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt() // Crisp white dots
        style = Paint.Style.FILL
    }

    private val cueDotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x6600E5FF.toInt()
        style = Paint.Style.FILL
    }

    // Object Ball Aim Line (Ghost Ball / Pointed Ball -> Pocket / Rails)
    private val objAimGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFA000.toInt() // Amber glow
        strokeWidth = 14f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val objAimCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val objDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt() // Warm amber-gold dots
        style = Paint.Style.FILL
    }

    // Secondary Combo / Carom Line (Ball A -> Ball B -> Pocket)
    private val comboGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55D500F9.toInt() // Vivid neon purple glow
        strokeWidth = 12f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val comboCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE040FB.toInt() // Electric violet
        strokeWidth = 3.0f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(14f, 8f), 0f)
    }

    private val comboDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFEA80FC.toInt()
        style = Paint.Style.FILL
    }

    // Cue Ball Deflection (Tangent Path)
    private val tangentGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5500E676.toInt() // Neon emerald glow
        strokeWidth = 10f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val tangentCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFFFFF.toInt()
        strokeWidth = 2.8f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    // Ghost Ball Rendering
    private val ghostFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22FFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private val ghostRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2.6f
        style = Paint.Style.STROKE
    }

    private val ghostTangentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8800E676.toInt()
        strokeWidth = 2f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    }

    // Cushion Bounce Points
    private val cushionBounceRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFAB00.toInt()
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }

    private val cushionBounceFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFA000.toInt()
        style = Paint.Style.FILL
    }

    // Pocket Target Lock Reticle
    private val pocketAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x3300E676.toInt()
        style = Paint.Style.FILL
    }

    private val pocketRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }

    private val pocketCrosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    // Best Shot Gold Highlight
    private val goldAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFD700.toInt()
        style = Paint.Style.FILL
    }

    private val goldRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD700.toInt()
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }

    // HUD / Telemetry Card
    private val hudCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEE0D1322.toInt()
        style = Paint.Style.FILL
    }

    private val hudStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8800E676.toInt()
        strokeWidth = 1.8f
        style = Paint.Style.STROKE
    }

    private val hudPrimaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 20f
        isFakeBoldText = true
    }

    private val hudSecondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF94A3B8.toInt()
        textSize = 16f
    }

    // Arrow Paints
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFB300.toInt()
        style = Paint.Style.FILL
    }

    private val detectedBallRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD00E5FF.toInt()
        strokeWidth = 2.4f
        style = Paint.Style.STROKE
    }

    private val detectedBallGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5500E5FF.toInt()
        strokeWidth = 6f
        style = Paint.Style.STROKE
    }

    private val ballBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC0A0F1D.toInt()
        style = Paint.Style.FILL
    }

    private val ballBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 11.5f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private var framePulseBit: Boolean = false
    private val pulsePaint = Paint().apply {
        color = 0x08FFFFFF
        style = Paint.Style.FILL
    }

    /**
     * Nudges a 2-pixel corner dot to force Android SurfaceFlinger to composite and deliver
     * a fresh clean frame to MediaProjection / ImageReader even when the game screen is static.
     */
    fun triggerFramePulse() {
        framePulseBit = !framePulseBit
        postInvalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isTableSelectionMode) {
            return handleTableSelectionTouch(event)
        }
        if (isBounceTrainingMode) {
            return handleBounceTrainingTouch(event)
        }
        if (isPassThroughMode) return false
        if (!isAimActive || cueBall == null) return false

        val cue = cueBall ?: return false
        val touch = Point2D(event.x, event.y)
        val grabRadius = (calibration.ballRadius * 2.8f).coerceAtLeast(44f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDraggingCueBall = cue.position.distanceTo(touch) <= grabRadius
                if (isDraggingCueBall) {
                    onCueBallMoved?.invoke(touch)
                } else {
                    // If user taps directly on a detected object ball, snap aim toward that ball
                    val tappedBall = allDetectedBalls
                        .filter { !it.isCueBall }
                        .minByOrNull { it.position.distanceTo(touch) }
                        ?.takeIf { it.position.distanceTo(touch) <= grabRadius }
                    if (tappedBall != null) {
                        pointedBall = tappedBall
                        aimAngleDegrees = cue.position.angleTo(tappedBall.position)
                    } else {
                        aimAngleDegrees = cue.position.angleTo(touch)
                    }
                    onAimAdjusted?.invoke(aimAngleDegrees)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDraggingCueBall) {
                    onCueBallMoved?.invoke(touch)
                } else {
                    aimAngleDegrees = cue.position.angleTo(touch)
                    onAimAdjusted?.invoke(aimAngleDegrees)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingCueBall = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 2x2 corner pulse so SurfaceFlinger always flushes clean frames to VirtualDisplay
        if (framePulseBit) {
            canvas.drawRect(0f, 0f, 2f, 2f, pulsePaint)
        }

        if (isTableSelectionMode) {
            if (this.alpha != 1.0f) {
                this.alpha = 1.0f
            }
            drawTableSelectionOverlay(canvas)
            return
        }

        // Do not render anything until active table and balls are detected
        if (!isAimActive && !isBounceTrainingMode) return

        val cue = cueBall ?: return
        val traj = currentTrajectory ?: return
        val pointed = pointedBall

        // Keep overlay at full crisp user opacity (never dim during pass-through gameplay)
        val userAlpha = if (isBounceTrainingMode) 1.0f else (displaySettings.opacityPercent / 100f).coerceIn(0.35f, 1.0f)
        if (this.alpha != userAlpha) {
            this.alpha = userAlpha
        }

        val style = displaySettings.style
        val scale = displaySettings.lineWidthScale

        // 0. Draw lock rings and ball badges around ALL detected balls on the table
        drawDetectedBallsOverlay(canvas, cue, pointed)

        val tb = calibration.tableBounds
        val hasValidTableClip = tb.width > 120f && tb.height > 80f
        if (hasValidTableClip) {
            canvas.save()
            // Strict hardware clip to pool table borders so no line can ever be drawn outside the table
            canvas.clipRect(tb.left - 3f, tb.top - 3f, tb.right + 3f, tb.bottom + 3f)
        }

        // 1 & 2 & 3. Primary Aim Guidelines & Deflections
        if (isAimGuidelinesEnabled || isBounceTrainingMode) {
            val ghostPos = traj.pathTree?.ghostBallPosition
            val ghostIdx = if (ghostPos != null) {
                traj.cueBallPath.indexOfFirst { it.distanceTo(ghostPos) < 2f }.takeIf { it >= 1 } ?: 1
            } else {
                traj.cueBallPath.lastIndex
            }

            // Draw Primary Cue Ball Path (from Cue Ball up to Ghost Ball impact, or across multi-rail kicks)
            if (traj.cueBallPath.size >= 2 && ghostIdx >= 1) {
                for (i in 0 until ghostIdx) {
                    val pStart = traj.cueBallPath[i]
                    val pEnd = traj.cueBallPath[i + 1]
                    val segVec = pEnd - pStart
                    val segLen = segVec.length()
                    val segDir = if (segLen > 1e-3f) segVec / segLen else Point2D(1f, 0f)

                    // Leave the immediate exit annulus (r .. 2.5*r) around the Cue Ball free of wide cyan glow
                    // so 8 Ball Pool's native white aiming line & black borders are 100% unoccluded in MediaProjection!
                    val glowStartPt = if (i == 0 && segLen > calibration.ballRadius * 2.6f) {
                        pStart + (segDir * (calibration.ballRadius * 2.5f))
                    } else if (i == 0 && segLen > calibration.ballRadius) {
                        pStart + (segDir * calibration.ballRadius)
                    } else {
                        pStart
                    }
                    val coreStartPt = if (i == 0 && segLen > calibration.ballRadius * 1.15f) {
                        pStart + (segDir * (calibration.ballRadius * 1.15f))
                    } else {
                        pStart
                    }

                    when (style) {
                        GuidelineStyle.CLASSIC_8BP -> {
                            if ( segLen > calibration.ballRadius * 2.6f || i > 0) {
                                canvas.drawLine(glowStartPt.x, glowStartPt.y, pEnd.x, pEnd.y, cueAimGlowPaint)
                            }
                            canvas.drawLine(coreStartPt.x, coreStartPt.y, pEnd.x, pEnd.y, cueAimCorePaint)
                            drawDottedGuideline(
                                canvas = canvas,
                                start = pStart,
                                end = pEnd,
                                startOffset = if (i == 0) calibration.ballRadius * 2.4f else 8f,
                                endOffset = if (i == ghostIdx - 1 && ghostPos != null) calibration.ballRadius else 8f,
                                dotSpacing = 22f,
                                dotRadius = 3.8f * scale,
                                fillPaint = cueDotPaint,
                                glowPaint = cueDotGlowPaint
                            )
                        }
                        GuidelineStyle.NEON_LASER -> {
                            val laserGlow = Paint(cueAimGlowPaint).apply { strokeWidth = 14f * scale }
                            val laserCore = Paint(cueAimCorePaint).apply { strokeWidth = 3.5f * scale }
                            if (segLen > calibration.ballRadius * 2.6f || i > 0) {
                                canvas.drawLine(glowStartPt.x, glowStartPt.y, pEnd.x, pEnd.y, laserGlow)
                            }
                            canvas.drawLine(coreStartPt.x, coreStartPt.y, pEnd.x, pEnd.y, laserCore)
                        }
                        GuidelineStyle.MINIMAL_STEALTH -> {
                            val minCore = Paint(cueAimCorePaint).apply {
                                strokeWidth = 2.2f * scale
                                color = 0xDDFFFFFF.toInt()
                            }
                            canvas.drawLine(coreStartPt.x, coreStartPt.y, pEnd.x, pEnd.y, minCore)
                        }
                    }

                    // Draw cushion bounce marker on intermediate kick rails
                    if (i < ghostIdx - 1 || (ghostPos == null && i < traj.cueBallPath.size - 2)) {
                        canvas.drawCircle(pEnd.x, pEnd.y, calibration.ballRadius * 0.75f, cushionBounceFillPaint)
                        canvas.drawCircle(pEnd.x, pEnd.y, calibration.ballRadius * 0.75f, cushionBounceRingPaint)
                    }
                }

                // Draw Ghost Ball at ball-to-ball impact position with normal/tangent geometry
                if (ghostPos != null) {
                    val targetPos = traj.objectBallPath.firstOrNull() ?: pointed?.position
                    drawGhostBall(canvas, ghostPos, targetPos, scale)
                }

                // 2. Post-Collision Cue Ball Deflection (Tangent Line & Rebounds after hitting object ball)
                if ((isCueDeflectionEnabled || isBounceTrainingMode) && ghostPos != null && traj.cueBallPath.size > ghostIdx + 1) {
                    drawMultiSegmentPath(
                        canvas = canvas,
                        points = traj.cueBallPath.subList(ghostIdx, traj.cueBallPath.size),
                        glowPaint = tangentGlowPaint,
                        corePaint = tangentCorePaint,
                        dotPaint = null,
                        scale = scale
                    )
                }
            }

            // 3. Draw Pointed Object Ball Trajectory (All Multi-Rail Segments)
            if (traj.objectBallPath.size >= 2) {
                drawObjectBallTrajectory(canvas, traj.objectBallPath, style, scale)

                // Target Pocket Lock Indicator if aimed into a pocket
                if (traj.pocketedBallId != null) {
                    val pocketCenter = traj.objectBallPath.last()
                    drawPocketLockReticle(canvas, pocketCenter, traj.targetPocket?.displayName ?: "Pocket")
                }
            }
        }

        // 4. Feature 5: Draw Secondary Combo & Carom Trajectories
        if (isComboPredictionEnabled && traj.secondaryPaths.isNotEmpty()) {
            drawSecondaryTrajectories(canvas, traj.secondaryPaths, scale)
        }

        // 5. Feature 2: Best Shot Recommender Highlight
        if (isBestShotSolverEnabled && !isBounceTrainingMode) {
            recommendedCandidate?.let { cand ->
                drawBestShotRecommendation(canvas, cand)
            }
        }

        if (hasValidTableClip) {
            canvas.restore()
        }

        // 6. Interactive Bounce & Line Trainer Handles + Top Control Bar (when active)
        if (isBounceTrainingMode) {
            drawBounceTrainingOverlay(canvas, cue, traj)
            return
        }

        // 7. Floating Aim Telemetry HUD
        if (isTelemetryHUDEnabled) {
            drawAimTelemetryHUD(canvas, traj, pointed)
        }
    }

    /**
     * Draws exact 1:1 circumference lock rings around all detected balls on the pool table.
     */
    private fun drawDetectedBallsOverlay(canvas: Canvas, cue: Ball, pointed: Ball?) {
        for (ball in allDetectedBalls) {
            val bx = ball.position.x
            val by = ball.position.y
            val br = ball.radius.coerceIn(11f, 34f)
            // Inset stroke center by 0.5px so the 2.5px ring wraps the ball rim tightly without floating outside
            val ringR = (br - 0.5f).coerceAtLeast(10f)

            when {
                ball.isCueBall || ball.id == cue.id -> {
                    val cueGlow = Paint(cueAimGlowPaint).apply { strokeWidth = 5f }
                    val cueRing = Paint(cueAimCorePaint).apply {
                        color = 0xFF00E5FF.toInt()
                        strokeWidth = 2.5f
                    }
                    canvas.drawCircle(bx, by, ringR, cueGlow)
                    canvas.drawCircle(bx, by, ringR, cueRing)

                    val tagRect = RectF(bx - 18f, by - br - 19f, bx + 18f, by - br - 3f)
                    canvas.drawRoundRect(tagRect, 6f, 6f, ballBadgeBgPaint)
                    canvas.drawRoundRect(tagRect, 6f, 6f, detectedBallRingPaint)
                    canvas.drawText("CUE", bx, by - br - 7f, ballBadgeTextPaint)
                }
                pointed != null && ball.id == pointed.id -> {
                    val targetRing = Paint(pocketRingPaint).apply { strokeWidth = 2.6f }
                    val targetGlow = Paint(pocketAuraPaint).apply { strokeWidth = 5.5f }
                    canvas.drawCircle(bx, by, ringR, targetGlow)
                    canvas.drawCircle(bx, by, ringR, targetRing)
                    val label = if (ball.number > 0) "#${ball.number}" else "TGT"
                    val tagRect = RectF(bx - 16f, by - br - 19f, bx + 16f, by - br - 3f)
                    canvas.drawRoundRect(tagRect, 6f, 6f, ballBadgeBgPaint)
                    canvas.drawRoundRect(tagRect, 6f, 6f, pocketRingPaint)
                    canvas.drawText(label, bx, by - br - 7f, ballBadgeTextPaint)
                }
                else -> {
                    val ringColor = if (ball.number == 8) 0xFFFFD54F.toInt() else 0xDD00E5FF.toInt()
                    detectedBallGlowPaint.color = (ringColor and 0x00FFFFFF) or 0x38000000
                    detectedBallGlowPaint.strokeWidth = 4.5f
                    detectedBallRingPaint.color = ringColor
                    detectedBallRingPaint.strokeWidth = 2.3f
                    canvas.drawCircle(bx, by, ringR, detectedBallGlowPaint)
                    canvas.drawCircle(bx, by, ringR, detectedBallRingPaint)
                }
            }
        }
    }

    /**
     * Draws evenly spaced circular guidance dots along a vector, matching 8BP native styling.
     */
    private fun drawDottedGuideline(
        canvas: Canvas,
        start: Point2D,
        end: Point2D,
        startOffset: Float,
        endOffset: Float,
        dotSpacing: Float,
        dotRadius: Float,
        fillPaint: Paint,
        glowPaint: Paint? = null
    ) {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)

        val usableDist = dist - startOffset - endOffset
        if (usableDist <= 0f) return

        val dirX = dx / dist
        val dirY = dy / dist

        var currD = startOffset + dotSpacing
        while (currD < dist - endOffset) {
            val px = start.x + dirX * currD
            val py = start.y + dirY * currD

            glowPaint?.let {
                canvas.drawCircle(px, py, dotRadius * 1.8f, it)
            }
            canvas.drawCircle(px, py, dotRadius, fillPaint)

            currD += dotSpacing
        }
    }

    /**
     * Draws the Ghost Ball outline, center pip, and contact tangent geometry.
     */
    private fun drawGhostBall(canvas: Canvas, ghostCenter: Point2D, targetCenter: Point2D?, scale: Float) {
        val r = calibration.ballRadius * scale

        // Outer white dashed ring and subtle inner fill
        canvas.drawCircle(ghostCenter.x, ghostCenter.y, r, ghostFillPaint)
        canvas.drawCircle(ghostCenter.x, ghostCenter.y, r, ghostRingPaint)
        canvas.drawCircle(ghostCenter.x, ghostCenter.y, 2.5f * scale, cueDotPaint)

        if (targetCenter != null) {
            val toTarget = (targetCenter - ghostCenter).normalize()
            val tangent = Point2D(-toTarget.y, toTarget.x)

            // Contact tangent line (90-degree plane)
            val tanLen = r * 1.7f
            val t1 = ghostCenter + tangent * tanLen
            val t2 = ghostCenter - tangent * tanLen
            canvas.drawLine(t1.x, t1.y, t2.x, t2.y, ghostTangentPaint)

            // Contact point on target ball
            val contactPt = ghostCenter + toTarget * r
            canvas.drawCircle(contactPt.x, contactPt.y, 3.5f * scale, objDotPaint)
        }
    }

    /**
     * Renders multi-rail object ball path, keeping the immediate exit annulus (r .. 2.5*r)
     * free of thick amber glow so 8 Ball Pool's native white post-impact stub remains unoccluded.
     */
    private fun drawObjectBallTrajectory(
        canvas: Canvas,
        path: List<Point2D>,
        style: GuidelineStyle,
        scale: Float
    ) {
        if (path.size < 2) return

        for (i in 0 until path.size - 1) {
            val pStart = path[i]
            val pEnd = path[i + 1]
            val segVec = pEnd - pStart
            val segLen = segVec.length()
            val segDir = if (segLen > 1e-3f) segVec / segLen else Point2D(1f, 0f)

            val glowStartPt = if (i == 0 && segLen > calibration.ballRadius * 2.6f) {
                pStart + (segDir * (calibration.ballRadius * 2.5f))
            } else if (i == 0 && segLen > calibration.ballRadius) {
                pStart + (segDir * calibration.ballRadius)
            } else {
                pStart
            }
            val coreStartPt = if (i == 0 && segLen > calibration.ballRadius * 1.15f) {
                pStart + (segDir * (calibration.ballRadius * 1.15f))
            } else {
                pStart
            }

            val alphaMultiplier = when (i) {
                0 -> 1.0f
                1 -> 0.70f
                2 -> 0.45f
                else -> 0.25f
            }

            val glow = Paint(objAimGlowPaint).apply {
                alpha = (102 * alphaMultiplier).toInt()
                strokeWidth = ((14f - i * 2.5f) * scale).coerceAtLeast(4f)
            }
            val core = Paint(objAimCorePaint).apply {
                alpha = (255 * alphaMultiplier).toInt()
                strokeWidth = ((3.5f - i * 0.6f) * scale).coerceAtLeast(1.5f)
                if (i > 0) {
                    pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
                }
            }

            if (segLen > calibration.ballRadius * 2.6f || i > 0) {
                canvas.drawLine(glowStartPt.x, glowStartPt.y, pEnd.x, pEnd.y, glow)
            }
            canvas.drawLine(coreStartPt.x, coreStartPt.y, pEnd.x, pEnd.y, core)

            if (i == 0 && style == GuidelineStyle.CLASSIC_8BP) {
                drawDottedGuideline(
                    canvas = canvas,
                    start = pStart,
                    end = pEnd,
                    startOffset = calibration.ballRadius * 2.4f,
                    endOffset = 18f,
                    dotSpacing = 20f,
                    dotRadius = 3.6f * scale,
                    fillPaint = objDotPaint,
                    glowPaint = null
                )
            }

            // Cushion rebound marker
            if (i < path.size - 2) {
                canvas.drawCircle(pEnd.x, pEnd.y, calibration.ballRadius * 0.75f, cushionBounceFillPaint)
                canvas.drawCircle(pEnd.x, pEnd.y, calibration.ballRadius * 0.75f, cushionBounceRingPaint)
                canvas.drawCircle(pEnd.x, pEnd.y, 3f * scale, objDotPaint)
            }

            // Directional arrow chevron at endpoint
            if (i == path.size - 2) {
                drawArrowHead(canvas, pStart, pEnd, alphaMultiplier, arrowFillPaint)
            }
        }
    }

    /**
     * Feature 5: Renders secondary combo & carom paths in electric violet.
     */
    private fun drawSecondaryTrajectories(canvas: Canvas, secondaryPaths: List<List<Point2D>>, scale: Float) {
        for (secPath in secondaryPaths) {
            if (secPath.size < 2) continue

            for (i in 0 until secPath.size - 1) {
                val p1 = secPath[i]
                val p2 = secPath[i + 1]

                val alphaMult = (1.0f - i * 0.25f).coerceIn(0.35f, 1.0f)
                val glow = Paint(comboGlowPaint).apply {
                    alpha = (85 * alphaMult).toInt()
                    strokeWidth = 12f * scale
                }
                val core = Paint(comboCorePaint).apply {
                    alpha = (255 * alphaMult).toInt()
                    strokeWidth = 3f * scale
                }

                canvas.drawLine(p1.x, p1.y, p2.x, p2.y, glow)
                canvas.drawLine(p1.x, p1.y, p2.x, p2.y, core)

                drawDottedGuideline(
                    canvas = canvas,
                    start = p1,
                    end = p2,
                    startOffset = calibration.ballRadius,
                    endOffset = 12f,
                    dotSpacing = 20f,
                    dotRadius = 3.2f * scale,
                    fillPaint = comboDotPaint
                )

                if (i == secPath.size - 2) {
                    drawArrowHead(canvas, p1, p2, alphaMult, comboDotPaint)
                }
            }
        }
    }

    /**
     * Feature 2: Highlights the Best Shot candidate with a golden aura, target ring, and BEST badge.
     */
    private fun drawBestShotRecommendation(canvas: Canvas, cand: ShotCandidate) {
        val targetBall = allDetectedBalls.firstOrNull { it.id == cand.targetBallId }
        if (targetBall != null) {
            val bx = targetBall.position.x
            val by = targetBall.position.y
            val r = targetBall.radius.coerceIn(11f, 34f)
            canvas.drawCircle(bx, by, r * 1.45f, goldAuraPaint)
            canvas.drawCircle(bx, by, r * 1.16f, goldRingPaint)

            val badgeRect = RectF(bx - 28f, by + r + 4f, bx + 28f, by + r + 20f)
            canvas.drawRoundRect(badgeRect, 6f, 6f, ballBadgeBgPaint)
            canvas.drawRoundRect(badgeRect, 6f, 6f, goldRingPaint)
            canvas.drawText("★ BEST", bx, by + r + 16f, ballBadgeTextPaint)
        }
    }

    /**
     * Renders multi-segment cue ball deflection with rail rebounds.
     */
    private fun drawMultiSegmentPath(
        canvas: Canvas,
        points: List<Point2D>,
        glowPaint: Paint,
        corePaint: Paint,
        dotPaint: Paint?,
        scale: Float
    ) {
        if (points.size < 2) return

        for (i in 0 until points.size - 1) {
            val pStart = points[i]
            val pEnd = points[i + 1]

            val alphaMultiplier = when (i) {
                0 -> 1.0f
                1 -> 0.65f
                else -> 0.35f
            }

            val glow = Paint(glowPaint).apply {
                alpha = (85 * alphaMultiplier).toInt()
                strokeWidth = (10f * scale)
            }
            val core = Paint(corePaint).apply {
                alpha = (238 * alphaMultiplier).toInt()
                strokeWidth = (2.8f * scale)
                if (i > 0) pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
            }

            canvas.drawLine(pStart.x, pStart.y, pEnd.x, pEnd.y, glow)
            canvas.drawLine(pStart.x, pStart.y, pEnd.x, pEnd.y, core)

            if (i == 0 && dotPaint != null) {
                drawDottedGuideline(
                    canvas = canvas,
                    start = pStart,
                    end = pEnd,
                    startOffset = 8f,
                    endOffset = 8f,
                    dotSpacing = 20f,
                    dotRadius = 3f * scale,
                    fillPaint = dotPaint
                )
            }
        }
    }

    /**
     * Draws an illuminated target lock reticle around the destination pocket.
     */
    private fun drawPocketLockReticle(canvas: Canvas, center: Point2D, pocketName: String) {
        val r = calibration.pocketRadius

        // Outer aura & target ring
        canvas.drawCircle(center.x, center.y, r * 1.35f, pocketAuraPaint)
        canvas.drawCircle(center.x, center.y, r, pocketRingPaint)

        // Target Crosshairs
        val chLen = r * 0.45f
        canvas.drawLine(center.x - chLen, center.y, center.x + chLen, center.y, pocketCrosshairPaint)
        canvas.drawLine(center.x, center.y - chLen, center.x, center.y + chLen, pocketCrosshairPaint)
    }

    /**
     * Draws a directional chevron arrowhead at the endpoint.
     */
    private fun drawArrowHead(canvas: Canvas, from: Point2D, to: Point2D, alphaMult: Float, paint: Paint = arrowFillPaint) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val angle = atan2(dy.toDouble(), dx.toDouble())

        val arrowLen = 28f
        val arrowAngle = Math.toRadians(26.0)

        val x1 = to.x - arrowLen * cos(angle - arrowAngle).toFloat()
        val y1 = to.y - arrowLen * sin(angle - arrowAngle).toFloat()

        val x2 = to.x - arrowLen * cos(angle + arrowAngle).toFloat()
        val y2 = to.y - arrowLen * sin(angle + arrowAngle).toFloat()

        val bx = to.x - (arrowLen * 0.4f) * cos(angle).toFloat()
        val by = to.y - (arrowLen * 0.4f) * sin(angle).toFloat()

        val path = Path().apply {
            moveTo(to.x, to.y)
            lineTo(x1, y1)
            lineTo(bx, by)
            lineTo(x2, y2)
            close()
        }

        val fill = Paint(paint).apply { alpha = (255 * alphaMult).toInt() }
        canvas.drawPath(path, fill)
    }

    /**
     * Draws the floating HUD telemetry chip at the top of the table.
     */
    private fun drawAimTelemetryHUD(canvas: Canvas, traj: TrajectoryResult, pointed: Ball?) {
        val tb = calibration.tableBounds
        if (tb.width <= 200f) return

        val cardW = 380f
        val cardH = 58f
        val maxX = (width - cardW - 16f).coerceAtLeast(16f)
        val maxY = (height - cardH - 16f).coerceAtLeast(16f)
        val cardX = (tb.centerX - cardW / 2f).coerceIn(16f, maxX)
        val cardY = (tb.top - cardH - 12f).coerceIn(16f, maxY)

        val cardRect = RectF(cardX, cardY, cardX + cardW, cardY + cardH)
        canvas.drawRoundRect(cardRect, 14f, 14f, hudCardPaint)
        canvas.drawRoundRect(cardRect, 14f, 14f, hudStrokePaint)

        val cand = recommendedCandidate
        if (cand != null) {
            canvas.drawText("⭐ BEST SHOT: ${cand.type.label} (${cand.predictedSuccessRate.toInt()}% Prob)", cardX + 16f, cardY + 26f, hudPrimaryTextPaint)
            canvas.drawText(cand.description, cardX + 16f, cardY + 48f, hudSecondaryTextPaint)
            return
        }

        val isCombo = traj.secondaryPaths.isNotEmpty()
        val ballName = if (pointed != null && pointed.number > 0) "Ball #${pointed.number}" else "Target Ball"
        val cutAngle = traj.cutAngleDegrees.toInt()
        val bounces = (traj.objectBallPath.size - 2).coerceAtLeast(0)
        val shotType = when {
            isCombo -> "Combo / Carom"
            traj.pocketedBallId != null && bounces == 0 -> "Direct Pot"
            traj.pocketedBallId != null && bounces == 1 -> "1-Rail Bank Pot"
            traj.pocketedBallId != null && bounces >= 2 -> "$bounces-Rail Bank Pot"
            bounces == 1 -> "1-Rail Cushion"
            bounces >= 2 -> "$bounces-Rail Cushion"
            else -> "Straight Aim"
        }

        val spinStr = when {
            currentSpin.topSpin > 0.3f -> "Top ⬆"
            currentSpin.topSpin < -0.3f -> "Draw ⬇"
            currentSpin.sideSpin < -0.3f -> "Left ⬅"
            currentSpin.sideSpin > 0.3f -> "Right ➡"
            else -> "Center"
        }

        // Primary line
        canvas.drawText("$ballName  •  Cut: $cutAngle°  •  $spinStr", cardX + 16f, cardY + 26f, hudPrimaryTextPaint)

        // Secondary line
        val pocketLabel = traj.targetPocket?.displayName?.let { " → $it" } ?: ""
        canvas.drawText("$shotType$pocketLabel  •  ${displaySettings.style.displayName}", cardX + 16f, cardY + 48f, hudSecondaryTextPaint)
    }

    private fun handleTableSelectionTouch(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val tb = editingTableBounds
        val cornerHitRadius = 64f
        val edgeHitThreshold = 46f

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = x
                lastTouchY = y
                activeTableHandle = when {
                    saveBtnRect.contains(x, y) -> TableDragHandle.BTN_SAVE
                    resetBtnRect.contains(x, y) -> TableDragHandle.BTN_RESET
                    cancelBtnRect.contains(x, y) -> TableDragHandle.BTN_CANCEL
                    nudgeLeftBtnRect.contains(x, y) -> TableDragHandle.BTN_NUDGE_LEFT
                    nudgeRightBtnRect.contains(x, y) -> TableDragHandle.BTN_NUDGE_RIGHT
                    nudgeUpBtnRect.contains(x, y) -> TableDragHandle.BTN_NUDGE_UP
                    nudgeDownBtnRect.contains(x, y) -> TableDragHandle.BTN_NUDGE_DOWN
                    nudgeZeroBtnRect.contains(x, y) -> TableDragHandle.BTN_NUDGE_ZERO
                    Point2D(tb.left, tb.top).distanceTo(Point2D(x, y)) <= cornerHitRadius -> TableDragHandle.TOP_LEFT
                    Point2D(tb.right, tb.top).distanceTo(Point2D(x, y)) <= cornerHitRadius -> TableDragHandle.TOP_RIGHT
                    Point2D(tb.left, tb.bottom).distanceTo(Point2D(x, y)) <= cornerHitRadius -> TableDragHandle.BOTTOM_LEFT
                    Point2D(tb.right, tb.bottom).distanceTo(Point2D(x, y)) <= cornerHitRadius -> TableDragHandle.BOTTOM_RIGHT
                    kotlin.math.abs(x - tb.left) <= edgeHitThreshold && y in tb.top..tb.bottom -> TableDragHandle.LEFT_EDGE
                    kotlin.math.abs(x - tb.right) <= edgeHitThreshold && y in tb.top..tb.bottom -> TableDragHandle.RIGHT_EDGE
                    kotlin.math.abs(y - tb.top) <= edgeHitThreshold && x in tb.left..tb.right -> TableDragHandle.TOP_EDGE
                    kotlin.math.abs(y - tb.bottom) <= edgeHitThreshold && x in tb.left..tb.right -> TableDragHandle.BOTTOM_EDGE
                    x in tb.left..tb.right && y in tb.top..tb.bottom -> TableDragHandle.MOVE_WHOLE_TABLE
                    else -> TableDragHandle.NONE
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                lastTouchX = x
                lastTouchY = y

                val minW = 240f
                val minH = 130f
                val maxW = width.toFloat().coerceAtLeast(600f)
                val maxH = height.toFloat().coerceAtLeast(400f)

                var l = tb.left
                var t = tb.top
                var r = tb.right
                var b = tb.bottom

                when (activeTableHandle) {
                    TableDragHandle.TOP_LEFT -> {
                        l = (l + dx).coerceIn(10f, r - minW)
                        t = (t + dy).coerceIn(10f, b - minH)
                    }
                    TableDragHandle.TOP_RIGHT -> {
                        r = (r + dx).coerceIn(l + minW, maxW - 10f)
                        t = (t + dy).coerceIn(10f, b - minH)
                    }
                    TableDragHandle.BOTTOM_LEFT -> {
                        l = (l + dx).coerceIn(10f, r - minW)
                        b = (b + dy).coerceIn(t + minH, maxH - 10f)
                    }
                    TableDragHandle.BOTTOM_RIGHT -> {
                        r = (r + dx).coerceIn(l + minW, maxW - 10f)
                        b = (b + dy).coerceIn(t + minH, maxH - 10f)
                    }
                    TableDragHandle.LEFT_EDGE -> {
                        l = (l + dx).coerceIn(10f, r - minW)
                    }
                    TableDragHandle.RIGHT_EDGE -> {
                        r = (r + dx).coerceIn(l + minW, maxW - 10f)
                    }
                    TableDragHandle.TOP_EDGE -> {
                        t = (t + dy).coerceIn(10f, b - minH)
                    }
                    TableDragHandle.BOTTOM_EDGE -> {
                        b = (b + dy).coerceIn(t + minH, maxH - 10f)
                    }
                    TableDragHandle.MOVE_WHOLE_TABLE -> {
                        val w = r - l
                        val h = b - t
                        val newL = (l + dx).coerceIn(10f, (maxW - w - 10f).coerceAtLeast(10f))
                        val newT = (t + dy).coerceIn(10f, (maxH - h - 10f).coerceAtLeast(10f))
                        l = newL
                        t = newT
                        r = newL + w
                        b = newT + h
                    }
                    else -> {}
                }

                editingTableBounds = TableBounds(l, t, r, b)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (activeTableHandle) {
                    TableDragHandle.BTN_SAVE -> {
                        if (saveBtnRect.contains(x, y)) {
                            onTableBoundsConfirmed?.invoke(editingTableBounds)
                        }
                    }
                    TableDragHandle.BTN_RESET -> {
                        if (resetBtnRect.contains(x, y)) {
                            onTableBoundsResetRequested?.invoke()?.let {
                                editingTableBounds = it
                            }
                        }
                    }
                    TableDragHandle.BTN_CANCEL -> {
                        if (cancelBtnRect.contains(x, y)) {
                            onTableSelectionCancelled?.invoke()
                        }
                    }
                    TableDragHandle.BTN_NUDGE_LEFT -> {
                        if (nudgeLeftBtnRect.contains(x, y)) {
                            onOffsetNudged?.invoke(-4f, 0f)
                        }
                    }
                    TableDragHandle.BTN_NUDGE_RIGHT -> {
                        if (nudgeRightBtnRect.contains(x, y)) {
                            onOffsetNudged?.invoke(4f, 0f)
                        }
                    }
                    TableDragHandle.BTN_NUDGE_UP -> {
                        if (nudgeUpBtnRect.contains(x, y)) {
                            onOffsetNudged?.invoke(0f, -4f)
                        }
                    }
                    TableDragHandle.BTN_NUDGE_DOWN -> {
                        if (nudgeDownBtnRect.contains(x, y)) {
                            onOffsetNudged?.invoke(0f, 4f)
                        }
                    }
                    TableDragHandle.BTN_NUDGE_ZERO -> {
                        if (nudgeZeroBtnRect.contains(x, y)) {
                            onOffsetReset?.invoke()
                        }
                    }
                    else -> {}
                }
                activeTableHandle = TableDragHandle.NONE
                invalidate()
                return true
            }
        }
        return true
    }

    private fun drawTableSelectionOverlay(canvas: Canvas) {
        val tb = editingTableBounds
        if (tb.width <= 50f || tb.height <= 50f) return

        val w = width.toFloat()
        val h = height.toFloat()

        // 1. Dimmed surround outside the inner table bounds
        val dimPaint = Paint().apply {
            color = 0x88060B16.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, w, tb.top, dimPaint)
        canvas.drawRect(0f, tb.bottom, w, h, dimPaint)
        canvas.drawRect(0f, tb.top, tb.left, tb.bottom, dimPaint)
        canvas.drawRect(tb.right, tb.top, w, tb.bottom, dimPaint)

        // 2. Inner Cushion Border Glow & Frame
        val borderGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x6600E676.toInt()
            strokeWidth = 10f
            style = Paint.Style.STROKE
        }
        val borderCore = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00E676.toInt()
            strokeWidth = 3.2f
            style = Paint.Style.STROKE
        }
        val rect = RectF(tb.left, tb.top, tb.right, tb.bottom)
        canvas.drawRect(rect, borderGlow)
        canvas.drawRect(rect, borderCore)

        // 3. Alignment Grid Lines (Center X, Center Y, and Head String 1/4 Line)
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x5500E5FF.toInt()
            strokeWidth = 1.8f
            style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        }
        canvas.drawLine(tb.centerX, tb.top, tb.centerX, tb.bottom, gridPaint)
        canvas.drawLine(tb.left, tb.centerY, tb.right, tb.centerY, gridPaint)
        val headStringX = tb.left + tb.width * 0.25f
        canvas.drawLine(headStringX, tb.top, headStringX, tb.bottom, gridPaint)

        // 4. 6 Pocket Rings (4 Corners + 2 Middle Pockets)
        val estPocketR = (tb.height / 35f * 1.75f).coerceIn(18f, 64f)
        val pockets = listOf(
            Point2D(tb.left, tb.top),
            Point2D(tb.centerX, tb.top),
            Point2D(tb.right, tb.top),
            Point2D(tb.left, tb.bottom),
            Point2D(tb.centerX, tb.bottom),
            Point2D(tb.right, tb.bottom)
        )
        for (p in pockets) {
            canvas.drawCircle(p.x, p.y, estPocketR, pocketAuraPaint)
            canvas.drawCircle(p.x, p.y, estPocketR, pocketRingPaint)
        }

        // 5. Corner & Edge Drag Handles
        val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00E5FF.toInt()
            style = Paint.Style.FILL
        }
        val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            strokeWidth = 3f
            style = Paint.Style.STROKE
        }
        val corners = listOf(
            Point2D(tb.left, tb.top),
            Point2D(tb.right, tb.top),
            Point2D(tb.left, tb.bottom),
            Point2D(tb.right, tb.bottom)
        )
        for (c in corners) {
            canvas.drawCircle(c.x, c.y, 16f, handleFill)
            canvas.drawCircle(c.x, c.y, 16f, handleStroke)
        }

        val edgeMidpoints = listOf(
            Point2D(tb.left, tb.centerY),
            Point2D(tb.right, tb.centerY),
            Point2D(tb.centerX, tb.top),
            Point2D(tb.centerX, tb.bottom)
        )
        for (m in edgeMidpoints) {
            canvas.drawCircle(m.x, m.y, 11f, handleFill)
            canvas.drawCircle(m.x, m.y, 11f, handleStroke)
        }

        // If balls are already detected, draw their lock rings so the user can visually verify alignment
        val curCue = cueBall
        if (curCue != null && allDetectedBalls.isNotEmpty()) {
            drawDetectedBallsOverlay(canvas, curCue, pointedBall)
        }

        // 6. Top Interactive Control Bar: [ ✓ SAVE & DETECT ] [ ↺ RESET ] [ ✕ CANCEL ] + X/Y Nudge Row
        val barW = 580f.coerceAtMost(w - 32f)
        val barH = 128f
        val barX = (tb.centerX - barW / 2f).coerceIn(16f, (w - barW - 16f).coerceAtLeast(16f))
        val barY = if (tb.top > barH + 20f) tb.top - barH - 10f else (tb.top + 14f)

        val barRect = RectF(barX, barY, barX + barW, barY + barH)
        canvas.drawRoundRect(barRect, 16f, 16f, hudCardPaint)
        canvas.drawRoundRect(barRect, 16f, 16f, hudStrokePaint)

        val titlePaint = Paint(hudSecondaryTextPaint).apply {
            color = 0xFFE2E8F0.toInt()
            textSize = 14f
            textAlign = Paint.Align.CENTER
        }
        val oxInt = nudgeOffsetX.toInt()
        val oyInt = nudgeOffsetY.toInt()
        val oxStr = if (oxInt >= 0) "+$oxInt" else "$oxInt"
        val oyStr = if (oyInt >= 0) "+$oyInt" else "$oyInt"
        canvas.drawText(
            "📐 Fit inner table cushions & 6 pockets  •  Ring Offset: X $oxStr, Y $oyStr px",
            barRect.centerX(),
            barY + 22f,
            titlePaint
        )

        val btnY = barY + 30f
        val btnH = 40f
        val pad = 10f
        val saveW = (barW - pad * 4) * 0.48f
        val resetW = (barW - pad * 4) * 0.26f
        val cancelW = (barW - pad * 4) * 0.26f

        saveBtnRect.set(barX + pad, btnY, barX + pad + saveW, btnY + btnH)
        resetBtnRect.set(saveBtnRect.right + pad, btnY, saveBtnRect.right + pad + resetW, btnY + btnH)
        cancelBtnRect.set(resetBtnRect.right + pad, btnY, resetBtnRect.right + pad + cancelW, btnY + btnH)

        val savePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00C853.toInt()
            style = Paint.Style.FILL
        }
        val resetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF334155.toInt()
            style = Paint.Style.FILL
        }
        val cancelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFDC2626.toInt()
            style = Paint.Style.FILL
        }
        val nudgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1E293B.toInt()
            style = Paint.Style.FILL
        }
        val nudgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00E5FF.toInt()
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 14f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        canvas.drawRoundRect(saveBtnRect, 10f, 10f, savePaint)
        canvas.drawText("✓ SAVE & DETECT", saveBtnRect.centerX(), saveBtnRect.centerY() + 5f, btnTextPaint)

        canvas.drawRoundRect(resetBtnRect, 10f, 10f, resetPaint)
        canvas.drawText("↺ RESET", resetBtnRect.centerX(), resetBtnRect.centerY() + 5f, btnTextPaint)

        canvas.drawRoundRect(cancelBtnRect, 10f, 10f, cancelPaint)
        canvas.drawText("✕ CANCEL", cancelBtnRect.centerX(), cancelBtnRect.centerY() + 5f, btnTextPaint)

        // Row 2: Fine-Tune Ball Ring Nudge Buttons [ ← X ] [ X → ] [ ↑ Y ] [ Y ↓ ] [ 0,0 ]
        val nudgeY = btnY + btnH + 8f
        val nudgeH = 38f
        val nudgeW = (barW - pad * 6) / 5f

        nudgeLeftBtnRect.set(barX + pad, nudgeY, barX + pad + nudgeW, nudgeY + nudgeH)
        nudgeRightBtnRect.set(nudgeLeftBtnRect.right + pad, nudgeY, nudgeLeftBtnRect.right + pad + nudgeW, nudgeY + nudgeH)
        nudgeUpBtnRect.set(nudgeRightBtnRect.right + pad, nudgeY, nudgeRightBtnRect.right + pad + nudgeW, nudgeY + nudgeH)
        nudgeDownBtnRect.set(nudgeUpBtnRect.right + pad, nudgeY, nudgeUpBtnRect.right + pad + nudgeW, nudgeY + nudgeH)
        nudgeZeroBtnRect.set(nudgeDownBtnRect.right + pad, nudgeY, nudgeDownBtnRect.right + pad + nudgeW, nudgeY + nudgeH)

        val nudgeItems = listOf(
            Pair(nudgeLeftBtnRect, "◀ X -4"),
            Pair(nudgeRightBtnRect, "X +4 ▶"),
            Pair(nudgeUpBtnRect, "▲ Y -4"),
            Pair(nudgeDownBtnRect, "Y +4 ▼"),
            Pair(nudgeZeroBtnRect, "🎯 0,0")
        )
        for ((rBtn, label) in nudgeItems) {
            canvas.drawRoundRect(rBtn, 8f, 8f, nudgePaint)
            canvas.drawRoundRect(rBtn, 8f, 8f, nudgeStrokePaint)
            canvas.drawText(label, rBtn.centerX(), rBtn.centerY() + 5f, btnTextPaint)
        }
    }

    private fun inferCushionNormalAt(pt: Point2D, tb: TableBounds): Point2D {
        val dTop = kotlin.math.abs(pt.y - tb.top)
        val dBot = kotlin.math.abs(tb.bottom - pt.y)
        val dLeft = kotlin.math.abs(pt.x - tb.left)
        val dRight = kotlin.math.abs(tb.right - pt.x)
        val minD = minOf(dTop, dBot, dLeft, dRight)
        return when (minD) {
            dTop -> Point2D(0f, 1f)
            dBot -> Point2D(0f, -1f)
            dLeft -> Point2D(1f, 0f)
            else -> Point2D(-1f, 0f)
        }
    }

    private fun railDistanceAlongNormal(pt: Point2D, normal: Point2D, tb: TableBounds): Float {
        return when {
            normal.y > 0.5f -> pt.y - tb.top
            normal.y < -0.5f -> tb.bottom - pt.y
            normal.x > 0.5f -> pt.x - tb.left
            else -> tb.right - pt.x
        }
    }

    private fun handleBounceTrainingTouch(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val touch = Point2D(x, y)
        val cue = cueBall
        val hitRadius = 56f

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = x
                lastTouchY = y
                activeBounceHandle = when {
                    trainSaveBtnRect.contains(x, y) -> BounceDragHandle.BTN_SAVE
                    trainResetBtnRect.contains(x, y) -> BounceDragHandle.BTN_RESET
                    trainCloseBtnRect.contains(x, y) -> BounceDragHandle.BTN_CLOSE
                    trainBounceMinusRect.contains(x, y) -> BounceDragHandle.BTN_BOUNCE_MINUS
                    trainBouncePlusRect.contains(x, y) -> BounceDragHandle.BTN_BOUNCE_PLUS
                    trainRailInRect.contains(x, y) -> BounceDragHandle.BTN_RAIL_IN
                    trainRailOutRect.contains(x, y) -> BounceDragHandle.BTN_RAIL_OUT
                    trainThrowStepRect.contains(x, y) -> BounceDragHandle.BTN_THROW_STEP
                    trainBounceAngleHandlePt?.let { it.distanceTo(touch) <= hitRadius } == true ->
                        BounceDragHandle.CUSHION_BOUNCE_ANGLE
                    trainBounceVertexPt?.let { it.distanceTo(touch) <= hitRadius } == true ->
                        BounceDragHandle.CUSHION_RAIL_DEPTH
                    trainObjThrowHandlePt?.let { it.distanceTo(touch) <= hitRadius } == true ->
                        BounceDragHandle.OBJECT_THROW_ANGLE
                    trainCueTangentHandlePt?.let { it.distanceTo(touch) <= hitRadius } == true ->
                        BounceDragHandle.CUE_TANGENT_ANGLE
                    trainAimHandlePt?.let { it.distanceTo(touch) <= hitRadius } == true ->
                        BounceDragHandle.PRIMARY_AIM
                    else -> BounceDragHandle.PRIMARY_AIM
                }
                if (activeBounceHandle == BounceDragHandle.PRIMARY_AIM && cue != null && y > calibration.tableBounds.top) {
                    aimAngleDegrees = cue.position.angleTo(touch)
                    onAimAdjusted?.invoke(aimAngleDegrees)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (activeBounceHandle) {
                    BounceDragHandle.CUSHION_BOUNCE_ANGLE -> {
                        val vertex = trainBounceVertexPt
                        val incStart = trainBounceIncidentStartPt
                        val n = trainBounceNormalVec
                        if (vertex != null && incStart != null && n != null && vertex.distanceTo(touch) > 20f) {
                            val t = Point2D(-n.y, n.x)
                            val incDir = (vertex - incStart).normalize()
                            val rebDir = (touch - vertex).normalize()
                            val incN = kotlin.math.abs(incDir.dot(n)).coerceAtLeast(0.08f)
                            val incT = kotlin.math.abs(incDir.dot(t)).coerceAtLeast(0.05f)
                            val rebN = kotlin.math.abs(rebDir.dot(n)).coerceAtLeast(0.08f)
                            val rebT = kotlin.math.abs(rebDir.dot(t)).coerceAtLeast(0.02f)
                            val tanAlpha = incT / incN
                            val tanBeta = rebT / rebN
                            val newFactor = (tanBeta / tanAlpha).coerceIn(0.75f, 1.25f)
                            calibration = calibration.copy(bounceAngleFactor = newFactor)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.CUSHION_RAIL_DEPTH -> {
                        val n = trainBounceNormalVec
                        if (n != null) {
                            val distFromRail = railDistanceAlongNormal(touch, n, calibration.tableBounds)
                            val newOffset = (distFromRail - calibration.ballRadius).coerceIn(-16f, 16f)
                            calibration = calibration.copy(cushionInsetOffset = newOffset)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.OBJECT_THROW_ANGLE -> {
                        val traj = currentTrajectory
                        val objStart = traj?.objectBallPath?.firstOrNull()
                        val ghostPos = traj?.pathTree?.ghostBallPosition
                        if (objStart != null && ghostPos != null && objStart.distanceTo(touch) > 20f) {
                            val baseAngle = ghostPos.angleTo(objStart)
                            val dragAngle = objStart.angleTo(touch)
                            val delta = ((dragAngle - baseAngle + 540f) % 360f) - 180f
                            calibration = calibration.copy(collisionThrowDegrees = delta.coerceIn(-10f, 10f))
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.CUE_TANGENT_ANGLE -> {
                        val dx = x - lastTouchX
                        val dy = y - lastTouchY
                        val ghostPos = currentTrajectory?.pathTree?.ghostBallPosition
                        val tangentEnd = trainCueTangentHandlePt
                        if (ghostPos != null && tangentEnd != null && ghostPos.distanceTo(touch) > 20f) {
                            val prevAngle = ghostPos.angleTo(Point2D(lastTouchX, lastTouchY))
                            val curAngle = ghostPos.angleTo(touch)
                            var dAng = ((curAngle - prevAngle + 540f) % 360f) - 180f
                            if (kotlin.math.abs(dAng) < 15f) {
                                val updated = (calibration.cueDeflectionOffsetDegrees + dAng).coerceIn(-18f, 18f)
                                calibration = calibration.copy(cueDeflectionOffsetDegrees = updated)
                                onBounceCalibrationUpdated?.invoke(calibration)
                            }
                        }
                    }
                    BounceDragHandle.PRIMARY_AIM -> {
                        if (cue != null) {
                            aimAngleDegrees = cue.position.angleTo(touch)
                            onAimAdjusted?.invoke(aimAngleDegrees)
                        }
                    }
                    else -> {}
                }
                lastTouchX = x
                lastTouchY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (activeBounceHandle) {
                    BounceDragHandle.BTN_SAVE -> {
                        if (trainSaveBtnRect.contains(x, y)) {
                            onBounceTrainingSaved?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.BTN_RESET -> {
                        if (trainResetBtnRect.contains(x, y)) {
                            onBounceTrainingResetRequested?.invoke()?.let {
                                calibration = it
                            }
                        }
                    }
                    BounceDragHandle.BTN_CLOSE -> {
                        if (trainCloseBtnRect.contains(x, y)) {
                            onBounceTrainingClosed?.invoke()
                        }
                    }
                    BounceDragHandle.BTN_BOUNCE_MINUS -> {
                        if (trainBounceMinusRect.contains(x, y)) {
                            val updated = (calibration.bounceAngleFactor - 0.01f).coerceIn(0.75f, 1.25f)
                            calibration = calibration.copy(bounceAngleFactor = updated)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.BTN_BOUNCE_PLUS -> {
                        if (trainBouncePlusRect.contains(x, y)) {
                            val updated = (calibration.bounceAngleFactor + 0.01f).coerceIn(0.75f, 1.25f)
                            calibration = calibration.copy(bounceAngleFactor = updated)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.BTN_RAIL_IN -> {
                        if (trainRailInRect.contains(x, y)) {
                            val updated = (calibration.cushionInsetOffset - 1.0f).coerceIn(-16f, 16f)
                            calibration = calibration.copy(cushionInsetOffset = updated)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.BTN_RAIL_OUT -> {
                        if (trainRailOutRect.contains(x, y)) {
                            val updated = (calibration.cushionInsetOffset + 1.0f).coerceIn(-16f, 16f)
                            calibration = calibration.copy(cushionInsetOffset = updated)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    BounceDragHandle.BTN_THROW_STEP -> {
                        if (trainThrowStepRect.contains(x, y)) {
                            val nextThrow = if (calibration.collisionThrowDegrees >= 3.0f) {
                                -3.0f
                            } else {
                                calibration.collisionThrowDegrees + 0.5f
                            }
                            calibration = calibration.copy(collisionThrowDegrees = nextThrow)
                            onBounceCalibrationUpdated?.invoke(calibration)
                        }
                    }
                    else -> {}
                }
                activeBounceHandle = BounceDragHandle.NONE
                invalidate()
                return true
            }
        }
        return true
    }

    /**
     * Draws interactive draggable handles on the post-bounce trajectory lines and a top control bar
     * so the user can visually train cushion rebound angles, rail depth, and post-impact throw.
     */
    private fun drawBounceTrainingOverlay(canvas: Canvas, cue: Ball, traj: TrajectoryResult) {
        val tb = calibration.tableBounds
        val w = width.toFloat()

        trainAimHandlePt = null
        trainBounceAngleHandlePt = null
        trainBounceVertexPt = null
        trainBounceIncidentStartPt = null
        trainBounceNormalVec = null
        trainObjThrowHandlePt = null
        trainCueTangentHandlePt = null

        val ghostPos = traj.pathTree?.ghostBallPosition
        val ghostIdx = if (ghostPos != null) {
            traj.cueBallPath.indexOfFirst { it.distanceTo(ghostPos) < 2f }.takeIf { it >= 1 } ?: 1
        } else {
            traj.cueBallPath.lastIndex
        }

        // 1. Primary Aim Handle along the initial Cue Ball ray
        if (traj.cueBallPath.size >= 2) {
            val p0 = traj.cueBallPath[0]
            val p1 = traj.cueBallPath[1]
            val dist = p0.distanceTo(p1)
            if (dist > 55f) {
                val handleDist = (dist * 0.48f).coerceIn(50f, 180f)
                val dir = (p1 - p0).normalize()
                trainAimHandlePt = p0 + (dir * handleDist)
            }
        }

        // 2. Identify the primary cushion bounce (either on the Object Ball bank path or Cue Ball kick path)
        if (traj.objectBallPath.size >= 3) {
            val incStart = traj.objectBallPath[0]
            val vertex = traj.objectBallPath[1]
            val rebEnd = traj.objectBallPath[2]
            val rebLen = vertex.distanceTo(rebEnd)
            if (rebLen > 35f) {
                trainBounceIncidentStartPt = incStart
                trainBounceVertexPt = vertex
                trainBounceNormalVec = inferCushionNormalAt(vertex, tb)
                val rebDir = (rebEnd - vertex).normalize()
                trainBounceAngleHandlePt = vertex + (rebDir * (rebLen * 0.65f).coerceIn(60f, 240f))
            }
        } else if (traj.cueBallPath.size >= 3 && ghostIdx >= 2) {
            val incStart = traj.cueBallPath[0]
            val vertex = traj.cueBallPath[1]
            val rebEnd = traj.cueBallPath[2]
            val rebLen = vertex.distanceTo(rebEnd)
            if (rebLen > 35f) {
                trainBounceIncidentStartPt = incStart
                trainBounceVertexPt = vertex
                trainBounceNormalVec = inferCushionNormalAt(vertex, tb)
                val rebDir = (rebEnd - vertex).normalize()
                trainBounceAngleHandlePt = vertex + (rebDir * (rebLen * 0.65f).coerceIn(60f, 240f))
            }
        }

        // 3. Object Ball Post-Impact Throw Handle (if hitting an object ball)
        if (traj.objectBallPath.size >= 2) {
            val o0 = traj.objectBallPath[0]
            val o1 = traj.objectBallPath[1]
            val oLen = o0.distanceTo(o1)
            if (oLen > 50f) {
                val oDir = (o1 - o0).normalize()
                val dist = if (traj.objectBallPath.size >= 3) {
                    (oLen * 0.50f).coerceIn(45f, 140f)
                } else {
                    (oLen * 0.65f).coerceIn(55f, 210f)
                }
                trainObjThrowHandlePt = o0 + (oDir * dist)
            }
        }

        // 4. Cue Ball Post-Impact Tangent Handle
        if (ghostPos != null && traj.cueBallPath.size > ghostIdx + 1) {
            val tStart = traj.cueBallPath[ghostIdx]
            val tEnd = traj.cueBallPath[ghostIdx + 1]
            val tLen = tStart.distanceTo(tEnd)
            if (tLen > 35f) {
                val tDir = (tEnd - tStart).normalize()
                trainCueTangentHandlePt = tStart + (tDir * (tLen * 0.78f).coerceIn(45f, 180f))
            }
        }

        val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 3f
            style = Paint.Style.STROKE
        }
        val handleLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11.5f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        fun drawDraggableNode(pt: Point2D, fillHex: Int, label: String) {
            val glowP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = (fillHex and 0x00FFFFFF) or 0x55000000
                style = Paint.Style.FILL
            }
            val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = fillHex
                style = Paint.Style.FILL
            }
            canvas.drawCircle(pt.x, pt.y, 24f, glowP)
            canvas.drawCircle(pt.x, pt.y, 15f, fillP)
            canvas.drawCircle(pt.x, pt.y, 15f, handleStroke)

            val pillW = (label.length * 7.2f + 16f).coerceAtLeast(64f)
            val pillRect = RectF(pt.x - pillW / 2f, pt.y - 36f, pt.x + pillW / 2f, pt.y - 18f)
            canvas.drawRoundRect(pillRect, 6f, 6f, ballBadgeBgPaint)
            canvas.drawRoundRect(pillRect, 6f, 6f, fillP.apply { style = Paint.Style.STROKE; strokeWidth = 1.8f })
            canvas.drawText(label, pt.x, pt.y - 23f, handleLabelPaint)
        }

        trainAimHandlePt?.let { drawDraggableNode(it, 0xFF00E5FF.toInt(), "🎯 AIM") }
        trainBounceVertexPt?.let { drawDraggableNode(it, 0xFFFFAB00.toInt(), "⚓ RAIL DEPTH") }
        trainBounceAngleHandlePt?.let { drawDraggableNode(it, 0xFFE040FB.toInt(), "🎓 DRAG BOUNCE") }
        trainObjThrowHandlePt?.let { drawDraggableNode(it, 0xFFFF6D00.toInt(), "🎯 OBJ LINE") }
        trainCueTangentHandlePt?.let { drawDraggableNode(it, 0xFF00E676.toInt(), "⚡ TANGENT") }

        // 5. Top Interactive Bounce Trainer HUD Card
        val barW = 620f.coerceAtMost(w - 28f)
        val barH = 128f
        val barX = ((if (tb.width > 100f) tb.centerX else w / 2f) - barW / 2f).coerceIn(14f, (w - barW - 14f).coerceAtLeast(14f))
        val barY = if (tb.top > barH + 16f) tb.top - barH - 8f else 14f

        val barRect = RectF(barX, barY, barX + barW, barY + barH)
        canvas.drawRoundRect(barRect, 16f, 16f, hudCardPaint)
        val purpleBorder = Paint(hudStrokePaint).apply { color = 0xFFE040FB.toInt(); strokeWidth = 2.2f }
        canvas.drawRoundRect(barRect, 16f, 16f, purpleBorder)

        val titlePaint = Paint(hudSecondaryTextPaint).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = 13.5f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val bouncePct = String.format("%.1f%%", calibration.bounceAngleFactor * 100f)
        val railPx = String.format("%+.1fpx", calibration.cushionInsetOffset)
        val throwDeg = String.format("%+.1f°", calibration.collisionThrowDegrees)
        canvas.drawText(
            "🎓 DRAG HANDLES TO TRAIN LINES  •  Bounce: $bouncePct  •  Rail: $railPx  •  Throw: $throwDeg",
            barRect.centerX(),
            barY + 22f,
            titlePaint
        )

        val btnY = barY + 30f
        val btnH = 40f
        val pad = 9f
        val saveW = (barW - pad * 4) * 0.46f
        val resetW = (barW - pad * 4) * 0.28f
        val closeW = (barW - pad * 4) * 0.26f

        trainSaveBtnRect.set(barX + pad, btnY, barX + pad + saveW, btnY + btnH)
        trainResetBtnRect.set(trainSaveBtnRect.right + pad, btnY, trainSaveBtnRect.right + pad + resetW, btnY + btnH)
        trainCloseBtnRect.set(trainResetBtnRect.right + pad, btnY, trainResetBtnRect.right + pad + closeW, btnY + btnH)

        val savePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00C853.toInt(); style = Paint.Style.FILL }
        val resetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF334155.toInt(); style = Paint.Style.FILL }
        val closePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFDC2626.toInt(); style = Paint.Style.FILL }
        val stepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1E293B.toInt(); style = Paint.Style.FILL }
        val stepStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE040FB.toInt(); strokeWidth = 1.5f; style = Paint.Style.STROKE }
        val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        canvas.drawRoundRect(trainSaveBtnRect, 10f, 10f, savePaint)
        canvas.drawText("✓ SAVE TRAINED LINES", trainSaveBtnRect.centerX(), trainSaveBtnRect.centerY() + 5f, btnTextPaint)

        canvas.drawRoundRect(trainResetBtnRect, 10f, 10f, resetPaint)
        canvas.drawText("↺ 8BP DEFAULT", trainResetBtnRect.centerX(), trainResetBtnRect.centerY() + 5f, btnTextPaint)

        canvas.drawRoundRect(trainCloseBtnRect, 10f, 10f, closePaint)
        canvas.drawText("✕ CLOSE", trainCloseBtnRect.centerX(), trainCloseBtnRect.centerY() + 5f, btnTextPaint)

        // Row 2: Fine-Tune Step Buttons
        val row2Y = btnY + btnH + 8f
        val row2H = 38f
        val stepW = (barW - pad * 6) / 5f

        trainBounceMinusRect.set(barX + pad, row2Y, barX + pad + stepW, row2Y + row2H)
        trainBouncePlusRect.set(trainBounceMinusRect.right + pad, row2Y, trainBounceMinusRect.right + pad + stepW, row2Y + row2H)
        trainRailInRect.set(trainBouncePlusRect.right + pad, row2Y, trainBouncePlusRect.right + pad + stepW, row2Y + row2H)
        trainRailOutRect.set(trainRailInRect.right + pad, row2Y, trainRailInRect.right + pad + stepW, row2Y + row2H)
        trainThrowStepRect.set(trainRailOutRect.right + pad, row2Y, trainRailOutRect.right + pad + stepW, row2Y + row2H)

        val stepItems = listOf(
            Pair(trainBounceMinusRect, "◀ Bounce -1%"),
            Pair(trainBouncePlusRect, "Bounce +1% ▶"),
            Pair(trainRailInRect, "Rail In -1px"),
            Pair(trainRailOutRect, "Rail Out +1px"),
            Pair(trainThrowStepRect, "Throw $throwDeg")
        )
        for ((rBtn, label) in stepItems) {
            canvas.drawRoundRect(rBtn, 8f, 8f, stepPaint)
            canvas.drawRoundRect(rBtn, 8f, 8f, stepStroke)
            canvas.drawText(label, rBtn.centerX(), rBtn.centerY() + 5f, btnTextPaint)
        }
    }

    fun clearAim() {
        isAimActive = false
        cueBall = null
        pointedBall = null
        currentTrajectory = null
        activeBankRoutes = emptyList()
        recommendedCandidate = null
        invalidate()
    }
}
