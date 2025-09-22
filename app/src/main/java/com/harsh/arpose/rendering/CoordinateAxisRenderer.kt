package com.harsh.arpose.rendering

import android.opengl.GLES30
import com.google.ar.core.Anchor
import com.google.ar.core.Pose
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * This class handles the rendering of the 3D coordinate axes.
 * It now contains the final, hard-coded transformation for ROS compatibility.
 */
class CoordinateAxisRenderer {

    private var vertexBuffer: FloatBuffer? = null
    private var program = 0
    private var positionAttrib = 0
    private var modelViewProjectionUniform: Int = 0
    private var colorUniform: Int = 0

    // The final, empirically-derived transformation from ARCore to ROS.
    private val arToRosPose = Pose.makeRotation(0.707f, 0f, -0.707f, 0f)

    fun createOnGlThread() {
        val vertexShader = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER)
        GLES30.glShaderSource(vertexShader, VERTEX_SHADER)
        GLES30.glCompileShader(vertexShader)

        val fragmentShader = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER)
        GLES30.glShaderSource(fragmentShader, FRAGMENT_SHADER)
        GLES30.glCompileShader(fragmentShader)

        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        GLES30.glLinkProgram(program)
        GLES30.glUseProgram(program)

        positionAttrib = GLES30.glGetAttribLocation(program, "a_Position")
        colorUniform = GLES30.glGetUniformLocation(program, "u_Color")
        modelViewProjectionUniform = GLES30.glGetUniformLocation(program, "u_ModelViewProjection")

        val bb = ByteBuffer.allocateDirect(AXIS_VERTICES.size * 4)
        bb.order(ByteOrder.nativeOrder())
        vertexBuffer = bb.asFloatBuffer()
        vertexBuffer?.put(AXIS_VERTICES)
        vertexBuffer?.position(0)
    }

    fun draw(anchor: Anchor?, viewMatrix: FloatArray, projectionMatrix: FloatArray) {
        if (anchor == null) return

        GLES30.glUseProgram(program)
        GLES30.glEnableVertexAttribArray(positionAttrib)
        GLES30.glVertexAttribPointer(positionAttrib, 3, GLES30.GL_FLOAT, false, 0, vertexBuffer)

        val transformedPose = anchor.pose.compose(arToRosPose)
        val modelMatrix = FloatArray(16)
        transformedPose.toMatrix(modelMatrix, 0)

        val modelViewMatrix = FloatArray(16)
        val modelViewProjectionMatrix = FloatArray(16)
        android.opengl.Matrix.multiplyMM(modelViewMatrix, 0, viewMatrix, 0, modelMatrix, 0)
        android.opengl.Matrix.multiplyMM(modelViewProjectionMatrix, 0, projectionMatrix, 0, modelViewMatrix, 0)

        GLES30.glUniformMatrix4fv(modelViewProjectionUniform, 1, false, modelViewProjectionMatrix, 0)

        // Draw the axes with their respective colors
        GLES30.glUniform4fv(colorUniform, 1, floatArrayOf(1.0f, 0.0f, 0.0f, 1.0f), 0)
        GLES30.glLineWidth(5.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, 2) // X-Axis (Red)

        GLES30.glUniform4fv(colorUniform, 1, floatArrayOf(0.0f, 1.0f, 0.0f, 1.0f), 0)
        GLES30.glLineWidth(5.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 2, 2) // Y-Axis (Green)

        GLES30.glUniform4fv(colorUniform, 1, floatArrayOf(0.0f, 0.0f, 1.0f, 1.0f), 0)
        GLES30.glLineWidth(5.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 4, 2) // Z-Axis (Blue)

        GLES30.glDisableVertexAttribArray(positionAttrib)
    }

    companion object {
        private const val AXIS_LENGTH = 0.1f // 10 cm long axes
        private val AXIS_VERTICES = floatArrayOf(
            0.0f, 0.0f, 0.0f, AXIS_LENGTH, 0.0f, 0.0f, // X-Axis
            0.0f, 0.0f, 0.0f, 0.0f, AXIS_LENGTH, 0.0f, // Y-Axis
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, AXIS_LENGTH  // Z-Axis
        )
        private const val VERTEX_SHADER = "uniform mat4 u_ModelViewProjection; attribute vec4 a_Position; void main() { gl_Position = u_ModelViewProjection * a_Position; }"
        private const val FRAGMENT_SHADER = "precision mediump float; uniform vec4 u_Color; void main() { gl_FragColor = u_Color; }"
    }
}

