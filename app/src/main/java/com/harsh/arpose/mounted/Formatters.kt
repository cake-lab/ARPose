package com.harsh.arpose.mounted

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

/** One ARCore frame as seen by the recorder. [world] is null when no pose is available. */
data class FrameSample(
    val tArcoreNs: Long,
    val tElapsedNs: Long,
    val tracking: Boolean,
    val failure: String,
    val world: Pose7?,
    val arcoreSessionUid: String
)

object CsvRowFormatter {
    const val HEADER =
        "t_arcore_ns,t_elapsed_ns,t_orin_ns,tracking,failure,wx,wy,wz,wqx,wqy,wqz,wqw," +
            "rx,ry,rz,rqx,rqy,rqz,rqw,jump_mm,jump"

    private fun f(v: Double) = if (v.isNaN() || v.isInfinite()) "NaN" else String.format(Locale.US, "%.6f", v)

    private fun pose(p: Pose7?): String {
        if (p == null) return ",,,,,,"
        val n = p.normalized()
        return listOf(n.px, n.py, n.pz, n.qx, n.qy, n.qz, n.qw).joinToString(",") { f(it) }
    }

    /** [world] null = no pose ever seen (NaN); [rel] null = origin not set (empty fields). */
    fun format(
        tArcoreNs: Long, tElapsedNs: Long, tOrinNs: Long,
        tracking: Boolean, failure: String,
        world: Pose7?, rel: Pose7?, jumpMm: Double?, jump: Boolean
    ): String {
        val w = if (world == null) List(7) { "NaN" }.joinToString(",") else pose(world)
        val jm = if (jumpMm == null) "" else String.format(Locale.US, "%.1f", jumpMm)
        return "$tArcoreNs,$tElapsedNs,$tOrinNs,${if (tracking) 1 else 0},${failure.replace(Regex("[,\r\n]"), "_")},$w,${pose(rel)},$jm,${if (jump) 1 else 0}"
    }
}

object EventLineFormatter {
    fun format(tArcoreNs: Long, tElapsedNs: Long, tOrinNs: Long, label: String) =
        "#EVENT,$tArcoreNs,$tElapsedNs,$tOrinNs,$label"
}

object RunFileNamer {
    private val ts = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC)
    fun name(runId: String, utcMs: Long) = "arpose_${runId}_${ts.format(Instant.ofEpochMilli(utcMs))}.csv"
    fun eventsName(sessionId: String, utcMs: Long) =
        "arpose_${sessionId}_events_${ts.format(Instant.ofEpochMilli(utcMs))}.txt"
}

/** Reconnect delays: 1, 2, 4, 8, 16, 30, 30... seconds; [reset] after a success. */
class Backoff {
    private var attempt = 0
    fun nextSeconds(): Long {
        val s = if (attempt >= 5) 30L else 1L shl attempt
        attempt = min(attempt + 1, 5)
        return s
    }
    fun reset() { attempt = 0 }
}

/** Keeps the offset (orin - phone elapsed clock) of the minimum-RTT sample. */
class TimeSyncEstimator(private val window: Int = 24) {
    @Volatile var offsetNs = 0L; private set
    @Volatile var minRttNs = Long.MAX_VALUE; private set
    @Volatile var samples = 0; private set
    private val recent = ArrayDeque<Pair<Long, Long>>() // (rtt, offset), newest last; old samples age out
    val uncertaintyNs get() = if (samples == 0) Long.MAX_VALUE else minRttNs / 2

    @Synchronized fun addSample(rttNs: Long, offsetNs: Long) {
        if (rttNs <= 0) return
        recent.addLast(rttNs to offsetNs)
        while (recent.size > window) recent.removeFirst()
        val best = recent.minByOrNull { it.first }!!
        minRttNs = best.first; this.offsetNs = best.second; samples = recent.size
    }
    @Synchronized fun reset() { recent.clear(); offsetNs = 0; minRttNs = Long.MAX_VALUE; samples = 0 }
}

class JumpDetector(private val thresholdMm: Double = 20.0) {
    private var last: Pose7? = null
    var jumps = 0; private set
    var maxJumpMm = 0.0; private set

    /** Returns jump_mm for a TRACKING row (null for the first or for lost frames). */
    fun onSample(tracking: Boolean, p: Pose7?): Double? {
        if (!tracking || p == null) return null
        val prev = last
        last = p
        if (prev == null) return null
        val d = Math.sqrt(
            (p.px - prev.px).let { it * it } + (p.py - prev.py).let { it * it } + (p.pz - prev.pz).let { it * it }
        ) * 1000.0
        if (d > thresholdMm) jumps++
        if (d > maxJumpMm) maxJumpMm = d
        return d
    }
    fun isJump(mm: Double?) = mm != null && mm > thresholdMm
}
