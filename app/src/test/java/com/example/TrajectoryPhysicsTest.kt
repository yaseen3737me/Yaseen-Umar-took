package com.example

import com.example.model.Ball
import com.example.model.CushionSegment
import com.example.model.Pocket
import com.example.model.PocketLocation
import com.example.model.Point2D
import com.example.model.Rail
import com.example.model.SpinParameters
import com.example.model.TableBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

/**
 * Unit tests for 8BP Trajectory and Physics Engine:
 * - 2D Collision geometry
 * - Cushion reflections
 * - Multi-rail bank reflections
 * - Rolling friction stopping distances
 * - Pocket detection
 */
class TrajectoryPhysicsTest {

    private lateinit var physicsEngine: PhysicsEngine
    private lateinit var trajectoryEngine: TrajectoryPredictionEngine
    private lateinit var bankCalculator: BankShotCalculator

    @Before
    fun setup() {
        physicsEngine = PhysicsEngine()
        trajectoryEngine = TrajectoryPredictionEngine(physicsEngine)
        bankCalculator = BankShotCalculator(physicsEngine)
    }

    @Test
    fun testVectorMath() {
        val p1 = Point2D(3f, 4f)
        assertEquals(5f, p1.length(), 0.001f)

        val normalized = p1.normalize()
        assertEquals(0.6f, normalized.x, 0.001f)
        assertEquals(0.8f, normalized.y, 0.001f)

        val p2 = Point2D(0f, 4f)
        assertEquals(3f, p1.distanceTo(p2), 0.001f)

        // Dot product of orthogonal vectors is zero
        val vX = Point2D(1f, 0f)
        val vY = Point2D(0f, 1f)
        assertEquals(0f, vX.dot(vY), 0.001f)
    }

    @Test
    fun testBallToBallHeadOnCollision() {
        // Cue ball moving right along X axis hitting stationary ball head-on
        val cuePos = Point2D(100f, 200f)
        val cueVel = Point2D(500f, 0f)
        val objPos = Point2D(128f, 200f) // directly ahead

        val (newCueVel, newObjVel) = physicsEngine.resolveBallCollision(
            cuePos = cuePos,
            cueVel = cueVel,
            objPos = objPos,
            spin = SpinParameters(),
            restitution = 1.0f // perfectly elastic
        )

        // In head-on elastic collision of equal mass, momentum is completely transferred to object ball
        assertTrue("Object ball should move forward along X", newObjVel.x > 450f)
        assertEquals("Object ball Y velocity should be near zero", 0f, newObjVel.y, 0.01f)
        assertTrue("Cue ball should come to nearly complete stop along normal", abs(newCueVel.x) < 30f)
    }

    @Test
    fun testCushionReflectionAngle() {
        // Ball approaching top cushion at 45 degree angle
        // Cushion normal is (0, 1) pointing down
        val incomingVel = Point2D(300f, -300f)
        val topCushionNormal = Point2D(0f, 1f)

        val reflectedVel = physicsEngine.resolveCushionReflection(
            vel = incomingVel,
            cushionNormal = topCushionNormal,
            spin = SpinParameters(),
            restitution = 1.0f
        )

        // X velocity should be preserved in direction (positive)
        assertTrue("X velocity should remain positive", reflectedVel.x > 0f)
        // Y velocity should be reversed (downward positive)
        assertTrue("Y velocity should become positive (reflected)", reflectedVel.y > 0f)
    }

    @Test
    fun testOneRailBankGeometricReflection() {
        val bounds = TableBounds(100f, 100f, 900f, 500f)
        val targetBall = Ball(2, Point2D(300f, 200f), radius = 14f)
        val cueBall = Ball(1, Point2D(200f, 250f), radius = 14f, isCueBall = true)
        val pocket = Pocket(PocketLocation.BOTTOM_RIGHT, Point2D(880f, 480f), 25f)
        val topCushion = CushionSegment(Rail.TOP_LEFT, Point2D(120f, 100f), Point2D(480f, 100f), Point2D(0f, 1f))

        val bankRoute = bankCalculator.calculateOneRailBank(
            targetBall = targetBall,
            pocket = pocket,
            cushion = topCushion,
            cueBall = cueBall,
            allBalls = listOf(cueBall, targetBall),
            bounds = bounds
        )

        // Route should have valid bounce point on rail
        if (bankRoute != null) {
            assertEquals(1, bankRoute.reboundPoints.size)
            val bounceY = bankRoute.reboundPoints[0].y
            // Bounce point should be near top cushion y (100 + radius)
            assertTrue("Bounce Y should align with cushion", bounceY in 95f..125f)
        }
    }

    @Test
    fun testStoppingDistanceCalculation() {
        val speed = 1000f
        val friction = 0.025f
        val stopDist = physicsEngine.calculateStoppingDistance(speed, friction)

        assertTrue("Stopping distance must be positive", stopDist > 0f)
        // Halving friction should double stopping distance
        val lowFrictionDist = physicsEngine.calculateStoppingDistance(speed, friction / 2f)
        assertEquals(stopDist * 2f, lowFrictionDist, 1.0f)
    }

