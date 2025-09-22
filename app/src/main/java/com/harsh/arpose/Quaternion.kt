package com.harsh.arpose

/**
 * A helper object for performing quaternion mathematics.
 * Quaternions are represented as a FloatArray of size 4 (x, y, z, w).
 */
object Quaternion {

    /**
     * Multiplies two quaternions (q1 * q2).
     * The order is important for rotations.
     */
    fun multiply(q1: FloatArray, q2: FloatArray): FloatArray {
        val x = q1[3] * q2[0] + q1[0] * q2[3] + q1[1] * q2[2] - q1[2] * q2[1]
        val y = q1[3] * q2[1] - q1[0] * q2[2] + q1[1] * q2[3] + q1[2] * q2[0]
        val z = q1[3] * q2[2] + q1[0] * q2[1] - q1[1] * q2[0] + q1[2] * q2[3]
        val w = q1[3] * q2[3] - q1[0] * q2[0] - q1[1] * q2[1] - q1[2] * q2[2]
        return floatArrayOf(x, y, z, w)
    }

    /**
     * Rotates a 3D vector by a quaternion.
     */
    fun rotateVector(quat: FloatArray, vec: FloatArray): FloatArray {
        val qx = quat[0]
        val qy = quat[1]
        val qz = quat[2]
        val qw = quat[3]

        val vx = vec[0]
        val vy = vec[1]
        val vz = vec[2]

        // t = 2 * cross(q.xyz, v)
        val tx = 2 * (qy * vz - qz * vy)
        val ty = 2 * (qz * vx - qx * vz)
        val tz = 2 * (qx * vy - qy * vx)

        // v' = v + w * t + cross(q.xyz, t)
        val rotatedX = vx + qw * tx + (qy * tz - qz * ty)
        val rotatedY = vy + qw * ty + (qz * tx - qx * tz)
        val rotatedZ = vz + qw * tz + (qx * ty - qy * tx)

        return floatArrayOf(rotatedX, rotatedY, rotatedZ)
    }

    /**
     * Calculates the inverse of a unit quaternion.
     * For a unit quaternion, the inverse is its conjugate.
     */
    fun inverse(q: FloatArray): FloatArray {
        return floatArrayOf(-q[0], -q[1], -q[2], q[3])
    }
}

