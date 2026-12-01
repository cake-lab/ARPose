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
    val minZ: Float, val maxZ: Float,
    // NEW: Home Pose & Orientation specific to the robot
    val homeX: Float, val homeY: Float, val homeZ: Float,
    val homeQx: Float, val homeQy: Float, val homeQz: Float, val homeQw: Float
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

    // NEW: Home Orientation Keys
    const val KEY_HOME_QX = "pref_home_qx"
    const val KEY_HOME_QY = "pref_home_qy"
    const val KEY_HOME_QZ = "pref_home_qz"
    const val KEY_HOME_QW = "pref_home_qw"

    // --- Defaults ---
    // OMX Defaults
    val DEFAULT_OMX = RobotConfig(
        minX = 0.15f, maxX = 0.28f,
        minY = -0.28f, maxY = 0.28f,
        minZ = 0.15f, maxZ = 0.28f,
        homeX = 0.20f, homeY = 0.0f, homeZ = 0.20f,
        homeQx = 0f, homeQy = 0f, homeQz = 0f, homeQw = 1f
    )

    // Piper Defaults (Home: 0.06, 0.0, 0.2 | Rot: 0, 0.67, 0, 0.75)
    val DEFAULT_PIPER = RobotConfig(
        minX = 0.005f, maxX = 0.30f,
        minY = -0.25f, maxY = 0.25f,
        minZ = 0.005f, maxZ = 0.40f,
        homeX = 0.06f, homeY = 0.0f, homeZ = 0.20f,
        homeQx = 0.0f, homeQy = 0.67f, homeQz = 0.0f, homeQw = 0.75f
    )

    // Mobile Defaults
    val DEFAULT_MOBILE = RobotConfig(
        minX = -10.0f, maxX = 10.0f,
        minY = -10.0f, maxY = 10.0f,
        minZ = -2.0f, maxZ = 2.0f,
        homeX = 0.0f, homeY = 0.0f, homeZ = 0.0f,
        homeQx = 0f, homeQy = 0f, homeQz = 0f, homeQw = 1f
    )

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
    // Home X/Y/Z: per-robot key first, then the single pre-v4 key (so an upgrade keeps the user's saved home), then default.
    private fun homeCoord(prefs: android.content.SharedPreferences, baseKey: String, mode: RobotMode, default: Float): Float {
        val modeKey = getModeKey(baseKey, mode)
        return when {
            prefs.contains(modeKey) -> safeGetFloat(prefs, modeKey, default)
            prefs.contains(baseKey) -> safeGetFloat(prefs, baseKey, default)
            else -> default
        }
    }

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
            maxZ = safeGetFloat(prefs, getModeKey(KEY_LIM_Z_MAX, mode), defaults.maxZ),
            homeX = homeCoord(prefs, KEY_HOME_X, mode, defaults.homeX),
            homeY = homeCoord(prefs, KEY_HOME_Y, mode, defaults.homeY),
            homeZ = homeCoord(prefs, KEY_HOME_Z, mode, defaults.homeZ),
            homeQx = safeGetFloat(prefs, getModeKey(KEY_HOME_QX, mode), defaults.homeQx),
            homeQy = safeGetFloat(prefs, getModeKey(KEY_HOME_QY, mode), defaults.homeQy),
            homeQz = safeGetFloat(prefs, getModeKey(KEY_HOME_QZ, mode), defaults.homeQz),
            homeQw = safeGetFloat(prefs, getModeKey(KEY_HOME_QW, mode), defaults.homeQw)
        )
    }

    fun getActiveConfig(context: Context): ActiveRobotConfig {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)

        // Determine Mode
        val modeStr = prefs.getString(KEY_ROBOT_MODE, RobotMode.OMX.name)
        val mode = try { RobotMode.valueOf(modeStr ?: "OMX") } catch(e: Exception) { RobotMode.OMX }

        // Get Defaults for fallback
        val defaults = when(mode) {
            RobotMode.OMX -> DEFAULT_OMX
            RobotMode.PIPER -> DEFAULT_PIPER
            RobotMode.MOBILE -> DEFAULT_MOBILE
        }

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

            // Safety: Clamp Indices to 0..2
            mapX = rawMapX.coerceIn(0, 2),
            mapY = rawMapY.coerceIn(0, 2),
            mapZ = rawMapZ.coerceIn(0, 2),

            invX = prefs.getBoolean(KEY_INV_X, false),
            invY = prefs.getBoolean(KEY_INV_Y, false),
            invZ = prefs.getBoolean(KEY_INV_Z, false),

            // Load Robot-Specific Limits
            minX = safeGetFloat(prefs, getModeKey(KEY_LIM_X_MIN, mode), defaults.minX),
            maxX = safeGetFloat(prefs, getModeKey(KEY_LIM_X_MAX, mode), defaults.maxX),
            minY = safeGetFloat(prefs, getModeKey(KEY_LIM_Y_MIN, mode), defaults.minY),
            maxY = safeGetFloat(prefs, getModeKey(KEY_LIM_Y_MAX, mode), defaults.maxY),
            minZ = safeGetFloat(prefs, getModeKey(KEY_LIM_Z_MIN, mode), defaults.minZ),
            maxZ = safeGetFloat(prefs, getModeKey(KEY_LIM_Z_MAX, mode), defaults.maxZ),

            // Load Robot-Specific Home Pose
            homeX = homeCoord(prefs, KEY_HOME_X, mode, defaults.homeX),
            homeY = homeCoord(prefs, KEY_HOME_Y, mode, defaults.homeY),
            homeZ = homeCoord(prefs, KEY_HOME_Z, mode, defaults.homeZ),

            // Load Robot-Specific Orientation
            homeQx = safeGetFloat(prefs, getModeKey(KEY_HOME_QX, mode), defaults.homeQx),
            homeQy = safeGetFloat(prefs, getModeKey(KEY_HOME_QY, mode), defaults.homeQy),
            homeQz = safeGetFloat(prefs, getModeKey(KEY_HOME_QZ, mode), defaults.homeQz),
            homeQw = safeGetFloat(prefs, getModeKey(KEY_HOME_QW, mode), defaults.homeQw)
        )
    }
}

data class ActiveRobotConfig(
    val ip: String, val port: String, val scale: Float, val steadiness: Float,
    val mapX: Int, val mapY: Int, val mapZ: Int,
    val invX: Boolean, val invY: Boolean, val invZ: Boolean,
    val minX: Float, val maxX: Float, val minY: Float, val maxY: Float, val minZ: Float, val maxZ: Float,
    // NEW: Home Pose Fields
    val homeX: Float, val homeY: Float, val homeZ: Float,
    // NEW: Home Orientation Fields
    val homeQx: Float, val homeQy: Float, val homeQz: Float, val homeQw: Float
)
