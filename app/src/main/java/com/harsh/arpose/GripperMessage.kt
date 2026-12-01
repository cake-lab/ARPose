package com.harsh.arpose

import java.util.Locale

/** Gripper-only WebSocket message understood by websocket_bridge_4: {"gripper":<0..1>}. */
object GripperMessage {
    /** Returns the JSON for [value] (clamped to 0..1), or null if [value] is NaN/Infinite. */
    fun json(value: Float): String? {
        if (value.isNaN() || value.isInfinite()) return null
        val v = value.coerceIn(0f, 1f)
        return "{\"gripper\":" + String.format(Locale.US, "%.4f", v) + "}"
    }
}
