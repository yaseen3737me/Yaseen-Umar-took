package com.example

import com.example.model.Ball
import com.example.model.BallType
import com.example.model.CalibrationData
import com.example.model.PocketLocation
import com.example.model.Point2D
import com.example.model.ShotCandidate
import com.example.model.ShotType
import com.example.model.TableBounds
import kotlin.math.acos
import kotlin.math.atan2

/**
 * Shot-analysis engine that evaluates the entire table and generates ranked shot candidates:
 * - Direct pots
 * - Thin cut shots
 * - Multi-rail bank shots
 * - Combination shots
 * - Safety defense options
 */
class ShotCandidateGenerator(
    private val physicsEngine: PhysicsEngine,
    private val trajectoryEngine: TrajectoryPredictionEngine,
    private val bankShotCalculator: BankShotCalculator,
    private var calibration: CalibrationData = CalibrationData(
        tableBounds = TableBounds(100f, 100f, 900f, 500f)
    )
) {
    fun updateCalibration(newCalibration: CalibrationData) {
        this.calibration = newCalibration
        physicsEngine.updateCalibration(newCalibration)
        trajectoryEngine.updateCalibration(newCalibration)
        bankShotCalculator.updateCalibration(newCalibration)
    }

    /**
     * Analyzes table state and generates a prioritized list of viable shot candidates.
     */
    fun generateCandidates(
        cueBall: Ball,
        allBalls: List<Ball>,
        tableBounds: TableBounds = calibration.tableBounds,
        targetBallFilter: ((Ball) -> Boolean)? = null
    ): List<ShotCandidate> {
        val candidates = mutableListOf<ShotCandidate>()
        val pockets = physicsEngine.createPockets(tableBounds, calibration.pocketRadius)

        val rawObjectBalls = allBalls.filter {
            !it.isCueBall && !it.inPocket && (targetBallFilter == null || targetBallFilter(it))
        }
        // Do not recommend potting the 8-Ball early while other solid/stripe balls remain on the table
        val nonEightBalls = rawObjectBalls.filter { it.number != 8 && it.type != BallType.EIGHT }
        val objectBalls = if (nonEightBalls.isNotEmpty()) nonEightBalls else rawObjectBalls

        // 1. Direct pots and Cut shots for each ball into each pocket
        for (targetBall in objectBalls) {
            for (pocket in pockets) {
                val directShot = evaluateDirectPot(cueBall, targetBall, pocket, allBalls, tableBounds)
                if (directShot != null) {
                    candidates.add(directShot)
                }
            }
        }

        // 2. High-probability 1-Rail Bank shots (evaluated only if direct pots are few or for top target balls)
        if (candidates.size < 5) {
            val prioritizedBalls = objectBalls.sortedBy { it.position.distanceTo(cueBall.position) }.take(6)
            for (targetBall in prioritizedBalls) {
                val banks = bankShotCalculator.calculateBankShots(targetBall, cueBall, allBalls, tableBounds, maxRails = 1)
                for (bank in banks.take(1)) {
                    val aimDir = Point2D.fromAngle(bank.requiredCueAngle)
                    val traj = trajectoryEngine.predictShot(
                        cueBall = cueBall,
                        aimDirection = aimDir,
                        shotForce = 0.8f,
                        allBalls = allBalls,
                        tableBounds = tableBounds
                    )

                    candidates.add(
                        ShotCandidate(
                            id = "bank_${targetBall.id}_${bank.pocket}_1",
                            type = ShotType.BANK_1_RAIL,
                            targetBallId = targetBall.id,
                            targetPocket = bank.pocket,
                            cueAimAngle = bank.requiredCueAngle,
                            predictedSuccessRate = (bank.probability * 100f),
                            difficultyScore = (bank.difficulty * 10f).coerceIn(1f, 10f),
                            description = bank.description,
                            trajectory = traj,
                            bankRoute = bank
                        )
                    )
                }
            }
        }

        // 3. Combination shots (Ball A hits Ball B into pocket) - only if few direct pots exist
        if (candidates.size < 3 && objectBalls.size >= 2) {
            candidates.addAll(evaluateCombinationShots(cueBall, objectBalls, pockets, allBalls, tableBounds))
        }

        // 4. Safety shots if no direct pots or banks exist
        if (candidates.isEmpty()) {
            candidates.addAll(evaluateSafetyOptions(cueBall, objectBalls, allBalls, tableBounds))
        }

        return candidates.sortedWith(
            compareByDescending<ShotCandidate> { it.predictedSuccessRate }
                .thenBy { it.difficultyScore }
        ).take(8)
    }

    private fun evaluateDirectPot(
        cueBall: Ball,
        targetBall: Ball,
        pocket: com.example.model.Pocket,
        allBalls: List<Ball>,
        tableBounds: TableBounds
    ): ShotCandidate? {
        val toPocket = pocket.center - targetBall.position
        val distToPocket = toPocket.length()
        val pocketDir = toPocket.normalize()

        // Ghost ball location: where cue ball must be at contact
        val ghostBallCenter = targetBall.position - pocketDir * (cueBall.radius + targetBall.radius)

        // Ensure ghost ball center is inside table bounds
        if (ghostBallCenter.x !in (tableBounds.left + cueBall.radius * 0.5f)..(tableBounds.right - cueBall.radius * 0.5f) ||
            ghostBallCenter.y !in (tableBounds.top + cueBall.radius * 0.5f)..(tableBounds.bottom - cueBall.radius * 0.5f)
        ) {
            return null
        }

        // Line-of-sight check 1: Target ball to pocket
        if (isPathBlocked(targetBall.position, pocket.center, allBalls, listOf(targetBall.id, cueBall.id), targetBall.radius)) {
            return null
        }

        // Line-of-sight check 2: Cue ball to ghost ball
        if (isPathBlocked(cueBall.position, ghostBallCenter, allBalls, listOf(cueBall.id, targetBall.id), cueBall.radius)) {
            return null
        }

        // Calculate cut angle
        val cueToGhost = (ghostBallCenter - cueBall.position).normalize()
        val dot = cueToGhost.dot(pocketDir).coerceIn(-1f, 1f)
        val cutAngleDeg = Math.toDegrees(acos(dot.toDouble())).toFloat()

        if (cutAngleDeg > 78f) return null // Cut angle too extreme for reliable pot

        val cueDist = cueBall.position.distanceTo(ghostBallCenter)
        val aimAngle = Math.toDegrees(atan2(cueToGhost.y.toDouble(), cueToGhost.x.toDouble())).toFloat()

        val rawTraj = trajectoryEngine.predictShot(
            cueBall = cueBall,
            aimDirection = cueToGhost,
            shotForce = 0.65f,
            allBalls = allBalls,
            tableBounds = tableBounds
        )

        // Do not recommend a shot that scratches the cue ball into a pocket
        if (rawTraj.pocketedBallId == cueBall.id || rawTraj.pocketedBallId == 0) {
            return null
        }

        // Ensure the solved candidate trajectory cleanly connects Cue -> Ghost -> Target -> Pocket
        val cleanCuePath = if (rawTraj.cueBallPath.size >= 2) {
            rawTraj.cueBallPath
        } else {
            listOf(cueBall.position, ghostBallCenter)
        }
        val cleanObjPath = listOf(targetBall.position, pocket.center)
        rawTraj.pathTree?.ghostBallPosition = ghostBallCenter

        val traj = rawTraj.copy(
            cueBallPath = cleanCuePath,
            objectBallPath = cleanObjPath,
            pocketedBallId = targetBall.id,
            targetPocket = pocket.location,
            cutAngleDegrees = cutAngleDeg
        )

        // Probability modeling
        val cutFactor = (1f - (cutAngleDeg / 80f)).coerceIn(0.1f, 1f)
        val cueDistFactor = (1f - (cueDist / 2200f)).coerceIn(0.2f, 1f)
        val objDistFactor = (1f - (distToPocket / 1800f)).coerceIn(0.3f, 1f)

        val prob = (cutFactor * 0.55f + cueDistFactor * 0.25f + objDistFactor * 0.20f).coerceIn(0.15f, 0.98f)
        val difficulty = ((1f - prob) * 10f).coerceIn(1f, 10f)

        val type = if (cutAngleDeg < 15f) ShotType.DIRECT_POT else ShotType.CUT_SHOT

        val ballDesc = if (targetBall.number > 0) "Ball #${targetBall.number}" else "Target Ball"

        return ShotCandidate(
            id = "direct_${targetBall.id}_${pocket.location}",
            type = type,
            targetBallId = targetBall.id,
            targetPocket = pocket.location,
            cueAimAngle = aimAngle,
            predictedSuccessRate = prob * 100f,
            difficultyScore = difficulty,
            description = "${type.label}: $ballDesc -> ${pocket.location.displayName} (${cutAngleDeg.toInt()}° cut)",
            trajectory = traj
        )
    }

    private fun evaluateCombinationShots(
        cueBall: Ball,
        objectBalls: List<Ball>,
        pockets: List<com.example.model.Pocket>,
        allBalls: List<Ball>,
        tableBounds: TableBounds
    ): List<ShotCandidate> {
        val combos = mutableListOf<ShotCandidate>()

        for (ballB in objectBalls) {
            for (pocket in pockets) {
                val toPocket = (pocket.center - ballB.position).normalize()
                if (isPathBlocked(ballB.position, pocket.center, allBalls, listOf(ballB.id), ballB.radius)) continue

                val ghostB = ballB.position - toPocket * (ballB.radius * 2f)

                // Find candidate ball A that can hit ghostB
                for (ballA in objectBalls) {
                    if (ballA.id == ballB.id) continue
                    if (ballA.position.distanceTo(ghostB) > 420f) continue // Proximity combo

                    val toGhostB = (ghostB - ballA.position).normalize()
                    if (isPathBlocked(ballA.position, ghostB, allBalls, listOf(ballA.id, ballB.id), ballA.radius)) continue

                    val ghostA = ballA.position - toGhostB * (cueBall.radius + ballA.radius)
                    if (isPathBlocked(cueBall.position, ghostA, allBalls, listOf(cueBall.id, ballA.id), cueBall.radius)) continue

                    val cueToGhostA = (ghostA - cueBall.position).normalize()
                    val aimAngle = Math.toDegrees(atan2(cueToGhostA.y.toDouble(), cueToGhostA.x.toDouble())).toFloat()

                    val traj = trajectoryEngine.predictShot(
                        cueBall = cueBall,
                        aimDirection = cueToGhostA,
                        shotForce = 0.7f,
                        allBalls = allBalls,
                        tableBounds = tableBounds
                    )

                    combos.add(
                        ShotCandidate(
                            id = "combo_${ballA.id}_${ballB.id}_${pocket.location}",
                            type = ShotType.COMBINATION,
                            targetBallId = ballA.id,
                            targetPocket = pocket.location,
                            cueAimAngle = aimAngle,
                            predictedSuccessRate = 62f,
                            difficultyScore = 6.2f,
                            description = "Combo: Ball #${ballA.number} into #${ballB.number} -> ${pocket.location.displayName}",
                            trajectory = traj
                        )
                    )
                    if (combos.size >= 3) return combos
                }
            }
        }
        return combos
    }

    private fun evaluateSafetyOptions(
        cueBall: Ball,
        objectBalls: List<Ball>,
        allBalls: List<Ball>,
        tableBounds: TableBounds
    ): List<ShotCandidate> {
        val safeties = mutableListOf<ShotCandidate>()
        val target = objectBalls.minByOrNull { it.position.distanceTo(cueBall.position) }
        val aimPoint = target?.position ?: Point2D(tableBounds.left + 30f, tableBounds.centerY)
        val dir = (aimPoint - cueBall.position).normalize()
        val aimAngle = Math.toDegrees(atan2(dir.y.toDouble(), dir.x.toDouble())).toFloat()

        val traj = trajectoryEngine.predictShot(
            cueBall = cueBall,
            aimDirection = dir,
            shotForce = 0.45f,
            allBalls = allBalls,
            tableBounds = tableBounds
        )

        safeties.add(
            ShotCandidate(
                id = "safety_rail_freeze",
                type = ShotType.SAFETY,
                targetBallId = target?.id ?: -1,
                targetPocket = PocketLocation.TOP_LEFT,
                cueAimAngle = aimAngle,
                predictedSuccessRate = 85f,
                difficultyScore = 2.5f,
                description = "Safety / Control Shot",
                trajectory = traj
            )
        )
        return safeties
    }

    private fun isPathBlocked(
        from: Point2D,
        to: Point2D,
        balls: List<Ball>,
        ignoredBallIds: List<Int>,
        radius: Float
    ): Boolean {
        val seg = to - from
        val segLen = seg.length()
        if (segLen <= 0.001f) return false
        val dir = seg.normalize()
        val rSum = radius * 1.82f

        for (b in balls) {
            if (b.id in ignoredBallIds || b.inPocket) continue
            val toB = b.position - from
            val proj = toB.dot(dir)
            if (proj > 4f && proj < segLen - 4f) {
                val perpDistSq = toB.lengthSquared() - (proj * proj)
                if (perpDistSq < rSum * rSum) {
                    return true
                }
            }
        }
        return false
    }
}
