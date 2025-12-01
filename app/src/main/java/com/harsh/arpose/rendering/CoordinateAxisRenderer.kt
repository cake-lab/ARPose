package com.harsh.arpose

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class CoordinateAxisRenderer {
    private var program = 0
    private var positionParam = 0
    private var colorParam = 0
    private var mvpMatrixParam = 0
    private var vertexBuffer: FloatBuffer? = null
    private var colorBuffer: FloatBuffer? = null

    // X=Red, Y=Green, Z=Blue
    private val VERTEX_DATA = floatArrayOf(
        0.0f, 0.0f, 0.0f,  1.0f, 0.0f, 0.0f, // X axis
        0.0f, 0.0f, 0.0f,  0.0f, 1.0f, 0.0f, // Y axis
        0.0f, 0.0f, 0.0f,  0.0f, 0.0f, 1.0f  // Z axis
    )

    private val COLOR_DATA = floatArrayOf(
        1.0f, 0.0f, 0.0f, 1.0f,  1.0f, 0.0f, 0.0f, 1.0f,
        0.0f, 1.0f, 0.0f, 1.0f,  0.0f, 1.0f, 0.0f, 1.0f,
        0.0f, 0.0f, 1.0f, 1.0f,  0.0f, 0.0f, 1.0f, 1.0f
    )

    private val vertexShaderCode = """
        uniform mat4 u_MVP;
        attribute vec4 a_Position;
        attribute vec4 a_Color;
        varying vec4 v_Color;
        void main() {
            gl_Position = u_MVP * a_Position;
            v_Color = a_Color;
            gl_PointSize = 5.0;
        }
    """.trimIndent()

    private val fragmentShaderCode = """
        precision mediump float;
        varying vec4 v_Color;
        void main() {
            gl_FragColor = v_Color;
        }
    """.trimIndent()

    fun createOnGlThread(context: Context) {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)

        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)

        positionParam = GLES20.glGetAttribLocation(program, "a_Position")
        colorParam = GLES20.glGetAttribLocation(program, "a_Color")
        mvpMatrixParam = GLES20.glGetUniformLocation(program, "u_MVP")

        val bbVertices = ByteBuffer.allocateDirect(VERTEX_DATA.size * 4)
        bbVertices.order(ByteOrder.nativeOrder())
        vertexBuffer = bbVertices.asFloatBuffer()
        vertexBuffer?.put(VERTEX_DATA)
        vertexBuffer?.position(0)

        val bbColors = ByteBuffer.allocateDirect(COLOR_DATA.size * 4)
        bbColors.order(ByteOrder.nativeOrder())
        colorBuffer = bbColors.asFloatBuffer()
        colorBuffer?.put(COLOR_DATA)
        colorBuffer?.position(0)
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, modelMatrix: FloatArray) {
        if (vertexBuffer == null || colorBuffer == null) return

        GLES20.glUseProgram(program)

        val mvpMatrix = FloatArray(16)
        val viewProjectionMatrix = FloatArray(16)
        Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, viewProjectionMatrix, 0, modelMatrix, 0)

        GLES20.glUniformMatrix4fv(mvpMatrixParam, 1, false, mvpMatrix, 0)

        GLES20.glVertexAttribPointer(positionParam, 3, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glVertexAttribPointer(colorParam, 4, GLES20.GL_FLOAT, false, 0, colorBuffer)

        GLES20.glEnableVertexAttribArray(positionParam)
        GLES20.glEnableVertexAttribArray(colorParam)

        GLES20.glLineWidth(5.0f)
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 6)

        GLES20.glDisableVertexAttribArray(positionParam)
        GLES20.glDisableVertexAttribArray(colorParam)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}