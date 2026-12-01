package com.harsh.arpose.mounted

/** Resolves the launch mode and server from adb extras and persisted settings, before the first connect. */
object LaunchConfig {
    const val DEFAULT_SERVER = "ws://192.168.1.55:8775/arpose"

    data class Result(val mounted: Boolean, val server: String)

    /** Extras win over saved prefs; `mode=teleop` explicitly leaves Mounted mode. */
    fun resolve(extraMode: String?, extraServer: String?, prefMounted: Boolean, prefServer: String?): Result {
        val mounted = when (extraMode) {
            "mounted" -> true
            "teleop" -> false
            else -> prefMounted
        }
        val server = extraServer?.takeIf { it.isNotBlank() } ?: prefServer?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER
        return Result(mounted, server)
    }
}
