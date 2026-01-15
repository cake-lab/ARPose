package com.harsh.arpose

import kotlin.math.abs

object PoseUtils {
    /**
     * Rotates a vector 'v' by quaternion 'q'.
     * Includes safety check for zero vectors.
     */
    fun rotateVector(q: FloatArray, v: FloatArray): FloatArray {
        // Extract vector components
        val x = v[0]
        val y = v[1]
        val z = v[2]

        // Safety: If vector is essentially zero, return zero immediately
        // This prevents math errors if q is also malformed
        if (abs(x) < 1e-6f && abs(y) < 1e-6f && abs(z) < 1e-6f) {
            return floatArrayOf(0f, 0f, 0f)
        }

        // Extract quaternion components
        val qx = q[0]
        val qy = q[1]
        val qz = q[2]
        val qw = q[3]

        // Calculate the result of q * v * q'
        // derived from: v' = q * v * q_inverse (assuming unit quaternion)
        val ix = qw * x + qy * z - qz * y
        val iy = qw * y + qz * x - qx * z
        val iz = qw * z + qx * y - qy * x
        val iw = -qx * x - qy * y - qz * z

        val result = FloatArray(3)
        result[0] = ix * qw + iw * -qx + iy * -qz - iz * -qy
        result[1] = iy * qw + iw * -qy + iz * -qx - ix * -qz
        result[2] = iz * qw + iw * -qz + ix * -qy - iy * -qx

        return result
    }

    /**
     * Calculates the inverse of a quaternion.
     * Hardened against division by zero.
     */
    fun inverse(q: FloatArray): FloatArray {
        val x = q[0]
        val y = q[1]
        val z = q[2]
        val w = q[3]
        val normSq = x * x + y * y + z * z + w * w

        // FIXED: Use epsilon check instead of exact zero
        // If quaternion is invalid/zero, return Identity (0,0,0,1)
        if (normSq < 1.0e-6f) {
            return floatArrayOf(0f, 0f, 0f, 1f)
        }

        val invNormSq = 1.0f / normSq
        return floatArrayOf(-x * invNormSq, -y * invNormSq, -z * invNormSq, w * invNormSq)
    }

    fun multiply(q1: FloatArray, q2: FloatArray): FloatArray {
        val x1 = q1[0]; val y1 = q1[1]; val z1 = q1[2]; val w1 = q1[3]
        val x2 = q2[0]; val y2 = q2[1]; val z2 = q2[2]; val w2 = q2[3]

        val out = FloatArray(4)
        out[0] = w1 * x2 + x1 * w2 + y1 * z2 - z1 * y2
        out[1] = w1 * y2 - x1 * z2 + y1 * w2 + z1 * x2
        out[2] = w1 * z2 + x1 * y2 - y1 * x2 + z1 * w2
        out[3] = w1 * w2 - x1 * x2 - y1 * y2 - z1 * z2
        return out
    }
}