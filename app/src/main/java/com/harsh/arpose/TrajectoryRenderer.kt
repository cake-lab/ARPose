package com.harsh.arpose

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class TrajectoryRenderer {
    private var program = 0
    private var positionAttribute = 0
    private var mvpMatrixUniform = 0
    private var colorUniform = 0

    // Optimization: Reduced buffer size to prevent high CPU usage on shift
    // 1500 points @ 30Hz = ~50 seconds of trail history.
    private val maxPoints = 1500
    private val coordsPerVertex = 3
    private var vertexBuffer: FloatBuffer? = null
    private var numPoints = 0

    // We keep a local float array to update data quickly
    private val pointData = FloatArray(maxPoints * coordsPerVertex)

    private val vertexShaderCode = """
        uniform mat4 u_MVP;
        attribute vec4 a_Position;
        void main() {
            gl_Position = u_MVP * a_Position;
        }
    """.trimIndent()

    private val fragmentShaderCode = """
        precision mediump float;
        uniform vec4 u_Color;
        void main() {
            gl_FragColor = u_Color;
        }
    """.trimIndent()

    fun createOnGlThread(context: Context) {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)

        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vertexShader)
            GLES20.glAttachShader(it, fragmentShader)
            GLES20.glLinkProgram(it)
        }

        positionAttribute = GLES20.glGetAttribLocation(program, "a_Position")
        mvpMatrixUniform = GLES20.glGetUniformLocation(program, "u_MVP")
        colorUniform = GLES20.glGetUniformLocation(program, "u_Color")

        // Allocate memory ONCE here
        val bb = ByteBuffer.allocateDirect(pointData.size * 4)
        bb.order(ByteOrder.nativeOrder())
        vertexBuffer = bb.asFloatBuffer()
    }

    fun updateData(x: Float, y: Float, z: Float) {
        // 1. Filter: Don't add points if we haven't moved (saves processing)
        if (numPoints > 0) {
            val lastIndex = (numPoints - 1) * coordsPerVertex
            val lastX = pointData[lastIndex]
            val lastY = pointData[lastIndex + 1]
            val lastZ = pointData[lastIndex + 2]

            val distSq = (x - lastX) * (x - lastX) + (y - lastY) * (y - lastY) + (z - lastZ) * (z - lastZ)
            // If moved less than 5mm, skip (0.005^2 = 0.000025)
            if (distSq < 0.000025) return
        }

        // 2. Buffer Management: Shift data if full
        if (numPoints >= maxPoints) {
            // Shift everything left by 1 point
            System.arraycopy(pointData, coordsPerVertex, pointData, 0, (maxPoints - 1) * coordsPerVertex)
            numPoints--
        }

        // 3. Add new point
        val index = numPoints * coordsPerVertex
        pointData[index] = x
        pointData[index + 1] = y
        pointData[index + 2] = z
        numPoints++

        // 4. Update OpenGL Buffer
        vertexBuffer?.clear()
        vertexBuffer?.put(pointData, 0, numPoints * coordsPerVertex)
        vertexBuffer?.position(0)
    }

    fun clear() {
        numPoints = 0
        vertexBuffer?.clear()
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray) {
        if (numPoints < 2 || vertexBuffer == null) return

        GLES20.glUseProgram(program)

        // Combine View and Projection matrices
        val mvpMatrix = FloatArray(16)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, viewMatrix, 0)

        // Pass transformations
        GLES20.glUniformMatrix4fv(mvpMatrixUniform, 1, false, mvpMatrix, 0)

        // Set color (Cyan)
        GLES20.glUniform4f(colorUniform, 0.0f, 1.0f, 1.0f, 1.0f)

        // Pass vertex data
        GLES20.glEnableVertexAttribArray(positionAttribute)
        GLES20.glVertexAttribPointer(positionAttribute, coordsPerVertex, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        // Draw Line Strip
        GLES20.glLineWidth(10f)
        GLES20.glDrawArrays(GLES20.GL_LINE_STRIP, 0, numPoints)

        GLES20.glDisableVertexAttribArray(positionAttribute)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}