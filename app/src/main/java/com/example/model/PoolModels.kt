package com.example.model

import android.graphics.RectF
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vector2D(val x: Float = 0f, val y: Float = 0f) {
    operator fun plus(other: Vector2D) = Vector2D(x + other.x, y + other.y)
    operator fun minus(other: Vector2D) = Vector2D(x - other.x, y - other.y)
    operator fun times(scale: Float) = Vector2D(x * scale, y * scale)
    operator fun div(scale: Float) = Vector2D(x / scale, y / scale)
    operator fun unaryMinus() = Vector2D(-x, -y)

    fun dot(other: Vector2D): Float = x * other.x + y * other.y
    fun cross(other: Vector2D): Float = x * other.y - y * other.x
    fun magnitudeSq(): Float = x * x + y * y
    fun magnitude(): Float = sqrt(magnitudeSq())
    fun lengthSquared(): Float = magnitudeSq()
    fun length(): Float = magnitude()

    fun normalize(): Vector2D {
        val len = magnitude()
        return if (len > 1e-6f) Vector2D(x / len, y / len) else Vector2D(0f, 0f)
    }
    fun normalized(): Vector2D = normalize()

    fun distanceTo(other: Vector2D): Float = (this - other).magnitude()
    fun distanceSquaredTo(other: Vector2D): Float = (this - other).magnitudeSq()

    fun angleTo(other: Vector2D): Float {
        val dx = other.x - x
        val dy = other.y - y
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    companion object {
        val ZERO = Vector2D(0f, 0f)
        fun fromAngle(degrees: Float): Vector2D {
            val rad = Math.toRadians(degrees.toDouble())
            return Vector2D(cos(rad).toFloat(), sin(rad).toFloat())
        }
    }
}

typealias Point2D = Vector2D

enum class BallType {
    CUE, SOLID, STRIPE, EIGHT, UNKNOWN
}

data class Ball(
    val id: Int,
    var position: Vector2D,
    var velocity: Vector2D = Vector2D.ZERO,
    var radius: Float = 14f,
    val type: BallType = BallType.UNKNOWN,
    val number: Int = 0,
    val colorHex: Int = 0xFFFFFFFF.toInt(),
    var confidence: Float = 1.0f,
    val isCueBall: Boolean = false,
    var isPocketed: Boolean = false,
    var isSelectedTarget: Boolean = false
) {
    var inPocket: Boolean
        get() = isPocketed
        set(value) { isPocketed = value }

    fun copyBall(): Ball = copy(
        position = Vector2D(position.x, position.y),
        velocity = Vector2D(velocity.x, velocity.y)
    )
}

enum class HitType {
    NONE, CUSHION, BALL, POCKET
}

data class RaycastHit(
    val hitType: HitType = HitType.NONE,
    val hitDistance: Float = Float.MAX_VALUE,
    val point: Vector2D = Vector2D.ZERO,
    val normal: Vector2D = Vector2D.ZERO,
    val targetBallIndex: Int = -1,
    val targetCushion: CushionSegment? = null,
    val targetPocket: Pocket? = null
)

data class PathSegment(
    val start: Vector2D,
    val end: Vector2D,
    val hitType: HitType = HitType.NONE,
    val ghostBallPos: Vector2D? = null,
    val normal: Vector2D? = null,
    val tangent: Vector2D? = null
)

data class PathTree(
    val primaryCuePath: MutableList<Vector2D> = mutableListOf(),
    val objectBallPath: MutableList<Vector2D> = mutableListOf(),
    val secondaryPaths: MutableList<List<Vector2D>> = mutableListOf(),
    var ghostBallPosition: Vector2D? = null,
    val collisionPoints: MutableList<CollisionPoint> = mutableListOf(),
    val cushionHits: MutableList<Vector2D> = mutableListOf(),
    var pottedBallId: Int? = null,
    var targetPocket: PocketLocation? = null,
    val segments: MutableList<PathSegment> = mutableListOf()
)

enum class PocketLocation(val displayName: String) {
    TOP_LEFT("Top-Left"),
    TOP_CENTER("Top-Center"),
    TOP_RIGHT("Top-Right"),
    BOTTOM_LEFT("Bottom-Left"),
    BOTTOM_CENTER("Bottom-Center"),
    BOTTOM_RIGHT("Bottom-Right")
}

data class Pocket(
    val location: PocketLocation,
    val center: Point2D,
    val radius: Float = 26f
)

enum class Rail(val displayName: String) {
    TOP_LEFT("Top Left Rail"),
    TOP_RIGHT("Top Right Rail"),
    BOTTOM_LEFT("Bottom Left Rail"),
    BOTTOM_RIGHT("Bottom Right Rail"),
    LEFT("Left Rail"),
    RIGHT("Right Rail")
}

data class CushionSegment(
    val rail: Rail,
    val start: Point2D,
    val end: Point2D,
    val normal: Point2D,
    val restitution: Float = 0.75f,
    val friction: Float = 0.12f
)

data class TableBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun toRectF(): RectF = RectF(left, top, right, bottom)

    fun contains(pt: Point2D): Boolean =
        pt.x in left..right && pt.y in top..bottom
}

