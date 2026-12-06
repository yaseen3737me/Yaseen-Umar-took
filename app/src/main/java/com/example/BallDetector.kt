package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.Ball
import com.example.model.BallType
import com.example.model.Point2D
import com.example.model.TableBounds
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * High-precision 8 Ball Pool ball and live-aim detector.
 *
 * Uses adaptive table-felt HSV learning (so only the actual cloth hue is treated as felt,
 * never rejecting red/orange/green/blue balls or the cue ball's red spin dot), dual concentric
 * solid-disc verification (rejecting hollow target rings and thin cue sticks), 6-pocket exclusion,
 * and sub-degree white aiming line tracking.
 */
class BallDetector {

    private data class FeltProfile(
        val dominantHue: Float,
        val medianSat: Float,
        val medianVal: Float
    )

    /**
     * Detects all balls inside table bounds from a screenshot bitmap.
     */
    fun detectBalls(
        bitmap: Bitmap,
        tableBounds: TableBounds,
        expectedRadius: Float,
        pocketRadius: Float
    ): List<Ball> {
        if (bitmap.isRecycled) return emptyList()
        val width = bitmap.width
        val height = bitmap.height

        val r = expectedRadius.roundToInt().coerceIn(6, 42)
        val rf = r.toFloat()

        // Learn the actual table felt color profile from the interior of tableBounds
        val feltProfile = learnFeltProfile(bitmap, tableBounds)
        val feltHue = feltProfile.dominantHue

        // Inset scan area slightly past outer rail edge while allowing balls frozen against cushions
        val edgePad = max(r - 1, (tableBounds.height * 0.015f).toInt())
        val minX = max(r + 1, (tableBounds.left + edgePad).toInt())
        val maxX = min(width - r - 2, (tableBounds.right - edgePad).toInt())
        val minY = max(r + 1, (tableBounds.top + edgePad).toInt())
        val maxY = min(height - r - 2, (tableBounds.bottom - edgePad).toInt())

        if (maxX <= minX || maxY <= minY) return emptyList()

        // Explicitly define all 6 pocket centers to exclude dark pocket jaws and holes
        val pockets = listOf(
            Point2D(tableBounds.left, tableBounds.top),
            Point2D(tableBounds.centerX, tableBounds.top),
            Point2D(tableBounds.right, tableBounds.top),
            Point2D(tableBounds.left, tableBounds.bottom),
            Point2D(tableBounds.centerX, tableBounds.bottom),
            Point2D(tableBounds.right, tableBounds.bottom)
        )
        val pocketExclusionR = max(pocketRadius * 1.55f, rf * 2.75f)
        val pocketExclusionSq = pocketExclusionR * pocketExclusionR

        val dirs8X = FloatArray(8)
        val dirs8Y = FloatArray(8)
        for (a in 0 until 8) {
            val rad = Math.toRadians(a * 45.0)
            dirs8X[a] = cos(rad).toFloat()
            dirs8Y[a] = sin(rad).toFloat()
        }

        val dirs12X = FloatArray(12)
        val dirs12Y = FloatArray(12)
        for (a in 0 until 12) {
            val rad = Math.toRadians(a * 30.0)
            dirs12X[a] = cos(rad).toFloat()
            dirs12Y[a] = sin(rad).toFloat()
        }

        val innerR1 = max(2f, rf * 0.34f)
        val innerR2 = max(3.5f, rf * 0.62f)
        val outerR = rf * 1.45f

        val scanStep = 2
        val hsv = FloatArray(3)
        val candidateCenters = mutableListOf<Pair<Point2D, Float>>()

        for (cy in minY until maxY step scanStep) {
            for (cx in minX until maxX step scanStep) {
                val pt = Point2D(cx.toFloat(), cy.toFloat())

                // 1. Skip any pixel near the 6 pockets
                if (pockets.any { it.distanceSquaredTo(pt) < pocketExclusionSq }) continue

                // 2. Center pixel must not be table felt
                if (isFeltPixel(bitmap, cx, cy, feltHue, hsv)) continue

                // 3. Inner core check (0.34 * r): Must have 0 felt pixels.
                // Immediately rejects the hollow in-game aiming target circle on the cushion.
                var feltInner1 = 0
                for (a in 0 until 8) {
                    val ix = (cx + innerR1 * dirs8X[a]).roundToInt().coerceIn(0, width - 1)
                    val iy = (cy + innerR1 * dirs8Y[a]).roundToInt().coerceIn(0, height - 1)
                    if (isFeltPixel(bitmap, ix, iy, feltHue, hsv)) {
                        feltInner1++
                        break
                    }
                }
                if (feltInner1 > 0) continue

                // 4. Inner disc check (0.62 * r): At most 1 felt pixel out of 12.
                // Rejects thin linear objects like the wooden cue stick and white aiming line.
                var feltInner2 = 0
                var maxInnerV = 0f
                for (a in 0 until 12) {
                    val ix = (cx + innerR2 * dirs12X[a]).roundToInt().coerceIn(0, width - 1)
                    val iy = (cy + innerR2 * dirs12Y[a]).roundToInt().coerceIn(0, height - 1)
                    val pixel = bitmap.getPixel(ix, iy)
                    Color.colorToHSV(pixel, hsv)
                    if (isFeltHsv(hsv, feltHue)) {
                        feltInner2++
                        if (feltInner2 > 1) break
                    } else if (hsv[2] > maxInnerV) {
                        maxInnerV = hsv[2]
                    }
                }
                if (feltInner2 > 1) continue

                // Center brightness check so pitch-black pocket corners without specular gloss are skipped
                Color.colorToHSV(bitmap.getPixel(cx, cy), hsv)
                if (max(maxInnerV, hsv[2]) < 0.18f) continue

                // 5. Outer surround ring check (1.45 * r): Must be surrounded by table felt on >= 6 of 12 points.
                // Allows balls touching another ball or sitting against a cushion rail.
                var feltOuter = 0
                for (a in 0 until 12) {
                    val ox = (cx + outerR * dirs12X[a]).roundToInt()
                    val oy = (cy + outerR * dirs12Y[a]).roundToInt()
                    if (ox in 0 until width && oy in 0 until height) {
                        if (isFeltPixel(bitmap, ox, oy, feltHue, hsv)) {
                            feltOuter++
                        }
                    }
                }

                val isNearRail = (cx - minX <= r + 4) || (maxX - cx <= r + 4) ||
                    (cy - minY <= r + 4) || (maxY - cy <= r + 4)
                val minRequiredOuter = if (isNearRail) 5 else 6

                if (feltOuter >= minRequiredOuter) {
                    val rawScore = (12 - feltInner2) * 2f + feltOuter.toFloat()
                    candidateCenters.add(Pair(pt, rawScore))
                }
            }
        }

        // Step 2: Cluster plateau candidates, refine centroids via 16-ray circle symmetry, and apply NMS
        val sortedCandidates = candidateCenters.sortedByDescending { it.second }
        val filteredCenters = mutableListOf<Triple<Point2D, Float, Float>>() // (center, confidence, measuredRadius)
        val minBallSeparation = rf * 1.60f

        for ((rawPt, rawScore) in sortedCandidates) {
            if (filteredCenters.any { it.first.distanceTo(rawPt) < minBallSeparation * 0.85f }) continue

            // Average nearby plateau grid points that share a near-peak score to avoid top-left scan-order bias
            var platX = 0f
            var platY = 0f
            var platW = 0f
            val platRadiusSq = (rf * 0.65f) * (rf * 0.65f)
            for ((otherPt, otherScore) in candidateCenters) {
                if (otherScore >= rawScore - 2.5f && rawPt.distanceSquaredTo(otherPt) <= platRadiusSq) {
                    val w = (otherScore - (rawScore - 3.5f)).coerceAtLeast(0.5f)
                    platX += otherPt.x * w
                    platY += otherPt.y * w
                    platW += w
                }
            }
            val seedX = if (platW > 0f) platX / platW else rawPt.x
            val seedY = if (platW > 0f) platY / platW else rawPt.y

            val (refined, measuredR) = refineBallCentroid(
                bitmap = bitmap,
                startX = seedX,
                startY = seedY,
                r = r,
                feltHue = feltHue,
                hsv = hsv
            )
            val tooClose = filteredCenters.any { it.first.distanceTo(refined) < minBallSeparation }
            if (!tooClose) {
                val normConf = (rawScore / 36f).coerceIn(0.70f, 0.99f)
                filteredCenters.add(Triple(refined, normConf, measuredR))
                if (filteredCenters.size >= 20) break
            }
        }

        if (filteredCenters.isEmpty()) return emptyList()

        // Compute consensus ball radius from unoccluded boundary measurements (clamped around expectedRadius)
        val validRadii = filteredCenters.map { it.third }.filter { it in (rf * 0.82f)..(rf * 1.15f) }.sorted()
        val consensusRadius = if (validRadii.size >= 2) {
            (validRadii[validRadii.size / 2] * 0.65f + rf * 0.35f).coerceIn(rf * 0.88f, rf * 1.08f)
        } else {
            rf
        }

        // Step 3: Classify each ball and identify the single true Cue Ball
        data class ClassifiedCandidate(
            val center: Point2D,
            val confidence: Float,
            val classRes: BallClassResult,
            val totalCueScore: Float
        )

        val classified = filteredCenters.map { (center, conf, _) ->
            val cx = center.x.roundToInt().coerceIn(0, width - 1)
            val cy = center.y.roundToInt().coerceIn(0, height - 1)
            val cRes = classifyBallColorAndType(bitmap, cx, cy, r, feltHue)

            // If this ball has substantial white pixels, check if the white aiming line radiates from it
            val aimBonus = if (cRes.whiteRatio >= 0.38f) {
                val maxRay = computeMaxAimRayScore(bitmap, center.x, center.y, consensusRadius, hsv)
                if (maxRay >= 5f) 0.45f else (maxRay / 20f).coerceAtMost(0.25f)
            } else 0f

            ClassifiedCandidate(
                center = center,
                confidence = conf,
                classRes = cRes,
                totalCueScore = cRes.cuePurityScore + aimBonus
            )
        }

        // The true Cue Ball is the candidate with the highest totalCueScore (ivory-white sphere + optional red spin pip + aiming ray)
        val bestCueCandidate = classified
            .filter { it.totalCueScore > 0.22f }
            .maxByOrNull { it.totalCueScore }
            ?: classified.maxByOrNull { it.totalCueScore }

        val detectedBalls = mutableListOf<Ball>()
        var ballIdCounter = 1

        for (item in classified) {
            val isCue = (item === bestCueCandidate)
            val finalType = when {
                isCue -> BallType.CUE
                item.classRes.type == BallType.CUE -> BallType.STRIPE
                else -> item.classRes.type
            }
            val finalNumber = when {
                isCue -> 0
                item.classRes.number == 0 -> 9
                else -> item.classRes.number
            }
            val finalColor = if (isCue) 0xFFFFFFFF.toInt() else item.classRes.colorHex

            detectedBalls.add(
                Ball(
                    id = ballIdCounter++,
                    position = item.center,
                    radius = consensusRadius,
                    type = finalType,
                    number = finalNumber,
                    colorHex = finalColor,
                    confidence = item.confidence,
                    isCueBall = isCue
                )
            )
        }

        return detectedBalls
    }

    /**
     * Learns the dominant table cloth HSV profile directly from the interior of tableBounds.
     */
    private fun learnFeltProfile(bitmap: Bitmap, tableBounds: TableBounds): FeltProfile {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (tableBounds.left + tableBounds.width * 0.06f).toInt().coerceIn(0, w - 1)
        val endX = (tableBounds.right - tableBounds.width * 0.06f).toInt().coerceIn(startX + 1, w)
        val startY = (tableBounds.top + tableBounds.height * 0.08f).toInt().coerceIn(0, h - 1)
        val endY = (tableBounds.bottom - tableBounds.height * 0.08f).toInt().coerceIn(startY + 1, h)

        val stepX = max(4, (endX - startX) / 45)
        val stepY = max(4, (endY - startY) / 28)
        val hueBins = IntArray(36)
        val hsv = FloatArray(3)

        for (y in startY until endY step stepY) {
            for (x in startX until endX step stepX) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                if (hsv[1] > 0.20f && hsv[2] in 0.22f..0.96f) {
                    val bin = (hsv[0].toInt() / 10).coerceIn(0, 35)
                    hueBins[bin]++
                }
            }
        }

        var bestBin = 19 // Default ~195 deg (8BP classic blue/teal cloth)
        var maxCount = 0
        for (b in 0 until 36) {
            if (hueBins[b] > maxCount) {
                maxCount = hueBins[b]
                bestBin = b
            }
        }

        if (maxCount < 10) {
            return FeltProfile(dominantHue = 195f, medianSat = 0.65f, medianVal = 0.72f)
        }

        var sumSin = 0.0
        var sumCos = 0.0
        var satSum = 0f
        var valSum = 0f
        var count = 0

        for (y in startY until endY step stepY) {
            for (x in startX until endX step stepX) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                if (hsv[1] > 0.20f && hsv[2] in 0.22f..0.96f) {
                    val bin = (hsv[0].toInt() / 10).coerceIn(0, 35)
                    val binDiff = abs(bin - bestBin)
                    if (binDiff <= 1 || binDiff == 35) {
                        val rad = Math.toRadians(hsv[0].toDouble())
                        sumSin += sin(rad)
                        sumCos += cos(rad)
                        satSum += hsv[1]
                        valSum += hsv[2]
                        count++
                    }
                }
            }
        }

        val dominantHue = if (count > 0) {
            ((Math.toDegrees(atan2(sumSin, sumCos)).toFloat() + 360f) % 360f)
        } else {
            bestBin * 10f + 5f
        }

        return FeltProfile(
            dominantHue = dominantHue,
            medianSat = if (count > 0) satSum / count else 0.65f,
            medianVal = if (count > 0) valSum / count else 0.72f
        )
    }

    private fun isFeltPixel(bitmap: Bitmap, x: Int, y: Int, feltHue: Float, hsv: FloatArray): Boolean {
        val pixel = bitmap.getPixel(x, y)
        Color.colorToHSV(pixel, hsv)
        return isFeltHsv(hsv, feltHue)
    }

    private fun isFeltHsv(hsv: FloatArray, feltHue: Float): Boolean {
        val h = hsv[0]
        val s = hsv[1]
        val v = hsv[2]
        // Include shadowed blue/teal cloth (v down to 0.08f when saturated with feltHue)
        // so bottom-right ball drop shadows are recognized as felt rather than ball pixels,
        // while keeping hue tolerance tight (<= 13 deg) so Blue #2 / #10 (hue ~215-235) are never eaten.
        if (s < 0.22f || v !in 0.08f..0.98f) return false
        val dh = min(abs(h - feltHue), 360f - abs(h - feltHue))
        return if (v < 0.35f) {
            dh <= 14.5f && s >= 0.24f
        } else {
            dh <= 13.0f
        }
    }

    /**
     * Refines a rough ball center to the exact geometric center of the sphere using:
     * 1. 2-iteration uniform disk centroid with integration radius 1.18 * r (larger than the ball
     *    so the surrounding felt clips the window to the actual ball disk without seed bias).
     * 2. 3-iteration 16-ray Circle-Boundary Opposite-Chord Symmetry Fit, which measures the
     *    felt boundary around 360 degrees and rejects occluded rays (from the ball-in-hand
     *    glove icon, in-game white ghost target circle, or cue stick).
     */
    private fun refineBallCentroid(
        bitmap: Bitmap,
        startX: Float,
        startY: Float,
        r: Int,
        feltHue: Float,
        hsv: FloatArray
    ): Pair<Point2D, Float> {
        val w = bitmap.width
        val h = bitmap.height
        val rf = r.toFloat()

        var cx = startX
        var cy = startY

        // Stage 1: 2-iteration uniform disk centroid over 1.18 * r so the felt boundary clips the ball disk
        val refR = max(5, (rf * 1.18f).roundToInt())
        val refRSq = (refR * refR).toFloat()
        for (iter in 0 until 2) {
            var sumX = 0f
            var sumY = 0f
            var weightSum = 0f

            val cxi = cx.roundToInt()
            val cyi = cy.roundToInt()
            for (dy in -refR..refR) {
                for (dx in -refR..refR) {
                    val dSq = (dx * dx + dy * dy).toFloat()
                    if (dSq > refRSq) continue
                    val px = (cxi + dx).coerceIn(0, w - 1)
                    val py = (cyi + dy).coerceIn(0, h - 1)
                    Color.colorToHSV(bitmap.getPixel(px, py), hsv)
                    if (!isFeltHsv(hsv, feltHue)) {
                        sumX += px
                        sumY += py
                        weightSum += 1f
                    }
                }
            }
            if (weightSum > 0f) {
                cx = sumX / weightSum
                cy = sumY / weightSum
            }
        }

        // Stage 2: 3-iteration 16-ray Circle-Boundary Opposite-Chord Symmetry Fit
        val rayDirsX = FloatArray(16)
        val rayDirsY = FloatArray(16)
        for (a in 0 until 16) {
            val rad = Math.toRadians(a * 22.5)
            rayDirsX[a] = cos(rad).toFloat()
            rayDirsY[a] = sin(rad).toFloat()
        }

        val rayDists = FloatArray(16)
        var measuredRadius = rf

        for (iter in 0 until 3) {
            for (a in 0 until 16) {
                val ux = rayDirsX[a]
                val uy = rayDirsY[a]
                var foundD = -1f
                var d = rf * 0.50f
                val maxD = rf * 1.38f
                while (d <= maxD) {
                    val px1 = (cx + ux * d).roundToInt().coerceIn(0, w - 1)
                    val py1 = (cy + uy * d).roundToInt().coerceIn(0, h - 1)
                    val px2 = (cx + ux * (d + 0.9f)).roundToInt().coerceIn(0, w - 1)
                    val py2 = (cy + uy * (d + 0.9f)).roundToInt().coerceIn(0, h - 1)
                    if (isFeltPixel(bitmap, px1, py1, feltHue, hsv) && isFeltPixel(bitmap, px2, py2, feltHue, hsv)) {
                        foundD = d - 0.30f
                        break
                    }
                    d += 0.30f
                }
                rayDists[a] = if (foundD in (rf * 0.62f)..(rf * 1.26f)) foundD else -1f
            }

            var shiftXSum = 0f
            var shiftYSum = 0f
            var pairWeight = 0f
            val chordRadii = mutableListOf<Float>()

            for (a in 0 until 8) {
                val ux = rayDirsX[a]
                val uy = rayDirsY[a]
                val d1 = rayDists[a]
                val d2 = rayDists[a + 8]
                if (d1 > 0f && d2 > 0f && (d1 + d2) in (rf * 1.58f)..(rf * 2.24f)) {
                    val shift = (d1 - d2) * 0.5f
                    shiftXSum += shift * ux * 2.0f
                    shiftYSum += shift * uy * 2.0f
                    pairWeight += 1.0f
                    chordRadii.add((d1 + d2) * 0.5f)
                } else if (d1 > 0f && abs(d1 - rf) <= rf * 0.25f) {
                    val shift = d1 - rf
                    shiftXSum += shift * ux * 0.65f
                    shiftYSum += shift * uy * 0.65f
                    pairWeight += 0.35f
                } else if (d2 > 0f && abs(d2 - rf) <= rf * 0.25f) {
                    val shift = rf - d2
                    shiftXSum += shift * ux * 0.65f
                    shiftYSum += shift * uy * 0.65f
                    pairWeight += 0.35f
                }
            }

            if (pairWeight >= 1.5f) {
                cx += (shiftXSum / pairWeight).coerceIn(-rf * 0.35f, rf * 0.35f)
                cy += (shiftYSum / pairWeight).coerceIn(-rf * 0.35f, rf * 0.35f)
            }
            if (chordRadii.size >= 3) {
                chordRadii.sort()
                measuredRadius = chordRadii[chordRadii.size / 2]
            }
        }

        return Pair(Point2D(cx, cy), measuredRadius)
    }

    private data class BallClassResult(
        val type: BallType,
        val number: Int,
        val colorHex: Int,
        val whiteRatio: Float,
        val cuePurityScore: Float
    )

    private fun classifyBallColorAndType(
        bitmap: Bitmap,
        cx: Int,
        cy: Int,
        r: Int,
        feltHue: Float
    ): BallClassResult {
        val hsv = FloatArray(3)
        val w = bitmap.width
        val h = bitmap.height
        val sampleR = max(4, (r * 0.76f).roundToInt())
        val sampleRSq = sampleR * sampleR

        var whiteIvorySamples = 0
        var redDotSamples = 0
        var nonRedColoredSamples = 0
        var darkSamples = 0
        var totalSamples = 0

        var sinHueSum = 0.0
        var cosHueSum = 0.0
        var coloredCount = 0

        for (dy in -sampleR..sampleR) {
            for (dx in -sampleR..sampleR) {
                if (dx * dx + dy * dy > sampleRSq) continue
                val px = (cx + dx).coerceIn(0, w - 1)
                val py = (cy + dy).coerceIn(0, h - 1)
                Color.colorToHSV(bitmap.getPixel(px, py), hsv)
                if (isFeltHsv(hsv, feltHue)) continue

                val hue = hsv[0]
                val sat = hsv[1]
                val value = hsv[2]
                totalSamples++

                if (value > 0.58f && sat < 0.26f) {
                    whiteIvorySamples++
                } else if (value <= 0.28f) {
                    darkSamples++
                } else if (sat >= 0.26f) {
                    val rad = Math.toRadians(hue.toDouble())
                    sinHueSum += sin(rad)
                    cosHueSum += cos(rad)
                    coloredCount++
                    if ((hue < 22f || hue > 338f) && value > 0.40f) {
                        redDotSamples++
                    } else {
                        nonRedColoredSamples++
                    }
                }
            }
        }

        val safeTotal = max(1, totalSamples).toFloat()
        val whiteRatio = whiteIvorySamples / safeTotal
        val nonRedRatio = nonRedColoredSamples / safeTotal
        val redRatio = redDotSamples / safeTotal
        val darkRatio = darkSamples / safeTotal
        val coloredRatio = coloredCount / safeTotal

        // Cue ball purity: high white/ivory ratio, ~0 non-red colored pixels, and a small red spin dot (<26% of area)
        val redContribution = if (redRatio > 0.28f) -redRatio * 2.0f else redRatio * 0.5f
        val cuePurity = whiteRatio - (nonRedRatio * 1.8f) + redContribution - (darkRatio * 0.8f)

        // 1. Cue ball: Dominantly ivory/white with minimal non-red color and at most a small red center spin dot
        if (whiteRatio >= 0.52f && nonRedRatio <= 0.08f && redRatio <= 0.26f && darkRatio <= 0.25f) {
            return BallClassResult(BallType.CUE, 0, 0xFFFFFFFF.toInt(), whiteRatio, cuePurity)
        }

        // 2. 8-Ball: Dominantly black/dark sphere with small white number circle
        if (darkRatio >= 0.48f && coloredRatio <= 0.18f) {
            return BallClassResult(BallType.EIGHT, 8, 0xFF151515.toInt(), whiteRatio, cuePurity)
        }

        // 3. Colored Object Balls: Solid vs Stripe
        val dominantHue = if (coloredCount > 0) {
            ((Math.toDegrees(atan2(sinHueSum, cosHueSum)).toFloat() + 360f) % 360f)
        } else 45f

        val isStripe = whiteRatio in 0.22f..0.78f && coloredRatio < 0.76f
        val (num, colorHex) = mapHsvToBallNumber(dominantHue, isStripe)
        val type = if (isStripe) BallType.STRIPE else BallType.SOLID

        return BallClassResult(type, num, colorHex, whiteRatio, cuePurity)
    }

    private fun mapHsvToBallNumber(hue: Float, isStripe: Boolean): Pair<Int, Int> {
        val baseNumber = when (hue) {
            in 38f..68f -> 1   // Yellow (#1 / #9)
            in 185f..252f -> 2 // Blue (#2 / #10)
            in 345f..360f, in 0f..16f -> 3 // Red (#3 / #11)
            in 253f..315f -> 4 // Purple (#4 / #12)
            in 17f..37f -> 5   // Orange (#5 / #13)
            in 69f..184f -> 6  // Green (#6 / #14)
            in 316f..344f -> 7 // Maroon/Brown (#7 / #15)
            else -> 1
        }
        val number = if (isStripe) baseNumber + 8 else baseNumber

        val colorHex = when (baseNumber) {
            1 -> 0xFFFFD600.toInt()
            2 -> 0xFF2979FF.toInt()
            3 -> 0xFFFF1744.toInt()
            4 -> 0xFF7C4DFF.toInt()
            5 -> 0xFFFF9100.toInt()
            6 -> 0xFF00E676.toInt()
            7 -> 0xFF8D6E63.toInt()
            else -> 0xFFFFAB00.toInt()
        }

        return Pair(number, colorHex)
    }

    /**
     * Evaluates the strongest thin white aiming ray radiating from a candidate ball center.
     */
    private fun computeMaxAimRayScore(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        r: Float,
        hsv: FloatArray
    ): Float {
        val w = bitmap.width
        val h = bitmap.height
        val feltHue = 195f
        var maxScore = 0f
        for (a in 0 until 360 step 3) {
            val score = scoreAimRay(bitmap, cx, cy, r, a.toFloat(), w, h, feltHue, hsv)
            if (score > maxScore) {
                maxScore = score
            }
        }
        return maxScore
    }

    /**
     * Automatically detects the in-game white aiming line AND opposite wooden cue stick
     * exiting the cue ball with sub-0.05-degree precision across the full table length.
     *
     * Key accuracy features:
     * 1. Forward Native 8BP Aiming Line (d = 1.15*r .. 36*r): Detects the bright white core
     *    flanked on both perpendicular sides (+/- 2.2..4.2px) by 8BP's native dark black outline.
     *    Even if our cyan overlay line is drawn on top, the native bilateral dark outline uniquely
     *    identifies the true in-game aiming ray. Distant hits are weighted higher for <0.05 deg accuracy.
     * 2. Backward Contiguous Wooden Cue Stick (sd = 1.8*r .. 18*r at angle + 180 deg): When the
     *    cue ball is very close to the target ball (leaving almost no forward aiming line), the
     *    long wooden cue stick behind the cue ball locks the exact shot angle.
     */
    fun detectAimDirection(
        bitmap: Bitmap,
        cueBall: Ball,
        tableBounds: TableBounds
    ): Float? {
        if (bitmap.isRecycled) return null
        val cx = cueBall.position.x
        val cy = cueBall.position.y
        val r = cueBall.radius.coerceAtLeast(6f)
        val w = bitmap.width
        val h = bitmap.height

        val feltProfile = learnFeltProfile(bitmap, tableBounds)
        val feltHue = feltProfile.dominantHue

        var bestCoarseAngle = -1f
        var maxCoarseScore = 0f
        val hsv = FloatArray(3)

        // Stage 1: Coarse scan every 1.0 degree around the cue ball
        var a = 0f
        while (a < 360f) {
            val score = scoreAimRay(bitmap, cx, cy, r, a, w, h, feltHue, hsv)
            if (score > maxCoarseScore) {
                maxCoarseScore = score
                bestCoarseAngle = a
            }
            a += 1.0f
        }

        if (bestCoarseAngle < 0f || maxCoarseScore < 12.0f) return null

        // Stage 2: Sub-degree fine scan (+/- 1.5 degrees in 0.05-degree steps)
        // Ensures < 0.5px deviation even at the far end of an 880px full-table shot
        var bestFineAngle = bestCoarseAngle
        var maxFineScore = maxCoarseScore
        var step = -30
        while (step <= 30) {
            val candidateAngle = (bestCoarseAngle + step * 0.05f + 360f) % 360f
            val score = scoreAimRay(bitmap, cx, cy, r, candidateAngle, w, h, feltHue, hsv)
            if (score > maxFineScore) {
                maxFineScore = score
                bestFineAngle = candidateAngle
            }
            step++
        }

        return bestFineAngle
    }

    /**
     * Scores a candidate shot angle by tracing both the forward native 8BP aiming line (white core
     * + bilateral dark black borders) and the backward wooden cue stick (angle + 180 deg).
     */
    private fun scoreAimRay(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        r: Float,
        angleDeg: Float,
        w: Int,
        h: Int,
        feltHue: Float,
        hsv: FloatArray
    ): Float {
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val perpX = -sinA
        val perpY = cosA

        // 1. Forward contiguous native 8BP aiming line (from 1.15*r out to 36*r across the table)
        var fwdScore = 0f
        var fwdHits = 0
        var pureFeltStreak = 0
        var d = r * 1.15f
        val stepD = max(2.2f, r * 0.28f)
        val maxD = r * 36.0f
        // Scale perpendicular border offset proportionally to bitmap resolution (r ~ 9px at 1200w, ~18px at 2400w)
        val borderScale = (r / 17.5f).coerceIn(0.50f, 1.25f)
        val bOff1 = (2.0f * borderScale).coerceAtLeast(1.2f)
        val bOff2 = (3.0f * borderScale).coerceAtLeast(1.8f)
        val bOff3 = (4.0f * borderScale).coerceAtLeast(2.5f)

        while (d <= maxD) {
            val fx = cx + d * cosA
            val fy = cy + d * sinA
            val ix = fx.roundToInt()
            val iy = fy.roundToInt()
            if (ix !in 5 until (w - 5) || iy !in 5 until (h - 5)) break

            var bestCore = 0f
            var centerIsFelt = true

            for (off in -1..1) {
                val sx = (fx + off * perpX).roundToInt().coerceIn(0, w - 1)
                val sy = (fy + off * perpY).roundToInt().coerceIn(0, h - 1)
                val pixel = bitmap.getPixel(sx, sy)
                val cr = Color.red(pixel)
                val cg = Color.green(pixel)
                val cb = Color.blue(pixel)
                Color.colorToHSV(pixel, hsv)
                if (!isFeltHsv(hsv, feltHue)) {
                    centerIsFelt = false
                }
                val maxCh = max(cr, max(cg, cb))
                val minCh = min(cr, min(cg, cb))
                // Match pure white core OR white core slightly tinted by our semi-transparent cyan overlay
                if ((cr >= 190 && cg >= 205 && cb >= 205 && (maxCh - minCh) < 60) ||
                    (cr >= 75 && cg >= 220 && cb >= 238)
                ) {
                    val v = (cr + cg + cb) / (3f * 255f)
                    if (v > bestCore) bestCore = v
                }
            }

            if (bestCore > 0f) {
                var darkLeft = false
                var darkRight = false
                val offsets = floatArrayOf(bOff1, bOff2, bOff3)
                for (off in offsets) {
                    val lx = (fx - off * perpX).roundToInt().coerceIn(0, w - 1)
                    val ly = (fy - off * perpY).roundToInt().coerceIn(0, h - 1)
                    val lp = bitmap.getPixel(lx, ly)
                    if (Color.red(lp) < 52 && Color.green(lp) < 102 && Color.blue(lp) < 116) {
                        darkLeft = true
                    }
                    val rx = (fx + off * perpX).roundToInt().coerceIn(0, w - 1)
                    val ry = (fy + off * perpY).roundToInt().coerceIn(0, h - 1)
                    val rp = bitmap.getPixel(rx, ry)
                    if (Color.red(rp) < 52 && Color.green(rp) < 102 && Color.blue(rp) < 116) {
                        darkRight = true
                    }
                }

                if (darkLeft && darkRight) {
                    // Weight distant hits higher because lever arm d gives sub-0.05 deg angular lock
                    fwdScore += bestCore * (1.0f + d / (r * 15.0f))
                    fwdHits++
                    pureFeltStreak = 0
                } else if ((darkLeft || darkRight) && d <= r * 7.5f) {
                    fwdScore += bestCore * 0.55f
                    fwdHits++
                    pureFeltStreak = 0
                } else if (centerIsFelt) {
                    pureFeltStreak++
                }
            } else if (centerIsFelt) {
                pureFeltStreak++
            }

            if (pureFeltStreak >= 6) break
            d += stepD
        }

        // 2. Backward contiguous wooden cue stick (along -cosA, -sinA)
        var stickScore = 0f
        var stickHits = 0
        var stickFeltStreak = 0
        var sd = r * 1.8f
        val sStep = max(2.5f, r * 0.35f)
        val maxStickD = r * 18.0f
        val stickFlankOff = (6.2f * borderScale).coerceAtLeast(3.2f)

        while (sd <= maxStickD) {
            val sfx = cx - sd * cosA
            val sfy = cy - sd * sinA
            val six = sfx.roundToInt()
            val siy = sfy.roundToInt()
            if (six !in 7 until (w - 7) || siy !in 7 until (h - 7)) break

            var isStickCenter = false
            for (off in -1..1) {
                val sx = (sfx + off * perpX).roundToInt().coerceIn(0, w - 1)
                val sy = (sfy + off * perpY).roundToInt().coerceIn(0, h - 1)
                val pixel = bitmap.getPixel(sx, sy)
                Color.colorToHSV(pixel, hsv)
                if (!isFeltHsv(hsv, feltHue)) {
                    val hd = hsv[0]
                    val s = hsv[1]
                    val v = hsv[2]
                    // Warm wooden cue stick tones (maple/tan/brown/red wrap)
                    if ((hd <= 48f || hd >= 335f) && s in 0.16f..0.88f && v in 0.24f..0.96f) {
                        isStickCenter = true
                        break
                    }
                }
            }

            if (isStickCenter) {
                val lfx = (sfx - stickFlankOff * perpX).roundToInt().coerceIn(0, w - 1)
                val lfy = (sfy - stickFlankOff * perpY).roundToInt().coerceIn(0, h - 1)
                val rfx = (sfx + stickFlankOff * perpX).roundToInt().coerceIn(0, w - 1)
                val rfy = (sfy + stickFlankOff * perpY).roundToInt().coerceIn(0, h - 1)
                if (isFeltPixel(bitmap, lfx, lfy, feltHue, hsv) && isFeltPixel(bitmap, rfx, rfy, feltHue, hsv)) {
                    stickScore += 1.0f + sd / (r * 15.0f)
                    stickHits++
                    stickFeltStreak = 0
                } else {
                    stickFeltStreak++
                }
            } else {
                stickFeltStreak++
            }

            if (stickHits >= 3 && stickFeltStreak >= 4) break
            if (sd > r * 5.0f && stickHits == 0) break
            sd += sStep
        }

        var total = 0f
        if (fwdHits >= 4) {
            total += fwdScore * 3.0f
        }
        if (stickHits >= 6) {
            total += stickScore * 2.4f
        }
        return total
    }

    /**
     * Re-locks the cue ball center locally on a live frame (in case the user nudged the cue ball
     * in ball-in-hand mode or to eliminate any sub-pixel drift before tracing the live aim ray).
     */
    fun refineLiveCueBall(bitmap: Bitmap, cueBall: Ball, tableBounds: TableBounds): Ball {
        if (bitmap.isRecycled) return cueBall
        val w = bitmap.width
        val h = bitmap.height
        val r = cueBall.radius.roundToInt().coerceIn(6, 40)
        val cx = cueBall.position.x.roundToInt().coerceIn(r, w - r - 1)
        val cy = cueBall.position.y.roundToInt().coerceIn(r, h - r - 1)

        val feltHue = learnFeltProfile(bitmap, tableBounds).dominantHue
        val hsv = FloatArray(3)
        if (isFeltPixel(bitmap, cx, cy, feltHue, hsv)) {
            return cueBall
        }
        val (refinedPt, _) = refineBallCentroid(
            bitmap = bitmap,
            startX = cueBall.position.x,
            startY = cueBall.position.y,
            r = r,
            feltHue = feltHue,
            hsv = hsv
        )
        return if (refinedPt.distanceTo(cueBall.position) <= cueBall.radius * 0.65f) {
            cueBall.copy(position = refinedPt)
        } else {
            cueBall
        }
    }

    data class LiveAimResult(
        val aimAngle: Float,
        val targetBall: Ball?,
        val refinedCuePosition: Point2D? = null,
        val targetStubAngle: Float? = null
    )

    /**
     * Detects 8 Ball Pool's native short white post-impact guideline stub radiating from the struck
     * target object ball. Locking onto this native stub eliminates long-distance lever-arm angle errors
     * when the cue ball is far away from the target ball.
     */
    private fun detectTargetBallStubAngle(
        bitmap: Bitmap,
        targetBall: Ball,
        expectedNormalAngle: Float
    ): Float? {
        val w = bitmap.width
        val h = bitmap.height
        val tx = targetBall.position.x
        val ty = targetBall.position.y
        val r = targetBall.radius.coerceAtLeast(6f)
        val hsv = FloatArray(3)

        var bestAngle: Float? = null
        var bestScore = 0f

        val startD = (r + 3f).roundToInt().coerceAtLeast(5)
        val endD = (r * 3.1f).roundToInt().coerceAtLeast(startD + 8)

        // Coarse + fine scan within +-32 degrees of the geometric impact normal
        var offset = -32.0f
        while (offset <= 32.0f) {
            val candAngle = (expectedNormalAngle + offset + 360f) % 360f
            val rad = Math.toRadians(candAngle.toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            val perpX = -sinA
            val perpY = cosA

            var score = 0f
            var bilateralHits = 0
            for (d in startD..endD) {
                val x = (tx + d * cosA).roundToInt()
                val y = (ty + d * sinA).roundToInt()
                if (x !in 4 until (w - 4) || y !in 4 until (h - 4)) break

                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                val coreBright = hsv[2] > 0.76f && hsv[1] < 0.28f
                if (!coreBright) continue

                var darkLeft = false
                var darkRight = false
                var off = 1.6f
                while (off <= 3.6f) {
                    val lx = (x - off * perpX).roundToInt().coerceIn(0, w - 1)
                    val ly = (y - off * perpY).roundToInt().coerceIn(0, h - 1)
                    Color.colorToHSV(bitmap.getPixel(lx, ly), hsv)
                    if (hsv[2] < 0.45f && hsv[1] < 0.65f) darkLeft = true

                    val rx = (x + off * perpX).roundToInt().coerceIn(0, w - 1)
                    val ry = (y + off * perpY).roundToInt().coerceIn(0, h - 1)
                    Color.colorToHSV(bitmap.getPixel(rx, ry), hsv)
                    if (hsv[2] < 0.45f && hsv[1] < 0.65f) darkRight = true

                    if (darkLeft && darkRight) break
                    off += 1.0f
                }

                if (darkLeft && darkRight) {
                    score += 2.5f
                    bilateralHits++
                } else if (darkLeft || darkRight) {
                    score += 0.7f
                }
            }

            if (bilateralHits >= 3 && score > bestScore) {
                bestScore = score
                bestAngle = candAngle
            }
            offset += 0.25f
        }

        return if (bestScore >= 8.5f) bestAngle else null
    }

    /**
     * Detects the live aim direction and identifies the pointed target ball along that ray.
     * When allowNearestBallFallback is false (during continuous live tracking), returns null if no
     * actual aiming line or cue stick is detected so the overlay line never jumps away to a random ball.
     */
    fun detectLiveAim(
        bitmap: Bitmap,
        cueBall: Ball,
        allBalls: List<Ball>,
        tableBounds: TableBounds,
        allowNearestBallFallback: Boolean = false
    ): LiveAimResult? {
        if (bitmap.isRecycled) return null
        val liveCue = refineLiveCueBall(bitmap, cueBall, tableBounds)
        val detectedAngle = detectAimDirection(bitmap, liveCue, tableBounds)
        val objectBalls = allBalls.filter { !it.isCueBall && !it.inPocket }

        if (detectedAngle != null) {
            val aimDir = Point2D.fromAngle(detectedAngle)
            var closestBall: Ball? = null
            var closestDist = Float.MAX_VALUE
            var geomNormalAngle: Float? = null

            for (b in objectBalls) {
                val toB = b.position - liveCue.position
                val proj = toB.dot(aimDir)
                if (proj > 0f) {
                    val rSum = (liveCue.radius + b.radius) * 1.12f
                    val perpSq = toB.lengthSquared() - (proj * proj)
                    if (perpSq <= rSum * rSum && proj < closestDist) {
                        closestDist = proj
                        closestBall = b
                        val halfChord = kotlin.math.sqrt((rSum * rSum - perpSq).coerceAtLeast(0f))
                        val impactDist = (proj - halfChord).coerceAtLeast(1f)
                        val ghostPt = liveCue.position + (aimDir * impactDist)
                        geomNormalAngle = ghostPt.angleTo(b.position)
                    }
                }
            }

            val stubAngle = if (closestBall != null && geomNormalAngle != null) {
                detectTargetBallStubAngle(bitmap, closestBall, geomNormalAngle)
            } else null

            return LiveAimResult(
                aimAngle = detectedAngle,
                targetBall = closestBall,
                refinedCuePosition = liveCue.position,
                targetStubAngle = stubAngle
            )
        } else if (allowNearestBallFallback) {
            val nearest = objectBalls.minByOrNull { it.position.distanceTo(liveCue.position) }
            return if (nearest != null) {
                LiveAimResult(liveCue.position.angleTo(nearest.position), nearest, liveCue.position, null)
            } else null
        } else {
            return null
        }
    }
}
