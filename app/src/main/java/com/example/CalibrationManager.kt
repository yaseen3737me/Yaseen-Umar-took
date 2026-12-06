package com.example

import android.content.Context
import android.content.SharedPreferences
import com.example.model.CalibrationData
import com.example.model.TableBounds

/**
 * Manages persistence and calibration parameters for table bounds,
 * physical constants (friction, bounce restitution, spin strength), and radii.
 */
class CalibrationManager(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadCalibration(): CalibrationData {
        val left = prefs.getFloat(KEY_TABLE_LEFT, 60f)
        val top = prefs.getFloat(KEY_TABLE_TOP, 140f)
        val right = prefs.getFloat(KEY_TABLE_RIGHT, 1020f)
        val bottom = prefs.getFloat(KEY_TABLE_BOTTOM, 620f)

        val ballRadius = prefs.getFloat(KEY_BALL_RADIUS, 14f)
        val pocketRadius = prefs.getFloat(KEY_POCKET_RADIUS, 25f)
        val rollingFriction = prefs.getFloat(KEY_ROLLING_FRICTION, 0.025f)
        val cushionRestitution = prefs.getFloat(KEY_CUSHION_RESTITUTION, 0.85f)
        val ballRestitution = prefs.getFloat(KEY_BALL_RESTITUTION, 0.98f)
        val spinMultiplier = prefs.getFloat(KEY_SPIN_MULTIPLIER, 1.0f)
        val forceMultiplier = prefs.getFloat(KEY_FORCE_MULTIPLIER, 1.0f)
        val bounceAngleFactor = prefs.getFloat(KEY_BOUNCE_ANGLE_FACTOR, 0.99f).coerceIn(0.75f, 1.25f)
        val cushionInsetOffset = prefs.getFloat(KEY_CUSHION_INSET_OFFSET, 0f).coerceIn(-16f, 16f)
        val collisionThrowDegrees = prefs.getFloat(KEY_COLLISION_THROW_DEG, 0f).coerceIn(-10f, 10f)
        val cueDeflectionOffsetDegrees = prefs.getFloat(KEY_CUE_DEFLECTION_DEG, 0f).coerceIn(-18f, 18f)
        val ghostRadiusScale = prefs.getFloat(KEY_GHOST_RADIUS_SCALE, 1.0f).coerceIn(0.88f, 1.12f)
        val isAuto = prefs.getBoolean(KEY_IS_AUTO, false)

        return CalibrationData(
            tableBounds = TableBounds(left, top, right, bottom),
            ballRadius = ballRadius,
            pocketRadius = pocketRadius,
            rollingFriction = rollingFriction,
            cushionRestitution = cushionRestitution,
            ballRestitution = ballRestitution,
            spinMultiplier = spinMultiplier,
            forceMultiplier = forceMultiplier,
            bounceAngleFactor = bounceAngleFactor,
            cushionInsetOffset = cushionInsetOffset,
            collisionThrowDegrees = collisionThrowDegrees,
            cueDeflectionOffsetDegrees = cueDeflectionOffsetDegrees,
            ghostRadiusScale = ghostRadiusScale,
            isAutoCalibrated = isAuto
        )
    }

    fun saveCalibration(data: CalibrationData) {
        prefs.edit()
            .putFloat(KEY_TABLE_LEFT, data.tableBounds.left)
            .putFloat(KEY_TABLE_TOP, data.tableBounds.top)
            .putFloat(KEY_TABLE_RIGHT, data.tableBounds.right)
            .putFloat(KEY_TABLE_BOTTOM, data.tableBounds.bottom)
            .putFloat(KEY_BALL_RADIUS, data.ballRadius)
            .putFloat(KEY_POCKET_RADIUS, data.pocketRadius)
            .putFloat(KEY_ROLLING_FRICTION, data.rollingFriction)
            .putFloat(KEY_CUSHION_RESTITUTION, data.cushionRestitution)
            .putFloat(KEY_BALL_RESTITUTION, data.ballRestitution)
            .putFloat(KEY_SPIN_MULTIPLIER, data.spinMultiplier)
            .putFloat(KEY_FORCE_MULTIPLIER, data.forceMultiplier)
            .putFloat(KEY_BOUNCE_ANGLE_FACTOR, data.bounceAngleFactor.coerceIn(0.75f, 1.25f))
            .putFloat(KEY_CUSHION_INSET_OFFSET, data.cushionInsetOffset.coerceIn(-16f, 16f))
            .putFloat(KEY_COLLISION_THROW_DEG, data.collisionThrowDegrees.coerceIn(-10f, 10f))
            .putFloat(KEY_CUE_DEFLECTION_DEG, data.cueDeflectionOffsetDegrees.coerceIn(-18f, 18f))
            .putFloat(KEY_GHOST_RADIUS_SCALE, data.ghostRadiusScale.coerceIn(0.88f, 1.12f))
            .putBoolean(KEY_IS_AUTO, data.isAutoCalibrated)
            .apply()
    }

    fun saveBounceTraining(
        bounceAngleFactor: Float,
        cushionInsetOffset: Float,
        collisionThrowDegrees: Float,
        cueDeflectionOffsetDegrees: Float,
        ghostRadiusScale: Float = 1.0f
    ) {
        prefs.edit()
            .putFloat(KEY_BOUNCE_ANGLE_FACTOR, bounceAngleFactor.coerceIn(0.75f, 1.25f))
            .putFloat(KEY_CUSHION_INSET_OFFSET, cushionInsetOffset.coerceIn(-16f, 16f))
            .putFloat(KEY_COLLISION_THROW_DEG, collisionThrowDegrees.coerceIn(-10f, 10f))
            .putFloat(KEY_CUE_DEFLECTION_DEG, cueDeflectionOffsetDegrees.coerceIn(-18f, 18f))
            .putFloat(KEY_GHOST_RADIUS_SCALE, ghostRadiusScale.coerceIn(0.88f, 1.12f))
            .apply()
    }

    fun resetBounceTraining(): CalibrationData {
        saveBounceTraining(
            bounceAngleFactor = 0.99f,
            cushionInsetOffset = 0f,
            collisionThrowDegrees = 0f,
            cueDeflectionOffsetDegrees = 0f,
            ghostRadiusScale = 1.0f
        )
        return loadCalibration()
    }

    fun getProfiles(): List<com.example.model.PhysicsProfile> = listOf(
        com.example.model.PhysicsProfile(
            id = "standard",
            name = "Standard 8BP",
            description = "Official table physics: balanced friction & standard rail rebound",
            rollingFriction = 0.025f,
            cushionRestitution = 0.85f,
            spinMultiplier = 1.0f
        ),
        com.example.model.PhysicsProfile(
            id = "pro_fast",
            name = "Fast Felt & Pro Rails",
            description = "High-speed championship cloth, 1:1 mirror cushion bounce",
            rollingFriction = 0.018f,
            cushionRestitution = 0.90f,
            spinMultiplier = 1.15f
        ),
        com.example.model.PhysicsProfile(
            id = "tight_dead",
            name = "Tight Cushions",
            description = "Heavy felt, tighter rail rebound for high-power bank play",
            rollingFriction = 0.032f,
            cushionRestitution = 0.78f,
            spinMultiplier = 0.90f
        ),
        com.example.model.PhysicsProfile(
            id = "spin_break",
            name = "High English / Break",
            description = "Maximum cue ball spin deflection and high power restitution",
            rollingFriction = 0.022f,
            cushionRestitution = 0.88f,
            spinMultiplier = 1.35f
        )
    )

    fun getCurrentProfileId(): String = prefs.getString(KEY_ACTIVE_PROFILE, "standard") ?: "standard"

    fun applyProfile(profileId: String): CalibrationData {
        val profile = getProfiles().firstOrNull { it.id == profileId } ?: getProfiles().first()
        val current = loadCalibration()
        val profileBounceFactor = when (profile.id) {
            "pro_fast" -> 1.00f
            "tight_dead" -> 0.95f
            "spin_break" -> 1.01f
            else -> 0.99f
        }
        val updated = current.copy(
            rollingFriction = profile.rollingFriction,
            cushionRestitution = profile.cushionRestitution,
            spinMultiplier = profile.spinMultiplier,
            bounceAngleFactor = profileBounceFactor
        )
        saveCalibration(updated)
        prefs.edit().putString(KEY_ACTIVE_PROFILE, profile.id).apply()
        return updated
    }

    fun loadDisplaySettings(): com.example.model.DisplaySettings {
        val styleName = prefs.getString(KEY_GUIDELINE_STYLE, com.example.model.GuidelineStyle.CLASSIC_8BP.name)
        val style = try {
            com.example.model.GuidelineStyle.valueOf(styleName ?: com.example.model.GuidelineStyle.CLASSIC_8BP.name)
        } catch (_: Exception) {
            com.example.model.GuidelineStyle.CLASSIC_8BP
        }
        val opacity = prefs.getInt(KEY_OPACITY_PERCENT, 100)
        val autoDim = prefs.getBoolean(KEY_AUTO_DIM, true)
        val lineScale = prefs.getFloat(KEY_LINE_SCALE, 1.0f)
        return com.example.model.DisplaySettings(
            style = style,
            opacityPercent = opacity,
            autoDimOnTouch = autoDim,
            lineWidthScale = lineScale
        )
    }

    fun saveDisplaySettings(settings: com.example.model.DisplaySettings) {
        prefs.edit()
            .putString(KEY_GUIDELINE_STYLE, settings.style.name)
            .putInt(KEY_OPACITY_PERCENT, settings.opacityPercent)
            .putBoolean(KEY_AUTO_DIM, settings.autoDimOnTouch)
            .putFloat(KEY_LINE_SCALE, settings.lineWidthScale)
            .apply()
    }

    fun hasSavedManualBounds(): Boolean {
        return prefs.getBoolean(KEY_HAS_MANUAL_BOUNDS, false)
    }

    /**
     * Saves user-calibrated pool table borders permanently (both absolute pixels and screen-relative
     * ratios) so future app launches automatically know the exact table borders without re-calibration.
     */
    fun saveManualTableBounds(bounds: TableBounds, screenWidth: Int, screenHeight: Int): CalibrationData {
        val safeW = screenWidth.coerceAtLeast(1).toFloat()
        val safeH = screenHeight.coerceAtLeast(1).toFloat()

        val ballRadius = (bounds.height / 40.5f).coerceIn(10f, 36f)
        val pocketRadius = (ballRadius * 1.80f).coerceIn(18f, 72f)

        val current = loadCalibration()
        val updated = current.copy(
            tableBounds = bounds,
            ballRadius = ballRadius,
            pocketRadius = pocketRadius,
            isAutoCalibrated = false
        )
        saveCalibration(updated)

        prefs.edit()
            .putBoolean(KEY_HAS_MANUAL_BOUNDS, true)
            .putFloat(KEY_RATIO_LEFT, (bounds.left / safeW).coerceIn(0.01f, 0.95f))
            .putFloat(KEY_RATIO_TOP, (bounds.top / safeH).coerceIn(0.01f, 0.95f))
            .putFloat(KEY_RATIO_RIGHT, (bounds.right / safeW).coerceIn(0.05f, 0.99f))
            .putFloat(KEY_RATIO_BOTTOM, (bounds.bottom / safeH).coerceIn(0.05f, 0.99f))
            .apply()

        return updated
    }

    /**
     * Loads the user's saved manual table bounds scaled to the active screen dimensions.
     */
    fun getManualTableBoundsForScreen(screenWidth: Int, screenHeight: Int): TableBounds? {
        if (!hasSavedManualBounds()) return null
        val safeW = screenWidth.coerceAtLeast(1).toFloat()
        val safeH = screenHeight.coerceAtLeast(1).toFloat()

        val lRatio = prefs.getFloat(KEY_RATIO_LEFT, -1f)
        val tRatio = prefs.getFloat(KEY_RATIO_TOP, -1f)
        val rRatio = prefs.getFloat(KEY_RATIO_RIGHT, -1f)
        val bRatio = prefs.getFloat(KEY_RATIO_BOTTOM, -1f)

        return if (lRatio in 0.01f..0.9f && rRatio > lRatio + 0.2f && tRatio in 0.01f..0.9f && bRatio > tRatio + 0.2f) {
            TableBounds(
                left = lRatio * safeW,
                top = tRatio * safeH,
                right = rRatio * safeW,
                bottom = bRatio * safeH
            )
        } else {
            val saved = loadCalibration().tableBounds
            if (saved.width > 100f && saved.height > 80f) saved else null
        }
    }

    fun clearManualTableBounds() {
        prefs.edit().putBoolean(KEY_HAS_MANUAL_BOUNDS, false).apply()
    }

    /**
     * Loads the user's fine-tuned X/Y pixel alignment nudge (persisted across app launches).
     */
    fun getScreenOffset(): Pair<Float, Float> {
        val ox = prefs.getFloat(KEY_OFFSET_X, 0f)
        val oy = prefs.getFloat(KEY_OFFSET_Y, 0f)
        return Pair(ox, oy)
    }

    /**
     * Saves the user's fine-tuned X/Y pixel alignment nudge for all future launches.
     */
    fun saveScreenOffset(offsetX: Float, offsetY: Float) {
        prefs.edit()
            .putFloat(KEY_OFFSET_X, offsetX.coerceIn(-300f, 300f))
            .putFloat(KEY_OFFSET_Y, offsetY.coerceIn(-300f, 300f))
            .apply()
    }

    fun resetScreenOffset() {
        prefs.edit()
            .putFloat(KEY_OFFSET_X, 0f)
            .putFloat(KEY_OFFSET_Y, 0f)
            .apply()
    }

    fun resetToDefaults(screenWidth: Int = 1080, screenHeight: Int = 720): CalibrationData {
        val tableH = screenHeight * 0.65f
        val tableW = (tableH * 1.98f).coerceAtMost(screenWidth * 0.66f)
        val marginX = (screenWidth - tableW) / 2f
        val top = screenHeight * 0.225f
        val defaults = CalibrationData(
            tableBounds = TableBounds(marginX, top, marginX + tableW, top + tableH),
            ballRadius = (tableH / 35f).coerceIn(12f, 34f),
            pocketRadius = (tableH / 35f * 1.75f).coerceIn(20f, 60f),
            rollingFriction = 0.025f,
            cushionRestitution = 0.85f,
            ballRestitution = 0.98f,
            spinMultiplier = 1.0f,
            forceMultiplier = 1.0f,
            bounceAngleFactor = 0.99f,
            cushionInsetOffset = 0f,
            collisionThrowDegrees = 0f,
            cueDeflectionOffsetDegrees = 0f,
            ghostRadiusScale = 1.0f,
            isAutoCalibrated = false
        )
        saveCalibration(defaults)
        return defaults
    }

    companion object {
        private const val PREFS_NAME = "aim_predictor_calibration"
        private const val KEY_TABLE_LEFT = "table_left"
        private const val KEY_TABLE_TOP = "table_top"
        private const val KEY_TABLE_RIGHT = "table_right"
        private const val KEY_TABLE_BOTTOM = "table_bottom"
        private const val KEY_BALL_RADIUS = "ball_radius"
        private const val KEY_POCKET_RADIUS = "pocket_radius"
        private const val KEY_ROLLING_FRICTION = "rolling_friction"
        private const val KEY_CUSHION_RESTITUTION = "cushion_restitution"
        private const val KEY_BALL_RESTITUTION = "ball_restitution"
        private const val KEY_SPIN_MULTIPLIER = "spin_multiplier"
        private const val KEY_FORCE_MULTIPLIER = "force_multiplier"
        private const val KEY_BOUNCE_ANGLE_FACTOR = "bounce_angle_factor"
        private const val KEY_CUSHION_INSET_OFFSET = "cushion_inset_offset"
        private const val KEY_COLLISION_THROW_DEG = "collision_throw_deg"
        private const val KEY_CUE_DEFLECTION_DEG = "cue_deflection_deg"
        private const val KEY_GHOST_RADIUS_SCALE = "ghost_radius_scale"
        private const val KEY_IS_AUTO = "is_auto"
        private const val KEY_ACTIVE_PROFILE = "active_profile"
        private const val KEY_GUIDELINE_STYLE = "guideline_style"
        private const val KEY_OPACITY_PERCENT = "opacity_percent"
        private const val KEY_AUTO_DIM = "auto_dim"
        private const val KEY_LINE_SCALE = "line_scale"
        private const val KEY_HAS_MANUAL_BOUNDS = "has_manual_bounds"
        private const val KEY_RATIO_LEFT = "ratio_table_left"
        private const val KEY_RATIO_TOP = "ratio_table_top"
        private const val KEY_RATIO_RIGHT = "ratio_table_right"
        private const val KEY_RATIO_BOTTOM = "ratio_table_bottom"
        private const val KEY_OFFSET_X = "screen_offset_x"
        private const val KEY_OFFSET_Y = "screen_offset_y"
    }
}
