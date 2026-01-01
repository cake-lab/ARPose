package com.harsh.arpose

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

// --- Shared Definitions ---
enum class RobotMode(val label: String) {
    OMX("OMX Arm"),
    PIPER("PiPER Arm"),
    MOBILE("Mobile Robot")
}

data class RobotConfig(
    val minX: Float, val maxX: Float,
    val minY: Float, val maxY: Float,
    val minZ: Float, val maxZ: Float
)

enum class AppState {
    ROBOT_SELECTION,
    WAITING_FOR_CONNECTION,
    WAITING_FOR_STEADY,
    SETTING_ORIGIN,
    OPERATING,
    PAUSED_DISCONNECTED,
    PAUSED_TRACKING_LOST
}

object AppConfig {
    // --- Keys ---
    const val KEY_ROBOT_MODE = "pref_robot_mode"
    const val KEY_ROBOT_IP = "pref_robot_ip"
    const val KEY_ROBOT_PORT = "pref_robot_port"

    const val KEY_SCALE = "pref_motion_scale"
    private const val KEY_STEADINESS = "pref_steadiness"

    // Axis Mapping
    const val KEY_MAP_X = "pref_map_x"
    const val KEY_MAP_Y = "pref_map_y"
    const val KEY_MAP_Z = "pref_map_z"

    // Inversion
    const val KEY_INV_X = "pref_inv_x"
    const val KEY_INV_Y = "pref_inv_y"
    const val KEY_INV_Z = "pref_inv_z"

    // Limits
    const val KEY_LIM_X_MIN = "pref_lim_x_min"
    const val KEY_LIM_X_MAX = "pref_lim_x_max"
    const val KEY_LIM_Y_MIN = "pref_lim_y_min"
    const val KEY_LIM_Y_MAX = "pref_lim_y_max"
    const val KEY_LIM_Z_MIN = "pref_lim_z_min"
    const val KEY_LIM_Z_MAX = "pref_lim_z_max"

    // NEW: Home Pose Keys (Relative Control Origin)
    const val KEY_HOME_X = "pref_home_x"
    const val KEY_HOME_Y = "pref_home_y"
    const val KEY_HOME_Z = "pref_home_z"

    // --- Defaults ---
    val DEFAULT_OMX = RobotConfig(0.15f, 0.28f, -0.28f, 0.28f, 0.15f, 0.28f)
    val DEFAULT_PIPER = RobotConfig(0.005f, 0.30f, -0.25f, 0.25f, 0.005f, 0.40f)
    val DEFAULT_MOBILE = RobotConfig(-10.0f, 10.0f, -10.0f, 10.0f, -2.0f, 2.0f)

    // --- Helpers ---
    fun getModeKey(baseKey: String, mode: RobotMode) = "${baseKey}_${mode.name}"

    private fun safeGetFloat(prefs: SharedPreferences, key: String, def: Float): Float {
        return try {
            if (prefs.contains(key)) prefs.getFloat(key, def) else def
        } catch (e: Exception) {
            prefs.getString(key, null)?.toFloatOrNull() ?: def
        }
    }

    private fun safeGetInt(prefs: SharedPreferences, key: String, def: Int): Int {
        return try {
            if (prefs.contains(key)) prefs.getInt(key, def) else def
        } catch (e: Exception) {
            prefs.getString(key, null)?.toIntOrNull() ?: def
        }
    }

    // --- Logic to get Config for a specific Mode (Saved vs Default) ---
    fun getSavedRobotConfig(context: Context, mode: RobotMode): RobotConfig {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val defaults = when(mode) {
            RobotMode.OMX -> DEFAULT_OMX
            RobotMode.PIPER -> DEFAULT_PIPER
            RobotMode.MOBILE -> DEFAULT_MOBILE
        }

        return RobotConfig(
            minX = safeGetFloat(prefs, getModeKey(KEY_LIM_X_MIN, mode), defaults.minX),
            maxX = safeGetFloat(prefs, getModeKey(KEY_LIM_X_MAX, mode), defaults.maxX),
            minY = safeGetFloat(prefs, getModeKey(KEY_LIM_Y_MIN, mode), defaults.minY),
            maxY = safeGetFloat(prefs, getModeKey(KEY_LIM_Y_MAX, mode), defaults.maxY),
            minZ = safeGetFloat(prefs, getModeKey(KEY_LIM_Z_MIN, mode), defaults.minZ),
            maxZ = safeGetFloat(prefs, getModeKey(KEY_LIM_Z_MAX, mode), defaults.maxZ)
        )
    }

    // VULNERABILITY FIX 10: Configuration Integrity
    // Validates all values loaded from disk to prevent runtime crashes (IndexOutOfBounds)
    // or physics violations (Scale=0) if prefs are corrupted.
    fun getActiveConfig(context: Context): ActiveRobotConfig {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)

        val rawMapX = safeGetInt(prefs, KEY_MAP_X, 0)
        val rawMapY = safeGetInt(prefs, KEY_MAP_Y, 1)
        val rawMapZ = safeGetInt(prefs, KEY_MAP_Z, 2)

        val rawScale = safeGetFloat(prefs, KEY_SCALE, 1.0f)

        return ActiveRobotConfig(
            ip = prefs.getString(KEY_ROBOT_IP, "192.168.1.55") ?: "192.168.1.55",
            port = prefs.getString(KEY_ROBOT_PORT, "8765") ?: "8765",

            // Safety: Clamp Scale to sane limits
            scale = rawScale.coerceIn(0.01f, 10.0f),

            steadiness = safeGetFloat(prefs, KEY_STEADINESS, 0.3f),

            // Safety: Clamp Indices to 0..2 to prevent MainViewModel crash
            mapX = rawMapX.coerceIn(0, 2),
            mapY = rawMapY.coerceIn(0, 2),
            mapZ = rawMapZ.coerceIn(0, 2),

            invX = prefs.getBoolean(KEY_INV_X, false),
            invY = prefs.getBoolean(KEY_INV_Y, false),
            invZ = prefs.getBoolean(KEY_INV_Z, false),

            minX = safeGetFloat(prefs, KEY_LIM_X_MIN, DEFAULT_OMX.minX),
            maxX = safeGetFloat(prefs, KEY_LIM_X_MAX, DEFAULT_OMX.maxX),
            minY = safeGetFloat(prefs, KEY_LIM_Y_MIN, DEFAULT_OMX.minY),
            maxY = safeGetFloat(prefs, KEY_LIM_Y_MAX, DEFAULT_OMX.maxY),
            minZ = safeGetFloat(prefs, KEY_LIM_Z_MIN, DEFAULT_OMX.minZ),
            maxZ = safeGetFloat(prefs, KEY_LIM_Z_MAX, DEFAULT_OMX.maxZ),

            // NEW: Load Home Pose
            homeX = safeGetFloat(prefs, KEY_HOME_X, 0.0f),
            homeY = safeGetFloat(prefs, KEY_HOME_Y, 0.0f),
            homeZ = safeGetFloat(prefs, KEY_HOME_Z, 0.0f)
        )
    }
}

data class ActiveRobotConfig(
    val ip: String, val port: String, val scale: Float, val steadiness: Float,
    val mapX: Int, val mapY: Int, val mapZ: Int,
    val invX: Boolean, val invY: Boolean, val invZ: Boolean,
    val minX: Float, val maxX: Float, val minY: Float, val maxY: Float, val minZ: Float, val maxZ: Float,
    // NEW: Home Pose Fields
    val homeX: Float, val homeY: Float, val homeZ: Float
)