package com.example

import com.example.model.Ball
import com.example.model.BankShotRoute
import com.example.model.CalibrationData
import com.example.model.CushionSegment
import com.example.model.Pocket
import com.example.model.PocketLocation
import com.example.model.Point2D
import com.example.model.Rail
import com.example.model.TableBounds
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Calculates 1-rail, 2-rail, 3-rail, and 4-rail bank shots using geometric virtual reflection.
 * Validates cushion reflection geometry, line-of-sight obstruction, and pocket alignment.
 */
class BankShotCalculator(
    private val physicsEngine: PhysicsEngine,
    private var calibration: CalibrationData = CalibrationData(
        tableBounds = TableBounds(100f, 100f, 900f, 500f)
    )
) {
    fun updateCalibration(newCalibration: CalibrationData) {
        this.calibration = newCalibration
    }

    /**
     * Calculates all viable bank shot opportunities for a given target ball into all 6 pockets.
     */
    fun calculateBankShots(
        targetBall: Ball,
        cueBall: Ball,
        allBalls: List<Ball>,
        tableBounds: TableBounds = calibration.tableBounds,
        maxRails: Int = 3
    ): List<BankShotRoute> {
        val pockets = physicsEngine.createPockets(tableBounds, calibration.pocketRadius)
        val cushions = physicsEngine.createCushionSegments(tableBounds, calibration.pocketRadius)
        val routes = mutableListOf<BankShotRoute>()

        for (pocket in pockets) {
            // 1-Rail Banks
            for (cushion in cushions) {
                val route1 = calculateOneRailBank(targetBall, pocket, cushion, cueBall, allBalls, tableBounds)
                if (route1 != null) routes.add(route1)
            }

            // 2-Rail Banks if maxRails >= 2
            if (maxRails >= 2) {
                routes.addAll(calculateTwoRailBanks(targetBall, pocket, cushions, cueBall, allBalls, tableBounds))
            }

            // 3-Rail Banks if maxRails >= 3
            if (maxRails >= 3) {
                routes.addAll(calculateThreeRailBanks(targetBall, pocket, cushions, cueBall, allBalls, tableBounds))
            }
        }

        return routes.sortedByDescending { it.probability }
    }

    /**
     * Geometric reflection for 1-rail bank shot, accounting for trained bounceAngleFactor and cushionInsetOffset.
     */
    fun calculateOneRailBank(
        targetBall: Ball,
        pocket: Pocket,
        cushion: CushionSegment,
        cueBall: Ball,
        allBalls: List<Ball>,
        bounds: TableBounds
    ): BankShotRoute? {
        val ballR = targetBall.radius
        val effectiveInset = (ballR + calibration.cushionInsetOffset).coerceIn(2f, ballR * 2.2f)
        val cushionLineStart = cushion.start + cushion.normal * effectiveInset
        val cushionLineEnd = cushion.end + cushion.normal * effectiveInset

        // Reflect pocket across cushion line using calibrated bounceAngleFactor
        val mirroredPocket = reflectPointAcrossLine(pocket.center, cushionLineStart, cushionLineEnd)

        // Find intersection between targetBall -> mirroredPocket and cushion line
        val bouncePoint = lineIntersection(targetBall.position, mirroredPocket, cushionLineStart, cushionLineEnd)
            ?: return null

        // Check if bouncePoint lies within cushion segment span
        if (!isPointOnSegment(bouncePoint, cushionLineStart, cushionLineEnd)) return null

        // Check distance and angle feasibility
        val incidentVec = (bouncePoint - targetBall.position).normalize()
        val cosIncidence = abs(incidentVec.dot(cushion.normal))
        if (cosIncidence < 0.15f) return null // Too shallow angle to bank cleanly

        // Line-of-sight obstruction checks
        if (isPathBlocked(targetBall.position, bouncePoint, allBalls, listOf(targetBall.id, cueBall.id), ballR)) return null
        if (isPathBlocked(bouncePoint, pocket.center, allBalls, listOf(targetBall.id, cueBall.id), ballR)) return null

        // Calculate required cue aim angle to send object ball toward bouncePoint
        val objLaunchDir = (bouncePoint - targetBall.position).normalize()
        val normalDir = if (abs(calibration.collisionThrowDegrees) > 0.01f) {
            val rad = Math.toRadians((-calibration.collisionThrowDegrees).toDouble())
            val c = kotlin.math.cos(rad).toFloat()
            val s = kotlin.math.sin(rad).toFloat()
            Point2D(objLaunchDir.x * c - objLaunchDir.y * s, objLaunchDir.x * s + objLaunchDir.y * c).normalize()
        } else {
            objLaunchDir
        }
        val ghostDist = (cueBall.radius + targetBall.radius) * calibration.ghostRadiusScale.coerceIn(0.88f, 1.12f)
        val ghostBallPos = targetBall.position - normalDir * ghostDist
        val cueAimVec = (ghostBallPos - cueBall.position).normalize()

        // Cue obstruction to ghost ball
        if (isPathBlocked(cueBall.position, ghostBallPos, allBalls, listOf(cueBall.id, targetBall.id), cueBall.radius)) return null

        val travelDist = targetBall.position.distanceTo(bouncePoint) + bouncePoint.distanceTo(pocket.center)
        val difficulty = calculateBankDifficulty(travelDist, 1, cosIncidence)
        val probability = (1.0f - difficulty).coerceIn(0.1f, 0.95f)

        return BankShotRoute(
            targetBallId = targetBall.id,
            pocket = pocket.location,
            rails = listOf(cushion.rail),
            waypoints = listOf(targetBall.position, bouncePoint, pocket.center),
            reboundPoints = listOf(bouncePoint),
            requiredCueAngle = Math.toDegrees(atan2(cueAimVec.y.toDouble(), cueAimVec.x.toDouble())).toFloat(),
            difficulty = difficulty,
            probability = probability,
            description = "1-Rail Bank via ${cushion.rail.displayName} -> ${pocket.location.displayName}"
        )
    }

    /**
     * Calculates 2-rail banks: Target -> Rail A -> Rail B -> Pocket.
     */
    private fun calculateTwoRailBanks(
        targetBall: Ball,
        pocket: Pocket,
        cushions: List<CushionSegment>,
        cueBall: Ball,
        allBalls: List<Ball>,
        bounds: TableBounds
    ): List<BankShotRoute> {
        val routes = mutableListOf<BankShotRoute>()
        val ballR = targetBall.radius
        val effectiveInset = (ballR + calibration.cushionInsetOffset).coerceIn(2f, ballR * 2.2f)

        for (c1 in cushions) {
            for (c2 in cushions) {
                if (c1.rail == c2.rail) continue

                val line1Start = c1.start + c1.normal * effectiveInset
                val line1End = c1.end + c1.normal * effectiveInset
                val line2Start = c2.start + c2.normal * effectiveInset
                val line2End = c2.end + c2.normal * effectiveInset

                // Mirror pocket across rail 2, then across rail 1
                val pMirrored2 = reflectPointAcrossLine(pocket.center, line2Start, line2End)
                val pMirrored1 = reflectPointAcrossLine(pMirrored2, line1Start, line1End)

                val r1 = lineIntersection(targetBall.position, pMirrored1, line1Start, line1End) ?: continue
                if (!isPointOnSegment(r1, line1Start, line1End)) continue

                val r2 = lineIntersection(r1, pMirrored2, line2Start, line2End) ?: continue
                if (!isPointOnSegment(r2, line2Start, line2End)) continue

                // Check obstructions
                val ignored = listOf(targetBall.id, cueBall.id)
                if (isPathBlocked(targetBall.position, r1, allBalls, ignored, ballR)) continue
                if (isPathBlocked(r1, r2, allBalls, ignored, ballR)) continue
                if (isPathBlocked(r2, pocket.center, allBalls, ignored, ballR)) continue

                val objLaunchDir = (r1 - targetBall.position).normalize()
                val ghostDist = (cueBall.radius + targetBall.radius) * calibration.ghostRadiusScale.coerceIn(0.88f, 1.12f)
                val ghostBallPos = targetBall.position - objLaunchDir * ghostDist
                val cueAimVec = (ghostBallPos - cueBall.position).normalize()
                if (isPathBlocked(cueBall.position, ghostBallPos, allBalls, ignored, cueBall.radius)) continue

                val totalDist = targetBall.position.distanceTo(r1) + r1.distanceTo(r2) + r2.distanceTo(pocket.center)
                val difficulty = calculateBankDifficulty(totalDist, 2, 0.7f)
                val probability = (1.0f - difficulty).coerceIn(0.05f, 0.85f)

                routes.add(
                    BankShotRoute(
                        targetBallId = targetBall.id,
                        pocket = pocket.location,
                        rails = listOf(c1.rail, c2.rail),
                        waypoints = listOf(targetBall.position, r1, r2, pocket.center),
                        reboundPoints = listOf(r1, r2),
                        requiredCueAngle = Math.toDegrees(atan2(cueAimVec.y.toDouble(), cueAimVec.x.toDouble())).toFloat(),
                        difficulty = difficulty,
                        probability = probability,
                        description = "2-Rail Double Bank via ${c1.rail.displayName} -> ${c2.rail.displayName}"
                    )
                )
            }
        }
        return routes
    }

    /**
     * Calculates 3-rail banks (e.g. Z-bank or around the table).
     */
    private fun calculateThreeRailBanks(
        targetBall: Ball,
        pocket: Pocket,
        cushions: List<CushionSegment>,
        cueBall: Ball,
        allBalls: List<Ball>,
        bounds: TableBounds
    ): List<BankShotRoute> {
        val routes = mutableListOf<BankShotRoute>()
        val ballR = targetBall.radius
        val effectiveInset = (ballR + calibration.cushionInsetOffset).coerceIn(2f, ballR * 2.2f)
        // Return top viable theoretical 3-rail paths
        for (c1 in cushions) {
            for (c2 in cushions) {
                if (c1.rail == c2.rail) continue
                for (c3 in cushions) {
                    if (c2.rail == c3.rail) continue
                    val l1s = c1.start + c1.normal * effectiveInset
                    val l1e = c1.end + c1.normal * effectiveInset
                    val l2s = c2.start + c2.normal * effectiveInset
                    val l2e = c2.end + c2.normal * effectiveInset
                    val l3s = c3.start + c3.normal * effectiveInset
                    val l3e = c3.end + c3.normal * effectiveInset

                    val p3 = reflectPointAcrossLine(pocket.center, l3s, l3e)
                    val p2 = reflectPointAcrossLine(p3, l2s, l2e)
                    val p1 = reflectPointAcrossLine(p2, l1s, l1e)

                    val r1 = lineIntersection(targetBall.position, p1, l1s, l1e) ?: continue
                    if (!isPointOnSegment(r1, l1s, l1e)) continue

                    val r2 = lineIntersection(r1, p2, l2s, l2e) ?: continue
                    if (!isPointOnSegment(r2, l2s, l2e)) continue

                    val r3 = lineIntersection(r2, p3, l3s, l3e) ?: continue
                    if (!isPointOnSegment(r3, l3s, l3e)) continue

                    val ignored = listOf(targetBall.id, cueBall.id)
                    if (isPathBlocked(targetBall.position, r1, allBalls, ignored, ballR)) continue
                    if (isPathBlocked(r1, r2, allBalls, ignored, ballR)) continue
                    if (isPathBlocked(r2, r3, allBalls, ignored, ballR)) continue
                    if (isPathBlocked(r3, pocket.center, allBalls, ignored, ballR)) continue

                    val objLaunchDir = (r1 - targetBall.position).normalize()
                    val ghostDist = (cueBall.radius + targetBall.radius) * calibration.ghostRadiusScale.coerceIn(0.88f, 1.12f)
                    val ghostPos = targetBall.position - objLaunchDir * ghostDist
                    val cueAim = (ghostPos - cueBall.position).normalize()

                    val totalDist = targetBall.position.distanceTo(r1) + r1.distanceTo(r2) + r2.distanceTo(r3) + r3.distanceTo(pocket.center)
                    val difficulty = calculateBankDifficulty(totalDist, 3, 0.5f)
                    val probability = (1.0f - difficulty).coerceIn(0.05f, 0.70f)

                    routes.add(
                        BankShotRoute(
                            targetBallId = targetBall.id,
                            pocket = pocket.location,
                            rails = listOf(c1.rail, c2.rail, c3.rail),
                            waypoints = listOf(targetBall.position, r1, r2, r3, pocket.center),
                            reboundPoints = listOf(r1, r2, r3),
                            requiredCueAngle = Math.toDegrees(atan2(cueAim.y.toDouble(), cueAim.x.toDouble())).toFloat(),
                            difficulty = difficulty,
                            probability = probability,
                            description = "3-Rail Bank (${c1.rail.displayName} -> ${c2.rail.displayName} -> ${c3.rail.displayName})"
                        )
                    )
                    if (routes.size >= 4) return routes
                }
            }
        }
        return routes
    }

    /**
     * Reflects a target point across a cushion line accounting for bounceAngleFactor:
     * tan(beta) = k * tan(alpha) => virtual perpendicular distance across rail is d_target / k.
     */
    private fun reflectPointAcrossLine(pt: Point2D, l1: Point2D, l2: Point2D): Point2D {
        val dx = l2.x - l1.x
        val dy = l2.y - l1.y
        val a = dy
        val b = -dx
        val c = dx * l1.y - dy * l1.x
        val denom = (a * a + b * b).coerceAtLeast(1e-6f)
        val k = calibration.bounceAngleFactor.coerceIn(0.75f, 1.25f)
        val factor = -(1f + (1f / k)) * (a * pt.x + b * pt.y + c) / denom
        return Point2D(pt.x + factor * a, pt.y + factor * b)
    }

    private fun lineIntersection(p1: Point2D, p2: Point2D, p3: Point2D, p4: Point2D): Point2D? {
        val d = (p1.x - p2.x) * (p3.y - p4.y) - (p1.y - p2.y) * (p3.x - p4.x)
        if (abs(d) < 0.0001f) return null
        val t = ((p1.x - p3.x) * (p3.y - p4.y) - (p1.y - p3.y) * (p3.x - p4.x)) / d
        return Point2D(p1.x + t * (p2.x - p1.x), p1.y + t * (p2.y - p1.y))
    }

    private fun isPointOnSegment(pt: Point2D, s1: Point2D, s2: Point2D): Boolean {
        val minX = minOf(s1.x, s2.x) - 1f
        val maxX = maxOf(s1.x, s2.x) + 1f
        val minY = minOf(s1.y, s2.y) - 1f
        val maxY = maxOf(s1.y, s2.y) + 1f
        return pt.x in minX..maxX && pt.y in minY..maxY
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

        val rSum = radius * 2f

        for (b in balls) {
            if (b.id in ignoredBallIds || b.inPocket) continue
            val toB = b.position - from
            val proj = toB.dot(dir)
            if (proj > 5f && proj < segLen - 5f) {
                val perpDistSq = toB.lengthSquared() - (proj * proj)
                if (perpDistSq < rSum * rSum) {
                    return true
                }
            }
        }
        return false
    }

    private fun calculateBankDifficulty(distance: Float, rails: Int, cosIncidence: Float): Float {
        val distPenalty = (distance / 2400f).coerceIn(0.1f, 0.5f)
        val railPenalty = rails * 0.18f
        val anglePenalty = ((1f - cosIncidence) * 0.25f).coerceIn(0f, 0.3f)
        return (distPenalty + railPenalty + anglePenalty).coerceIn(0.15f, 0.95f)
    }
}
