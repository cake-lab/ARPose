package com.harsh.arpose.mounted

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

data class CalibResult(
    val n: Int, val p: DoubleArray, val q: DoubleArray, val stdMm: Double, val stdDeg: Double
) {
    val ok get() = n >= 5 && stdMm <= 2.0
}

/** Averages TRACKING poses over a window while the robot holds still. */
class PoseAverager {
    private val poses = ArrayList<Pose7>()
    val count get() = poses.size

    fun add(tracking: Boolean, p: Pose7?) {
        if (tracking && p != null) poses.add(p.normalized())
    }

    fun result(): CalibResult {
        val n = poses.size
        if (n == 0) return CalibResult(0, DoubleArray(3) { Double.NaN }, DoubleArray(4) { Double.NaN }, Double.NaN, Double.NaN)
        val mp = DoubleArray(3)
        for (o in poses) {
            mp[0] = mp[0] + o.px
            mp[1] = mp[1] + o.py
            mp[2] = mp[2] + o.pz
        }
        for (i in 0..2) mp[i] = mp[i] / n.toDouble()
        // sign-align every quaternion to the first one, sum, normalize
        val ref = poses[0]
        val mq = DoubleArray(4)
        for (o in poses) {
            val dot = o.qx * ref.qx + o.qy * ref.qy + o.qz * ref.qz + o.qw * ref.qw
            val s = if (dot < 0) -1.0 else 1.0
            mq[0] += s * o.qx; mq[1] += s * o.qy; mq[2] += s * o.qz; mq[3] += s * o.qw
        }
        val norm = sqrt(mq.sumOf { it * it })
        if (norm > 0) for (i in 0..3) mq[i] /= norm
        var ssMm = 0.0
        var ssDeg = 0.0
        for (o in poses) {
            val dx = o.px - mp[0]; val dy = o.py - mp[1]; val dz = o.pz - mp[2]
            ssMm += (dx * dx + dy * dy + dz * dz) * 1e6
            val dot = abs(o.qx * mq[0] + o.qy * mq[1] + o.qz * mq[2] + o.qw * mq[3]).coerceAtMost(1.0)
            val deg = Math.toDegrees(2 * acos(dot))
            ssDeg += deg * deg
        }
        return CalibResult(n, mp, mq, sqrt(ssMm / n), sqrt(ssDeg / n))
    }
}
