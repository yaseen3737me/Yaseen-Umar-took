package com.example

import com.example.model.Ball
import com.example.model.CalibrationData
import com.example.model.CollisionPoint
import com.example.model.CushionSegment
import com.example.model.HitType
import com.example.model.PathSegment
import com.example.model.PathTree
import com.example.model.Pocket
import com.example.model.PocketLocation
import com.example.model.Point2D
import com.example.model.RaycastHit
import com.example.model.SpinParameters
import com.example.model.TableBounds
import com.example.model.TrajectoryResult
import com.example.model.Vector2D
import kotlin.math.acos
import kotlin.math.max

/**
 * High-Performance Multi-Bounce Trajectory Prediction Engine for 8 Ball Pool.
 *
 * Implements a recursive multi-bounce search tree supporting 4 to 6 cascade bounces:
 * - Quadratic ray-circle intersection for ghost ball evaluation.
 * - 2D impulse conservation and 90-degree cut angle separation.
 * - Asymmetric cushion restitution and tangential rail cloth friction.
 * - Multi-ball combo & carom trajectory branching.
 * - Pocket sink capture detection.
 */
class TrajectoryPredictionEngine(
    private val physicsEngine: PhysicsEngine,
    private var calibration: CalibrationData = CalibrationData(
        tableBounds = TableBounds(100f, 100f, 900f, 500f)
    )
) {
    fun updateCalibration(newCalibration: CalibrationData) {
        this.calibration = newCalibration
        physicsEngine.updateCalibration(newCalibration)
    }

    /**
     * Executes the multi-bounce prediction tree, generating deterministic trajectories
     * for the cue ball, struck target ball, and secondary combination routes.
     */
    fun predictShotTrajectory(
        cueBall: Ball,
        aimDirection: Vector2D,
        shotForce: Float = 0.75f,
        spin: SpinParameters = SpinParameters(),
        allBalls: List<Ball>,
        tableBounds: TableBounds = calibration.tableBounds,
        maxDepth: Int = 5,
        overrideObjectBallAngle: Float? = null
    ): PathTree {
        val pathTree = PathTree()
        val pockets = physicsEngine.createPockets(tableBounds, calibration.pocketRadius)
        val cushions = physicsEngine.createCushionSegments(tableBounds, calibration.pocketRadius)

        val normAim = aimDirection.normalized()
        val initialSpeed = shotForce.coerceIn(0.05f, 1.0f) * 1900f * calibration.forceMultiplier

        pathTree.primaryCuePath.add(cueBall.position)

        // Trace Cue Ball Cascade (Raycasting against cushions and balls)
        var currentOrigin = cueBall.position
        var currentVel = normAim * initialSpeed
        var remainingEnergyDist = 3200f

        for (depth in 1..maxDepth) {
            if (remainingEnergyDist <= 10f) break
            val currentDir = currentVel.normalized()
            if (currentDir.magnitudeSq() < 0.001f) break

            // 1. Raycast against unpocketed balls
            val ballHit = physicsEngine.raycastBalls(
                origin = currentOrigin,
                direction = currentDir,
                maxDistance = remainingEnergyDist,
                movingBallRadius = cueBall.radius,
                otherBalls = allBalls,
                movingBallId = cueBall.id
            )

            // 2. Raycast against cushions
            val cushionHit = physicsEngine.raycastCushions(
                origin = currentOrigin,
                direction = currentDir,
                maxDistance = remainingEnergyDist,
                ballRadius = cueBall.radius,
                cushions = cushions
            )

            // 3. Check pocket capture for cue ball (scratch)
            val pocketHit = findPocketAlongRay(currentOrigin, currentDir, remainingEnergyDist, pockets)

            val distBall = ballHit?.hitDistance ?: Float.MAX_VALUE
            val distCushion = cushionHit?.hitDistance ?: Float.MAX_VALUE
            val distPocket = pocketHit?.second?.let { currentOrigin.distanceTo(it) } ?: Float.MAX_VALUE

            // Determine earliest obstacle
            if (ballHit != null && distBall < distCushion && distBall < distPocket) {
                val targetBall = allBalls[ballHit.targetBallIndex]
                val effectiveNormal = if (depth == 1 && overrideObjectBallAngle != null) {
                    Vector2D.fromAngle(overrideObjectBallAngle).normalized()
                } else {
                    ballHit.normal
                }
                val combinedR = (cueBall.radius + targetBall.radius) * calibration.ghostRadiusScale.coerceIn(0.88f, 1.12f)
                val impactPos = if (depth == 1 && overrideObjectBallAngle != null) {
                    clampPointToTableBounds(targetBall.position - (effectiveNormal * combinedR), tableBounds)
                } else {
                    ballHit.point
                }

                pathTree.primaryCuePath.add(impactPos)
                pathTree.ghostBallPosition = impactPos

                pathTree.collisionPoints.add(
                    CollisionPoint(
                        position = impactPos,
                        ball1Id = cueBall.id,
                        ball2Id = targetBall.id,
                        isCushion = false
                    )
                )

                // Resolve 2D impulse collision
                val (deflectedCueVel, targetBallVel) = physicsEngine.resolveBallCollision(
                    cuePos = impactPos,
                    cueVel = currentVel,
                    objPos = targetBall.position,
                    spin = spin
                )

                pathTree.segments.add(
                    PathSegment(
                        start = currentOrigin,
                        end = impactPos,
                        hitType = HitType.BALL,
                        ghostBallPos = impactPos,
                        normal = effectiveNormal,
                        tangent = Vector2D(-effectiveNormal.y, effectiveNormal.x)
                    )
                )

                // Branch A: Trace Object Ball Trajectory (up to 4 cushion bounces / combos / pocket)
                traceObjectBallCascade(
                    startPos = targetBall.position,
                    startVel = targetBallVel,
                    radius = targetBall.radius,
                    targetBallId = targetBall.id,
                    allBalls = allBalls,
                    cushions = cushions,
                    pockets = pockets,
                    tableBounds = tableBounds,
                    pathTree = pathTree,
                    maxBounces = 4
                )

                // Branch B: Continue Cue Ball Deflection (concise tangent indicator inside table bounds)
                currentOrigin = impactPos
                currentVel = deflectedCueVel

                traceCueDeflectionCascade(
                    startPos = currentOrigin,
                    startVel = currentVel,
                    radius = cueBall.radius,
                    targetBallId = targetBall.id,
                    allBalls = allBalls,
                    spin = spin,
                    cushions = cushions,
                    pockets = pockets,
                    tableBounds = tableBounds,
                    pathTree = pathTree,
                    maxBounces = 1
                )
                break
            } else if (cushionHit != null && distCushion < distPocket) {
                // Cushion Rail Rebound
                val hitPt = clampPointToTableBounds(cushionHit.point, tableBounds)
                pathTree.primaryCuePath.add(hitPt)
                pathTree.cushionHits.add(hitPt)

                val seg = cushionHit.targetCushion!!
                pathTree.collisionPoints.add(
                    CollisionPoint(
                        position = hitPt,
                        ball1Id = cueBall.id,
                        isCushion = true,
                        rail = seg.rail
                    )
                )

                pathTree.segments.add(
                    PathSegment(
                        start = currentOrigin,
                        end = hitPt,
                        hitType = HitType.CUSHION,
                        normal = seg.normal
                    )
                )

                currentVel = physicsEngine.resolveCushionReflection(
                    vel = currentVel,
                    cushionNormal = seg.normal,
                    spin = spin,
                    restitution = seg.restitution,
                    friction = seg.friction
                )
                currentOrigin = hitPt
                remainingEnergyDist -= distCushion
            } else if (pocketHit != null) {
                // Scratch into pocket
                val pPt = clampPointToTableBounds(pocketHit.second, tableBounds)
                pathTree.primaryCuePath.add(pPt)
                pathTree.segments.add(
                    PathSegment(
                        start = currentOrigin,
                        end = pPt,
                        hitType = HitType.POCKET
                    )
                )
                if (pathTree.pottedBallId == null) {
                    pathTree.pottedBallId = cueBall.id
                    pathTree.targetPocket = pocketHit.first.location
                }
                break
            } else {
                // Clip ray strictly to tableBounds so it never escapes outside the table borders
                val endPt = clipRayToTableBounds(currentOrigin, currentDir, remainingEnergyDist, tableBounds)
                pathTree.primaryCuePath.add(endPt)
                pathTree.segments.add(
                    PathSegment(
                        start = currentOrigin,
                        end = endPt,
                        hitType = HitType.NONE
                    )
                )
                break
            }
        }

        return pathTree
    }

    /**
     * Backward-compatible predictShot API returning standard TrajectoryResult.
     */
    fun predictShot(
        cueBall: Ball,
        aimDirection: Vector2D,
        shotForce: Float = 0.75f,
        spin: SpinParameters = SpinParameters(),
        allBalls: List<Ball>,
        tableBounds: TableBounds = calibration.tableBounds,
        overrideObjectBallAngle: Float? = null
    ): TrajectoryResult {
        val pathTree = predictShotTrajectory(
            cueBall = cueBall,
            aimDirection = aimDirection,
            shotForce = shotForce,
            spin = spin,
            allBalls = allBalls,
            tableBounds = tableBounds,
            maxDepth = 5,
            overrideObjectBallAngle = overrideObjectBallAngle
        )

        val cuePath = pathTree.primaryCuePath
        val objPath = pathTree.objectBallPath
        val cueRest = cuePath.lastOrNull() ?: cueBall.position
        val objRest = objPath.lastOrNull()

        // Calculate cut angle
        val cutAngleDeg = if (cuePath.size >= 2 && objPath.size >= 2) {
            val cueAim = (cuePath[1] - cuePath[0]).normalized()
            val objAim = (objPath[1] - objPath[0]).normalized()
            val dot = cueAim.dot(objAim).coerceIn(-1f, 1f)
            Math.toDegrees(acos(dot.toDouble())).toFloat()
        } else 0f

        val distToImpact = if (cuePath.size >= 2) cuePath[0].distanceTo(cuePath[1]) else 0f
        val objDist = if (objPath.size >= 2) objPath[0].distanceTo(objPath.last()) else 0f

        return TrajectoryResult(
            cueBallPath = cuePath,
            objectBallPath = objPath,
            secondaryPaths = pathTree.secondaryPaths,
            collisionPoints = pathTree.collisionPoints,
            cushionHits = pathTree.cushionHits,
            pocketedBallId = pathTree.pottedBallId,
            targetPocket = pathTree.targetPocket,
            cueBallFinalRest = cueRest,
            objectBallFinalRest = objRest,
            confidence = computeConfidence(distToImpact, cutAngleDeg),
            cutAngleDegrees = cutAngleDeg,
            travelDistance = distToImpact + objDist,
            pathTree = pathTree
        )
    }

    /**
     * Traces the object ball multi-bounce path including cushion banks, combination shots,
     * and pocket scoring.
     */
    private fun traceObjectBallCascade(
        startPos: Vector2D,
        startVel: Vector2D,
        radius: Float,
        targetBallId: Int,
        allBalls: List<Ball>,
        cushions: List<CushionSegment>,
        pockets: List<Pocket>,
        tableBounds: TableBounds,
        pathTree: PathTree,
        maxBounces: Int
    ) {
        pathTree.objectBallPath.add(clampPointToTableBounds(startPos, tableBounds))
        var currPos = startPos
        var currVel = startVel
        var remainingDist = max(currVel.magnitude() * 0.95f, 2400f)

        for (bounce in 0 until maxBounces) {
            if (remainingDist <= 10f) break
            val dir = currVel.normalized()
            if (dir.magnitudeSq() < 0.001f) break

            // Check pocket capture
            val pocketHit = findPocketAlongRay(currPos, dir, remainingDist, pockets)
            val cushionHit = physicsEngine.raycastCushions(currPos, dir, remainingDist, radius, cushions)

            // Check combination collision with another ball
            val candidateBalls = allBalls.filter {
                it.id != targetBallId && !it.isCueBall && !it.isPocketed
            }
            val comboHit = physicsEngine.raycastBalls(
                origin = currPos,
                direction = dir,
                maxDistance = remainingDist,
                movingBallRadius = radius,
                otherBalls = candidateBalls,
                movingBallId = targetBallId
            )

            val distPocket = pocketHit?.second?.let { currPos.distanceTo(it) } ?: Float.MAX_VALUE
            val distCushion = cushionHit?.hitDistance ?: Float.MAX_VALUE
            val distCombo = comboHit?.hitDistance ?: Float.MAX_VALUE

            // 1. Combo Ball-to-Ball collision
            if (comboHit != null && distCombo < distPocket && distCombo < distCushion) {
                val secondBall = candidateBalls[comboHit.targetBallIndex]
                val impactPos = clampPointToTableBounds(comboHit.point, tableBounds)
                pathTree.objectBallPath.add(impactPos)
                pathTree.collisionPoints.add(CollisionPoint(impactPos, targetBallId, secondBall.id))

                val (newPrimaryVel, secondBallVel) = physicsEngine.resolveBallCollision(
                    cuePos = impactPos,
                    cueVel = currVel,
                    objPos = secondBall.position
                )

                // Secondary combo line (strictly bounded inside tableBounds)
                val secondBallPath = mutableListOf<Vector2D>()
                secondBallPath.add(clampPointToTableBounds(secondBall.position, tableBounds))
                val secondDir = secondBallVel.normalized()

                if (secondDir.magnitudeSq() > 0.001f) {
                    val comboPocketHit = findPocketAlongRay(secondBall.position, secondDir, 1800f, pockets)
                    val comboCushion = physicsEngine.raycastCushions(secondBall.position, secondDir, 1800f, secondBall.radius, cushions)
                    val dP = comboPocketHit?.second?.let { secondBall.position.distanceTo(it) } ?: Float.MAX_VALUE
                    val dC = comboCushion?.hitDistance ?: Float.MAX_VALUE

                    if (comboPocketHit != null && dP <= dC) {
                        secondBallPath.add(clampPointToTableBounds(comboPocketHit.second, tableBounds))
                        if (pathTree.pottedBallId == null) {
                            pathTree.pottedBallId = secondBall.id
                            pathTree.targetPocket = comboPocketHit.first.location
                        }
                    } else if (comboCushion != null) {
                        val cPt = clampPointToTableBounds(comboCushion.point, tableBounds)
                        secondBallPath.add(cPt)
                        val reflected = physicsEngine.resolveCushionReflection(secondBallVel, comboCushion.normal).normalized()
                        if (reflected.magnitudeSq() > 0.001f) {
                            secondBallPath.add(clipRayToTableBounds(cPt, reflected, 360f, tableBounds))
                        }
                    } else {
                        secondBallPath.add(clipRayToTableBounds(secondBall.position, secondDir, 500f, tableBounds))
                    }
                }

                if (secondBallPath.size >= 2) {
                    pathTree.secondaryPaths.add(secondBallPath)
                }

                currPos = impactPos
                currVel = newPrimaryVel
                remainingDist -= distCombo
                continue
            }

            // 2. Direct Pocket Sink
            if (pocketHit != null && distPocket <= distCushion * 1.05f) {
                pathTree.objectBallPath.add(clampPointToTableBounds(pocketHit.second, tableBounds))
                if (pathTree.pottedBallId == null) {
                    pathTree.pottedBallId = targetBallId
                    pathTree.targetPocket = pocketHit.first.location
                }
                return
            }

            // 3. Cushion Bank Bounce
            if (cushionHit != null) {
                val hitPt = clampPointToTableBounds(cushionHit.point, tableBounds)
                pathTree.objectBallPath.add(hitPt)
                pathTree.cushionHits.add(hitPt)

                val seg = cushionHit.targetCushion!!
                currVel = physicsEngine.resolveCushionReflection(
                    vel = currVel,
                    cushionNormal = seg.normal,
                    restitution = seg.restitution,
                    friction = seg.friction
                )
                currPos = hitPt
                remainingDist -= distCushion
            } else {
                pathTree.objectBallPath.add(clipRayToTableBounds(currPos, dir, remainingDist, tableBounds))
                return
            }
        }
    }

    /**
     * Traces the cue ball deflection tangent after striking an object ball.
     * Kept concise and strictly clipped to tableBounds so it never produces stray blue lines outside the table.
     */
    private fun traceCueDeflectionCascade(
        startPos: Vector2D,
        startVel: Vector2D,
        radius: Float,
        targetBallId: Int,
        allBalls: List<Ball>,
        spin: SpinParameters,
        cushions: List<CushionSegment>,
        pockets: List<Pocket>,
        tableBounds: TableBounds,
        pathTree: PathTree,
        maxBounces: Int
    ) {
        var currPos = startPos
        var currVel = startVel
        var remainingDist = (currVel.magnitude() * 0.25f).coerceIn(180f, 340f)

        for (bounce in 0 until maxBounces) {
            if (remainingDist <= 10f) break
            val dir = currVel.normalized()
            if (dir.magnitudeSq() < 0.001f) break

            val pocketHit = findPocketAlongRay(currPos, dir, remainingDist, pockets)
            val cushionHit = physicsEngine.raycastCushions(currPos, dir, remainingDist, radius, cushions)
            val otherBalls = allBalls.filter { !it.isCueBall && it.id != targetBallId && !it.isPocketed }
            val ballHit = physicsEngine.raycastBalls(currPos, dir, remainingDist, radius, otherBalls, 0)

            val dPocket = pocketHit?.second?.let { currPos.distanceTo(it) } ?: Float.MAX_VALUE
            val dCushion = cushionHit?.hitDistance ?: Float.MAX_VALUE
            val dBall = ballHit?.hitDistance ?: Float.MAX_VALUE

            if (ballHit != null && dBall <= dPocket && dBall <= dCushion) {
                pathTree.primaryCuePath.add(clampPointToTableBounds(ballHit.point, tableBounds))
                return
            }

            if (pocketHit != null && dPocket <= dCushion) {
                pathTree.primaryCuePath.add(clampPointToTableBounds(pocketHit.second, tableBounds))
                if (pathTree.pottedBallId == null) {
                    pathTree.pottedBallId = 0
                    pathTree.targetPocket = pocketHit.first.location
                }
                return
            }

            if (cushionHit != null) {
                val hitPt = clampPointToTableBounds(cushionHit.point, tableBounds)
                pathTree.primaryCuePath.add(hitPt)
                pathTree.cushionHits.add(hitPt)

                val seg = cushionHit.targetCushion!!
                currVel = physicsEngine.resolveCushionReflection(
                    vel = currVel,
                    cushionNormal = seg.normal,
                    spin = spin,
                    restitution = seg.restitution,
                    friction = seg.friction
                )
                currPos = hitPt
                remainingDist -= cushionHit.hitDistance
            } else {
                pathTree.primaryCuePath.add(clipRayToTableBounds(currPos, dir, remainingDist, tableBounds))
                return
            }
        }
    }

    private fun clampPointToTableBounds(pt: Vector2D, bounds: TableBounds): Vector2D {
        if (bounds.width <= 10f || bounds.height <= 10f) return pt
        return Vector2D(
            pt.x.coerceIn(bounds.left, bounds.right),
            pt.y.coerceIn(bounds.top, bounds.bottom)
        )
    }

    private fun clipRayToTableBounds(
        origin: Vector2D,
        dir: Vector2D,
        maxDist: Float,
        bounds: TableBounds
    ): Vector2D {
        if (bounds.width <= 10f || bounds.height <= 10f) return origin + (dir * maxDist)
        val clampedOrigin = clampPointToTableBounds(origin, bounds)
        var tMax = maxDist

        if (dir.x > 1e-4f) {
            val tx = (bounds.right - clampedOrigin.x) / dir.x
            if (tx >= 0f && tx < tMax) tMax = tx
        } else if (dir.x < -1e-4f) {
            val tx = (bounds.left - clampedOrigin.x) / dir.x
            if (tx >= 0f && tx < tMax) tMax = tx
        }

        if (dir.y > 1e-4f) {
            val ty = (bounds.bottom - clampedOrigin.y) / dir.y
            if (ty >= 0f && ty < tMax) tMax = ty
        } else if (dir.y < -1e-4f) {
            val ty = (bounds.top - clampedOrigin.y) / dir.y
            if (ty >= 0f && ty < tMax) tMax = ty
        }

        return clampPointToTableBounds(clampedOrigin + (dir * tMax.coerceAtLeast(0f)), bounds)
    }

    /**
     * Evaluates if a forward ray enters a pocket's drop radius.
     */
    private fun findPocketAlongRay(
        origin: Vector2D,
        direction: Vector2D,
        maxDist: Float,
        pockets: List<Pocket>
    ): Pair<Pocket, Vector2D>? {
        var closestDist = maxDist
        var hitPocket: Pocket? = null

        for (p in pockets) {
            val toP = p.center - origin
            val proj = toP.dot(direction)
            if (proj in 4f..closestDist) {
                val perpSq = toP.magnitudeSq() - (proj * proj)
                val effectiveRadius = p.radius * 1.15f
                if (perpSq <= (effectiveRadius * effectiveRadius)) {
                    closestDist = proj
                    hitPocket = p
                }
            }
        }

        return if (hitPocket != null) Pair(hitPocket, origin + (direction * closestDist)) else null
    }

    private fun computeConfidence(distToImpact: Float, cutAngle: Float): Float {
        val distFactor = (1f - (distToImpact / 2200f)).coerceIn(0.55f, 1.0f)
        val angleFactor = (1f - (cutAngle / 90f) * 0.38f).coerceIn(0.55f, 1.0f)
        return (distFactor * angleFactor).coerceIn(0.55f, 0.99f)
    }
}
