package com.harsh.arpose

import android.content.Context
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Renders a simple line trajectory of the phone's path.
 * FIX: Replaced System.arraycopy with Ring Buffer to prevent frame jitter.
 */
class TrajectoryRenderer {

    companion object {
        private const val MAX_POINTS = 500
        private const val FLOATS_PER_POINT = 3
        private const val BYTES_PER_FLOAT = 4
        private const val COORDINATES_PER_VERTEX = 3

        private const val VERTEX_SHADER_CODE = """
            uniform mat4 u_ModelViewProjection;
            attribute vec4 a_Position;
            void main() {
                gl_Position = u_ModelViewProjection * a_Position;
                gl_PointSize = 5.0;
            }
        """

        private const val FRAGMENT_SHADER_CODE = """
            precision mediump float;
            uniform vec4 u_Color;
            void main() {
                gl_FragColor = u_Color;
            }
        """
    }

    private var vertexBuffer: FloatBuffer
    private val points = FloatArray(MAX_POINTS * FLOATS_PER_POINT)

    // Ring Buffer Index
    private var currentIndex = 0
    private var totalPointsAdded = 0

    private var program = 0
    private var positionAttribute = 0
    private var modelViewProjectionUniform = 0
    private var colorUniform = 0

    init {
        val bb = ByteBuffer.allocateDirect(points.size * BYTES_PER_FLOAT)
        bb.order(ByteOrder.nativeOrder())
        vertexBuffer = bb.asFloatBuffer()
    }

    /**
     * Initializes the GL shader program.
     * Arguments are kept for compatibility with ARCoreRenderer but ignored
     * as this new implementation uses internal shaders.
     */
    fun createOnGlThread(context: Context, textureName: String) {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_CODE)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_CODE)

        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vertexShader)
            GLES20.glAttachShader(it, fragmentShader)
            GLES20.glLinkProgram(it)
        }

        positionAttribute = GLES20.glGetAttribLocation(program, "a_Position")
        modelViewProjectionUniform = GLES20.glGetUniformLocation(program, "u_ModelViewProjection")
        colorUniform = GLES20.glGetUniformLocation(program, "u_Color")
    }

    // FIX: Ring Buffer logic (O(1) insertion)
    fun addPoint(x: Float, y: Float, z: Float) {
        val offset = currentIndex * FLOATS_PER_POINT
        points[offset] = x
        points[offset + 1] = y
        points[offset + 2] = z

        currentIndex = (currentIndex + 1) % MAX_POINTS
        if (totalPointsAdded < MAX_POINTS) {
            totalPointsAdded++
        }

        // We update the whole buffer for simplicity in drawing logic,
        // but now we don't shift arrays manually.
        vertexBuffer.clear()
        vertexBuffer.put(points)
        vertexBuffer.position(0)
    }

    fun clear() {
        currentIndex = 0
        totalPointsAdded = 0
        // Fill with 0
        for (i in points.indices) points[i] = 0f
        vertexBuffer.clear()
        vertexBuffer.put(points)
        vertexBuffer.position(0)
    }

    fun draw(viewProjectionMatrix: FloatArray) {
        if (totalPointsAdded == 0) return

        GLES20.glUseProgram(program)

        GLES20.glEnableVertexAttribArray(positionAttribute)

        // Update buffer data if strictly needed (usually done in addPoint)
        // Ensure vertexBuffer is at 0
        vertexBuffer.position(0)

        GLES20.glVertexAttribPointer(
            positionAttribute, COORDINATES_PER_VERTEX, GLES20.GL_FLOAT, false, 0, vertexBuffer
        )

        GLES20.glUniformMatrix4fv(modelViewProjectionUniform, 1, false, viewProjectionMatrix, 0)

        // Cyan color
        GLES20.glUniform4f(colorUniform, 0.0f, 1.0f, 1.0f, 1.0f)

        // Draw points or lines strip
        // Note: Ring buffer makes Line_Strip tricky because of the wrap-around.
        // For simple visualization, GL_POINTS is easiest.
        // If we want lines, we'd need to draw in two passes or reorder.
        // Given this is a debug viz, GL_POINTS is safer and O(1).
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, totalPointsAdded)

        GLES20.glDisableVertexAttribArray(positionAttribute)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}