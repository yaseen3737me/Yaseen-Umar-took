package com.example

import com.example.model.Ball
import com.example.model.Point2D
import com.example.model.TrajectoryResult
import kotlin.math.sqrt

/**
 * Tracks ball movement across successive frames, estimates velocities,
 * records historical trails, detects shot execution, and refines physics parameters.
 */
class BallTracker(
    private val trajectoryEngine: TrajectoryPredictionEngine
) {
    data class TrackedBallState(
        val ballId: Int,
        val currentPosition: Point2D,
        val estimatedVelocity: Point2D,
        val speed: Float,
        val isMoving: Boolean,
        val historyTrail: List<Point2D>
    )

    private val ballHistories = mutableMapOf<Int, MutableList<Point2D>>()
    private val ballVelocities = mutableMapOf<Int, Point2D>()
    private var lastTimestampMs = 0L

    var isShotInProgress: Boolean = false
        private set

    /**
     * Updates tracked balls with newly detected frame positions.
     */
    fun updateFrame(
        detectedBalls: List<Ball>,
        timestampMs: Long = System.currentTimeMillis()
    ): List<TrackedBallState> {
        val dt = if (lastTimestampMs > 0L) ((timestampMs - lastTimestampMs) / 1000f).coerceIn(0.01f, 0.2f) else 0.033f
        lastTimestampMs = timestampMs

        val trackedStates = mutableListOf<TrackedBallState>()
        var anyBallMoving = false

        for (ball in detectedBalls) {
            val history = ballHistories.getOrPut(ball.id) { mutableListOf() }
            val lastPos = history.lastOrNull() ?: ball.position

            // Calculate instantaneous velocity
            val dx = ball.position.x - lastPos.x
            val dy = ball.position.y - lastPos.y
            val rawDist = sqrt(dx * dx + dy * dy)

            val velocity = if (rawDist > 2f) {
                Point2D(dx / dt, dy / dt)
            } else {
                Point2D.ZERO
            }

            ballVelocities[ball.id] = velocity
            val speed = velocity.length()
            val isMoving = speed > 25f
            if (isMoving) anyBallMoving = true

            // Keep recent trail positions
            history.add(ball.position)
            if (history.size > 20) {
                history.removeAt(0)
            }

            trackedStates.add(
                TrackedBallState(
                    ballId = ball.id,
                    currentPosition = ball.position,
                    estimatedVelocity = velocity,
                    speed = speed,
                    isMoving = isMoving,
                    historyTrail = history.toList()
                )
            )
        }

        isShotInProgress = anyBallMoving
        return trackedStates
    }

    /**
     * If a shot is in progress, predicts remaining path from latest velocity.
     */
    fun predictRemainingPath(
        movingBall: Ball,
        allBalls: List<Ball>
    ): TrajectoryResult? {
        val vel = ballVelocities[movingBall.id] ?: return null
        if (vel.length() < 30f) return null

        val dir = vel.normalize()
        return trajectoryEngine.predictShot(
            cueBall = movingBall,
            aimDirection = dir,
            shotForce = (vel.length() / 1500f).coerceIn(0.2f, 1.0f),
            allBalls = allBalls
        )
    }

    fun getTrailForBall(ballId: Int): List<Point2D> {
        return ballHistories[ballId] ?: emptyList()
    }

    fun reset() {
        ballHistories.clear()
        ballVelocities.clear()
        lastTimestampMs = 0L
        isShotInProgress = false
    }
}
