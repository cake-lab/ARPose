package com.harsh.arpose.mounted

import kotlin.math.sqrt

/** Position (m) + quaternion (x,y,z,w) in ARCore axes. */
data class Pose7(
    val px: Double, val py: Double, val pz: Double,
    val qx: Double, val qy: Double, val qz: Double, val qw: Double
) {
    fun normalized(): Pose7 {
        val n = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        if (n == 0.0 || n.isNaN()) return this
        return copy(qx = qx / n, qy = qy / n, qz = qz / n, qw = qw / n)
    }

    /** This pose expressed in the frame of [origin]. */
    fun relativeTo(origin: Pose7): Pose7 {
        val o = origin.normalized()
        val w = this.normalized()
        // conj(qo) applied to (p - po)
        val dx = px - o.px; val dy = py - o.py; val dz = pz - o.pz
        val cx = -o.qx; val cy = -o.qy; val cz = -o.qz; val cw = o.qw
        // v' = q v q^-1 with q = conj(qo)
        val tx = 2 * (cy * dz - cz * dy)
        val ty = 2 * (cz * dx - cx * dz)
        val tz = 2 * (cx * dy - cy * dx)
        val rx = dx + cw * tx + (cy * tz - cz * ty)
        val ry = dy + cw * ty + (cz * tx - cx * tz)
        val rz = dz + cw * tz + (cx * ty - cy * tx)
        // q_rel = conj(qo) * qw
        val qx = cw * w.qx + cx * w.qw + cy * w.qz - cz * w.qy
        val qy = cw * w.qy - cx * w.qz + cy * w.qw + cz * w.qx
        val qz = cw * w.qz + cx * w.qy - cy * w.qx + cz * w.qw
        val qw = cw * w.qw - cx * w.qx - cy * w.qy - cz * w.qz
        return Pose7(rx, ry, rz, qx, qy, qz, qw).normalized()
    }

    companion object {
        val IDENTITY = Pose7(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)
    }
}
