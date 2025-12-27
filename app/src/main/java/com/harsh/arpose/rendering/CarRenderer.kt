package com.harsh.arpose.rendering

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class CarRenderer {
    private var program = 0
    private var positionParam = 0
    private var colorParam = 0
    private var mvpMatrixParam = 0
    private var vertexBuffer: FloatBuffer? = null

    // Scale Factor: 0.15f makes the 2.0m car model appear ~30cm long (Desk size)
    private val SCALE_FACTOR = 0.15f

    // Simple Wireframe Car Geometry (approx 2.0m x 1.0m raw size)
    // Vertices (x, y, z) relative to car center
    private val CAR_VERTICES = floatArrayOf(
        // Chassis Bottom
        -1.0f, 0.0f, -0.5f,  1.0f, 0.0f, -0.5f,
        1.0f, 0.0f, -0.5f,  1.0f, 0.0f, 0.5f,
        1.0f, 0.0f, 0.5f,  -1.0f, 0.0f, 0.5f,
        -1.0f, 0.0f, 0.5f, -1.0f, 0.0f, -0.5f,

        // Chassis Top
        -1.0f, 0.5f, -0.5f,  1.0f, 0.5f, -0.5f,
        1.0f, 0.5f, -0.5f,  1.0f, 0.5f, 0.5f,
        1.0f, 0.5f, 0.5f,  -1.0f, 0.5f, 0.5f,
        -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, -0.5f,

        // Pillars (Connecting Top & Bottom)
        -1.0f, 0.0f, -0.5f, -1.0f, 0.5f, -0.5f,
        1.0f, 0.0f, -0.5f,  1.0f, 0.5f, -0.5f,
        1.0f, 0.0f, 0.5f,   1.0f, 0.5f, 0.5f,
        -1.0f, 0.0f, 0.5f,  -1.0f, 0.5f, 0.5f,

        // Roof / Cabin
        -0.5f, 0.5f, -0.4f, -0.3f, 0.9f, -0.4f, // Windshield L
        -0.3f, 0.9f, -0.4f,  0.3f, 0.9f, -0.4f, // Roof L
        0.3f, 0.9f, -0.4f,  0.5f, 0.5f, -0.4f, // Rear Window L

        -0.5f, 0.5f, 0.4f, -0.3f, 0.9f, 0.4f, // Windshield R
        -0.3f, 0.9f, 0.4f,  0.3f, 0.9f, 0.4f, // Roof R
        0.3f, 0.9f, 0.4f,  0.5f, 0.5f, 0.4f, // Rear Window R

        -0.3f, 0.9f, -0.4f, -0.3f, 0.9f, 0.4f, // Roof Cross bar Front
        0.3f, 0.9f, -0.4f,  0.3f, 0.9f, 0.4f   // Roof Cross bar Rear
    )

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

        positionParam = GLES20.glGetAttribLocation(program, "a_Position")
        mvpMatrixParam = GLES20.glGetUniformLocation(program, "u_MVP")
        colorParam = GLES20.glGetUniformLocation(program, "u_Color")

        val bb = ByteBuffer.allocateDirect(CAR_VERTICES.size * 4)
        bb.order(ByteOrder.nativeOrder())
        vertexBuffer = bb.asFloatBuffer()
        vertexBuffer?.put(CAR_VERTICES)
        vertexBuffer?.position(0)
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, modelMatrix: FloatArray) {
        if (vertexBuffer == null) return

        GLES20.glUseProgram(program)

        // --- SCALING LOGIC ---
        // Create a temporary matrix for the scaled model
        val scaledModelMatrix = FloatArray(16)
        // Copy the original anchor transform
        System.arraycopy(modelMatrix, 0, scaledModelMatrix, 0, 16)
        // Scale it down (uniform scale X, Y, Z)
        Matrix.scaleM(scaledModelMatrix, 0, SCALE_FACTOR, SCALE_FACTOR, SCALE_FACTOR)
        // ---------------------

        val mvpMatrix = FloatArray(16)
        val viewProjectionMatrix = FloatArray(16)

        // Calculate MVP
        Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
        // Use the SCALED matrix here
        Matrix.multiplyMM(mvpMatrix, 0, viewProjectionMatrix, 0, scaledModelMatrix, 0)

        GLES20.glUniformMatrix4fv(mvpMatrixParam, 1, false, mvpMatrix, 0)

        // Cyberpunk Cyan Color
        GLES20.glUniform4f(colorParam, 0.0f, 1.0f, 1.0f, 1.0f)

        GLES20.glEnableVertexAttribArray(positionParam)
        GLES20.glVertexAttribPointer(positionParam, 3, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glLineWidth(5.0f)
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, CAR_VERTICES.size / 3)

        GLES20.glDisableVertexAttribArray(positionParam)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}