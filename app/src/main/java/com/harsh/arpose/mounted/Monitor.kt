package com.harsh.arpose.mounted

import kotlin.math.sqrt

/** Emits at most [hz] events per second from a stream of frame timestamps; hz = 0 emits nothing. */
class MonitorThrottle {
    var hz = 0; private set
    private var nextNs = Long.MIN_VALUE

    fun setRate(hz: Int) { this.hz = hz; nextNs = Long.MIN_VALUE }

    fun shouldEmit(tElapsedNs: Long): Boolean {
        if (hz <= 0) return false
        val interval = 1_000_000_000L / hz
        if (nextNs == Long.MIN_VALUE) { nextNs = tElapsedNs + interval; return true }
        // 2 ms slack so a 33.3 ms frame cadence lands on the 100 ms grid instead of slipping to 133 ms
        if (tElapsedNs + 2_000_000L < nextNs) return false
        nextNs += interval
        if (nextNs <= tElapsedNs) nextNs = tElapsedNs + interval // never burst after a gap
        return true
    }
}

/** Sliding window of recent frames, used for the tracking-ok and still-drift preflight checks. */
class StillWindow(private val windowNs: Long = 3_000_000_000L) {
    private class S(val t: Long, val tracking: Boolean, val p: Pose7?)
    private val q = ArrayDeque<S>()

    fun add(tElapsedNs: Long, tracking: Boolean, p: Pose7?) {
        q.addLast(S(tElapsedNs, tracking, p))
        while (q.isNotEmpty() && tElapsedNs - q.first().t > windowNs) q.removeFirst()
    }

    /** True when the window spans >= windowNs and every frame in it is TRACKING. */
    fun trackingOk(): Boolean = q.size >= 2 && q.last().t - q.first().t >= windowNs - 200_000_000L && q.all { it.tracking }

    /** Largest distance (mm) of any TRACKING pose in the window from their centroid; null if none. */
    fun driftMm(): Double? {
        val ps = q.mapNotNull { if (it.tracking) it.p else null }
        if (ps.isEmpty()) return null
        val cx = ps.sumOf { it.px } / ps.size
        val cy = ps.sumOf { it.py } / ps.size
        val cz = ps.sumOf { it.pz } / ps.size
        return ps.maxOf { sqrt((it.px - cx) * (it.px - cx) + (it.py - cy) * (it.py - cy) + (it.pz - cz) * (it.pz - cz)) } * 1000.0
    }
}

object Preflight {
    private val THERMAL = listOf("NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")

    fun evaluate(
        trackingOk: Boolean, fps: Double, battery: Int?, charging: Boolean?, thermal: String?,
        freeMb: Long?, syncRttMs: Double?, sessionId: String?, sessionBroken: Boolean, driftMm: Double?
    ): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        val failed = ArrayList<String>()
        fun check(name: String, ok: Boolean) { m[name] = ok; if (!ok) failed.add(name) }
        check("tracking_ok", trackingOk)
        m["fps"] = fps; check("fps_ok", fps >= 25.0)
        m["battery"] = battery; m["charging"] = charging
        check("battery_ok", charging == true || (battery != null && battery >= 30))
        m["thermal"] = thermal
        check("thermal_ok", thermal != null && THERMAL.indexOf(thermal).let { it in 0..2 })
        m["free_mb"] = freeMb; check("storage_ok", freeMb != null && freeMb >= 500)
        m["sync_rtt_ms"] = syncRttMs; check("sync_ok", syncRttMs != null && syncRttMs <= 50.0)
        m["session_id"] = sessionId; check("session_ok", sessionId != null && !sessionBroken)
        val d = driftMm?.let { Math.round(it * 10) / 10.0 }
        m["still_drift_mm"] = d; check("drift_ok", d != null && d <= 2.0)
        m["ok"] = failed.isEmpty()
        m["failed"] = failed
        return m
    }
}