data class CollisionPoint(
    val position: Point2D,
    val ball1Id: Int,
    val ball2Id: Int? = null,
    val isCushion: Boolean = false,
    val rail: Rail? = null
)

data class TrajectoryResult(
    val cueBallPath: List<Point2D>,
    val objectBallPath: List<Point2D>,
    val secondaryPaths: List<List<Point2D>> = emptyList(),
    val collisionPoints: List<CollisionPoint> = emptyList(),
    val cushionHits: List<Point2D> = emptyList(),
    val pocketedBallId: Int? = null,
    val targetPocket: PocketLocation? = null,
    val cueBallFinalRest: Point2D,
    val objectBallFinalRest: Point2D? = null,
    val confidence: Float = 0.95f,
    val cutAngleDegrees: Float = 0f,
    val travelDistance: Float = 0f,
    val pathTree: PathTree? = null
)

data class BankShotRoute(
    val targetBallId: Int,
    val pocket: PocketLocation,
    val rails: List<Rail>,
    val waypoints: List<Point2D>,
    val reboundPoints: List<Point2D>,
    val requiredCueAngle: Float,
    val difficulty: Float, // 0.0 easy to 1.0 hard
    val probability: Float, // 0.0 to 1.0
    val description: String
)

enum class ShotType(val label: String) {
    DIRECT_POT("Direct Pot"),
    CUT_SHOT("Cut Shot"),
    BANK_1_RAIL("1-Rail Bank"),
    BANK_2_RAIL("2-Rail Bank"),
    BANK_3_RAIL("3-Rail Bank"),
    COMBINATION("Combo Shot"),
    SAFETY("Safety Defense")
}

data class ShotCandidate(
    val id: String,
    val type: ShotType,
    val targetBallId: Int,
    val targetPocket: PocketLocation,
    val cueAimAngle: Float,
    val predictedSuccessRate: Float, // 0..100%
    val difficultyScore: Float, // 1..10
    val description: String,
    val trajectory: TrajectoryResult? = null,
    val bankRoute: BankShotRoute? = null
)

data class SpinParameters(
    val topSpin: Float = 0f,    // -1.0 (backspin) to +1.0 (topspin)
    val sideSpin: Float = 0f    // -1.0 (left english) to +1.0 (right english)
)

data class CalibrationData(
    val tableBounds: TableBounds,
    val ballRadius: Float = 14f,
    val pocketRadius: Float = 24f,
    val rollingFriction: Float = 0.025f,
    val cushionRestitution: Float = 0.85f,
    val ballRestitution: Float = 0.98f,
    val spinMultiplier: Float = 1.0f,
    val forceMultiplier: Float = 1.0f,
    val bounceAngleFactor: Float = 0.99f,
    val cushionInsetOffset: Float = 0f,
    val collisionThrowDegrees: Float = 0f,
    val cueDeflectionOffsetDegrees: Float = 0f,
    val ghostRadiusScale: Float = 1.0f,
    val isAutoCalibrated: Boolean = false
)

enum class GuidelineStyle(val displayName: String) {
    CLASSIC_8BP("8BP Dotted"),
    NEON_LASER("Laser Beam"),
    MINIMAL_STEALTH("Minimal Stealth")
}

data class PhysicsProfile(
    val id: String,
    val name: String,
    val description: String,
    val rollingFriction: Float,
    val cushionRestitution: Float,
    val spinMultiplier: Float
)

data class DisplaySettings(
    val style: GuidelineStyle = GuidelineStyle.CLASSIC_8BP,
    val opacityPercent: Int = 100, // 25, 50, 75, 100
    val autoDimOnTouch: Boolean = true,
    val lineWidthScale: Float = 1.0f
)