    @Test
    fun testPocketCaptureCheck() {
        val pockets = listOf(
            Pocket(PocketLocation.TOP_LEFT, Point2D(100f, 100f), 30f)
        )
        val insidePos = Point2D(110f, 110f)
        val outsidePos = Point2D(300f, 300f)

        val hit = physicsEngine.checkPocket(insidePos, pockets)
        assertNotNull("Should detect position inside pocket", hit)
        assertEquals(PocketLocation.TOP_LEFT, hit?.location)

        val miss = physicsEngine.checkPocket(outsidePos, pockets)
        assertEquals(null, miss)
    }

    @Test
    fun testTrajectoryPredictionExecution() {
        val cue = Ball(1, Point2D(200f, 250f), radius = 14f, isCueBall = true)
        val target = Ball(2, Point2D(400f, 250f), radius = 14f)
        val allBalls = listOf(cue, target)

        val result = trajectoryEngine.predictShot(
            cueBall = cue,
            aimDirection = Point2D(1f, 0f), // straight right
            shotForce = 0.8f,
            allBalls = allBalls,
            tableBounds = TableBounds(100f, 100f, 900f, 500f)
        )

        assertTrue("Cue path must contain multiple points", result.cueBallPath.size >= 2)
        assertTrue("Collision should be detected", result.collisionPoints.isNotEmpty())
        assertEquals(target.id, result.collisionPoints.first().ball2Id)
        assertTrue("Object ball path must be generated", result.objectBallPath.size >= 2)
    }

    @Test
    fun testTrainedCushionBounceAngleAndRailDepth() {
        val bounds = TableBounds(100f, 100f, 900f, 500f)
        val cue = Ball(1, Point2D(300f, 250f), radius = 14f, isCueBall = true)
        val aimDir = Point2D.fromAngle(315f) // Up-right into top cushion

        // 1. Default bounce (1.00)
        val defaultCalib = com.example.model.CalibrationData(
            tableBounds = bounds,
            bounceAngleFactor = 1.00f,
            cushionInsetOffset = 0f
        )
        physicsEngine.updateCalibration(defaultCalib)
        trajectoryEngine.updateCalibration(defaultCalib)
        val defaultRes = trajectoryEngine.predictShot(cue, aimDir, 0.9f, SpinParameters(), listOf(cue), bounds)

        // 2. Trained wider bounce (1.18) and deeper rail (+4px)
        val trainedCalib = defaultCalib.copy(
            bounceAngleFactor = 1.18f,
            cushionInsetOffset = 4f
        )
        physicsEngine.updateCalibration(trainedCalib)
        trajectoryEngine.updateCalibration(trainedCalib)
        val trainedRes = trajectoryEngine.predictShot(cue, aimDir, 0.9f, SpinParameters(), listOf(cue), bounds)

        assertTrue(defaultRes.cueBallPath.size >= 3)
        assertTrue(trainedRes.cueBallPath.size >= 3)

        // Deeper rail offset (+4px) shifts top cushion bounce vertex downward by 4px
        val bounceYDefault = defaultRes.cueBallPath[1].y
        val bounceYTrained = trainedRes.cueBallPath[1].y
        assertEquals(bounceYDefault + 4f, bounceYTrained, 0.5f)

        // Wider bounce angle factor (1.18) produces a flatter (smaller dy/dx) rebound ray
        val reboundDefault = (defaultRes.cueBallPath[2] - defaultRes.cueBallPath[1]).normalize()
        val reboundTrained = (trainedRes.cueBallPath[2] - trainedRes.cueBallPath[1]).normalize()
        assertTrue("Wider bounceAngleFactor should increase horizontal component", reboundTrained.x > reboundDefault.x)
    }

    @Test
    fun testTrainedCollisionThrowAndNativeStubOverride() {
        val bounds = TableBounds(100f, 100f, 900f, 500f)
        val cue = Ball(1, Point2D(200f, 260f), radius = 14f, isCueBall = true)
        val target = Ball(2, Point2D(360f, 250f), radius = 14f)
        val allBalls = listOf(cue, target)
        val aimDir = Point2D(1f, 0f)

        // Override object ball angle using native 8BP target stub (e.g., -15 degrees = 345 deg)
        val resStub = trajectoryEngine.predictShot(
            cueBall = cue,
            aimDirection = aimDir,
            shotForce = 0.85f,
            allBalls = allBalls,
            tableBounds = bounds,
            overrideObjectBallAngle = 345f
        )
        assertTrue(resStub.objectBallPath.size >= 2)
        val objAngleStub = ((resStub.objectBallPath[0].angleTo(resStub.objectBallPath[1]) % 360f) + 360f) % 360f
        assertEquals(345f, objAngleStub, 1.0f)

        // Apply +4 degrees trained collision throw on top
        val throwCalib = com.example.model.CalibrationData(
            tableBounds = bounds,
            collisionThrowDegrees = 4f
        )
        physicsEngine.updateCalibration(throwCalib)
        trajectoryEngine.updateCalibration(throwCalib)
        val resTrainedThrow = trajectoryEngine.predictShot(
            cueBall = cue,
            aimDirection = aimDir,
            shotForce = 0.85f,
            allBalls = allBalls,
            tableBounds = bounds,
            overrideObjectBallAngle = 345f
        )
        val objAngleThrown = ((resTrainedThrow.objectBallPath[0].angleTo(resTrainedThrow.objectBallPath[1]) % 360f) + 360f) % 360f
        assertEquals(349f, objAngleThrown, 1.0f)
    }
}
