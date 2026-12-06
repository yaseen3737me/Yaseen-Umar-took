package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.CalibrationData
import com.example.model.TableBounds
import kotlin.math.max
import kotlin.math.min

/**
 * Recognizes the 8 Ball Pool table playing surface, inner cushion boundaries,
 * and pockets from captured screenshots using color segmentation and profile scanning.
 */
class TableDetector {

    data class DetectionResult(
        val tableBounds: TableBounds,
        val estimatedBallRadius: Float,
        val estimatedPocketRadius: Float,
        val feltColorType: FeltColor,
        val confidence: Float,
        val isLandscape: Boolean,
        val isTableFound: Boolean = false
    )

    enum class FeltColor {
        GREEN, BLUE, RED, UNKNOWN
    }

    /**
     * Detects table boundaries from a screenshot bitmap.
     * Uses downsampled sampling for high speed (<15ms per frame).
     */
    fun detectTable(bitmap: Bitmap): DetectionResult {
        val width = bitmap.width
        val height = bitmap.height
        val isLandscape = width > height

        val step = max(4, min(width, height) / 120)
        var feltPixelCount = 0
        var greenCount = 0
        var blueCount = 0
        var redCount = 0

        val numRows = (height + step - 1) / step
        val numCols = (width + step - 1) / step
        val rowFeltCounts = IntArray(numRows)
        val colFeltCounts = IntArray(numCols)

        val hsv = FloatArray(3)

        val scanMinX = (width * 0.10f).toInt()
        val scanMaxX = (width * 0.90f).toInt()
        val scanMinY = (height * 0.15f).toInt()
        val scanMaxY = (height * 0.96f).toInt()

        for (y in scanMinY until scanMaxY step step) {
            val rowIndex = y / step
            for (x in scanMinX until scanMaxX step step) {
                val colIndex = x / step
                val pixel = bitmap.getPixel(x, y)
                Color.colorToHSV(pixel, hsv)

                val h = hsv[0]
                val s = hsv[1]
                val v = hsv[2]

                var isFelt = false
                if (s > 0.18f && v in 0.20f..0.96f) {
                    if (h in 65f..160f) {
                        isFelt = true
                        greenCount++
                    } else if (h in 160f..235f) { // Cyan, Teal, Light Blue, Classic Blue
                        isFelt = true
                        blueCount++
                    } else if ((h in 0f..25f || h in 335f..360f) && s > 0.32f) {
                        isFelt = true
                        redCount++
                    }
                }

                if (isFelt) {
                    feltPixelCount++
                    if (rowIndex in 0 until numRows) rowFeltCounts[rowIndex]++
                    if (colIndex in 0 until numCols) colFeltCounts[colIndex]++
                }
            }
        }

        val detectedFelt = when {
            greenCount > blueCount && greenCount > redCount -> FeltColor.GREEN
            blueCount > greenCount && blueCount > redCount -> FeltColor.BLUE
            redCount > greenCount && redCount > blueCount -> FeltColor.RED
            else -> FeltColor.BLUE
        }

        // Find inner cushion boundaries from profile thresholding
        val rowMax = rowFeltCounts.maxOrNull() ?: 1
        val colMax = colFeltCounts.maxOrNull() ?: 1
        val rowThreshold = rowMax * 0.42f
        val colThreshold = colMax * 0.42f

        var topIndex = -1
        var bottomIndex = -1
        for (i in rowFeltCounts.indices) {
            if (rowFeltCounts[i] > rowThreshold) {
                if (topIndex == -1) topIndex = i
                bottomIndex = i
            }
        }

        var leftIndex = -1
        var rightIndex = -1
        for (j in colFeltCounts.indices) {
            if (colFeltCounts[j] > colThreshold) {
                if (leftIndex == -1) leftIndex = j
                rightIndex = j
            }
        }

        var confidence = 0.50f
        val bounds: TableBounds

        val detectedTop = if (topIndex != -1) topIndex * step.toFloat() else 0f
        val detectedBottom = if (bottomIndex != -1) bottomIndex * step.toFloat() else 0f
        val detectedLeft = if (leftIndex != -1) leftIndex * step.toFloat() else 0f
        val detectedRight = if (rightIndex != -1) rightIndex * step.toFloat() else 0f

        val detectedW = detectedRight - detectedLeft
        val detectedH = detectedBottom - detectedTop
        val ratio = detectedW / max(1f, detectedH)

        // Validate 2:1 pool table inner felt proportions
        val isValidTable = (topIndex != -1 && bottomIndex > topIndex + 10 &&
                leftIndex != -1 && rightIndex > leftIndex + 20 &&
                detectedW >= width * 0.42f && detectedH >= height * 0.35f &&
                ratio in 1.60f..2.45f)

        if (isValidTable) {
            confidence = if (ratio in 1.82f..2.22f) 0.95f else 0.82f
            // Inset past the sloped cushion bevels to the exact inner cushion nose
            bounds = TableBounds(
                left = detectedLeft + detectedW * 0.020f,
                top = detectedTop + detectedH * 0.038f,
                right = detectedRight - detectedW * 0.020f,
                bottom = detectedBottom - detectedH * 0.038f
            )
        } else {
            // Standard 8 Ball Pool landscape layout (centered horizontally below top HUD)
            confidence = 0.72f
            bounds = TableBounds(
                left = width * 0.195f,
                top = height * 0.235f,
                right = width * 0.805f,
                bottom = height * 0.910f
            )
        }

        val isTableFound = (feltPixelCount > 500 && topIndex != -1 && bottomIndex > topIndex + 12 && leftIndex != -1 && rightIndex > leftIndex + 24)
        val ballRadius = (bounds.height / 40.5f).coerceIn(7f, 32f)
        val pocketRadius = ballRadius * 1.80f

        return DetectionResult(
            tableBounds = bounds,
            estimatedBallRadius = ballRadius,
            estimatedPocketRadius = pocketRadius,
            feltColorType = detectedFelt,
            confidence = confidence,
            isLandscape = isLandscape,
            isTableFound = isTableFound
        )
    }

    fun createDefaultCalibration(screenWidth: Int, screenHeight: Int): CalibrationData {
        val marginX = screenWidth * 0.06f
        val w = screenWidth - 2 * marginX
        val h = (w * 0.50f).coerceAtMost(screenHeight * 0.85f)
        val top = (screenHeight - h) / 2f

        val bounds = TableBounds(marginX, top, marginX + w, top + h)
        val ballRadius = (h / 40.5f).coerceIn(12f, 26f)

        return CalibrationData(
            tableBounds = bounds,
            ballRadius = ballRadius,
            pocketRadius = ballRadius * 1.75f,
            rollingFriction = 0.025f,
            cushionRestitution = 0.82f,
            ballRestitution = 0.94f,
            spinMultiplier = 1.0f,
            forceMultiplier = 1.0f,
            isAutoCalibrated = false
        )
    }
}
