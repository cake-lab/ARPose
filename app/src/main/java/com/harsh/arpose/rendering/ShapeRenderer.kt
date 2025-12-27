package com.harsh.arpose.rendering

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class ShapeRenderer {
    private var program = 0
    private var positionParam = 0
    private var colorParam = 0
    private var mvpMatrixParam = 0

    // Buffers for each shape
    private var bufferCube: FloatBuffer? = null
    private var bufferPyramid: FloatBuffer? = null
    private var bufferPrism: FloatBuffer? = null
    private var bufferDiamond: FloatBuffer? = null
    private var bufferCar: FloatBuffer? = null

    // State
    private var currentBuffer: FloatBuffer? = null
    private var currentColor = floatArrayOf(0f, 1f, 1f, 1f) // Default Cyan
    private var currentVertexCount = 0

    // Scale Factor: Shrink raw meters to desk size (approx 30cm)
    private val SCALE_FACTOR = 0.15f

    // --- GEOMETRY DEFINITIONS (Y=0 is bottom) ---

    // A: CUBE (12 Lines)
    private val CUBE_COORDS = floatArrayOf(
        -1f,0f,-1f, 1f,0f,-1f,  1f,0f,-1f, 1f,0f,1f,  1f,0f,1f, -1f,0f,1f,  -1f,0f,1f, -1f,0f,-1f, // Bottom
        -1f,2f,-1f, 1f,2f,-1f,  1f,2f,-1f, 1f,2f,1f,  1f,2f,1f, -1f,2f,1f,  -1f,2f,1f, -1f,2f,-1f, // Top
        -1f,0f,-1f, -1f,2f,-1f, 1f,0f,-1f, 1f,2f,-1f, 1f,0f,1f, 1f,2f,1f,   -1f,0f,1f, -1f,2f,1f   // Pillars
    )

    // B: PYRAMID (8 Lines)
    private val PYRAMID_COORDS = floatArrayOf(
        -1f,0f,-1f, 1f,0f,-1f,  1f,0f,-1f, 1f,0f,1f,  1f,0f,1f, -1f,0f,1f,  -1f,0f,1f, -1f,0f,-1f, // Base
        -1f,0f,-1f, 0f,2f,0f,   1f,0f,-1f, 0f,2f,0f,  1f,0f,1f, 0f,2f,0f,   -1f,0f,1f, 0f,2f,0f    // Sides
    )

    // C: HEX PRISM (18 Lines) - Approximated cylinder
    private val PRISM_COORDS = floatArrayOf(
        // Bottom Loop (Hexagon)
        1f,0f,0f, 0.5f,0f,0.86f,  0.5f,0f,0.86f, -0.5f,0f,0.86f,  -0.5f,0f,0.86f, -1f,0f,0f,
        -1f,0f,0f, -0.5f,0f,-0.86f, -0.5f,0f,-0.86f, 0.5f,0f,-0.86f, 0.5f,0f,-0.86f, 1f,0f,0f,
        // Top Loop
        1f,2f,0f, 0.5f,2f,0.86f,  0.5f,2f,0.86f, -0.5f,2f,0.86f,  -0.5f,2f,0.86f, -1f,2f,0f,
        -1f,2f,0f, -0.5f,2f,-0.86f, -0.5f,2f,-0.86f, 0.5f,2f,-0.86f, 0.5f,2f,-0.86f, 1f,2f,0f,
        // Verticals
        1f,0f,0f, 1f,2f,0f,  0.5f,0f,0.86f, 0.5f,2f,0.86f,  -0.5f,0f,0.86f, -0.5f,2f,0.86f,
        -1f,0f,0f, -1f,2f,0f, -0.5f,0f,-0.86f, -0.5f,2f,-0.86f, 0.5f,0f,-0.86f, 0.5f,2f,-0.86f
    )

    // D: DIAMOND / OCTAHEDRON (12 Lines) - Centered vertically at 1.0
    private val DIAMOND_COORDS = floatArrayOf(
        // Middle Rim
        -1f,1f,-1f, 1f,1f,-1f,  1f,1f,-1f, 1f,1f,1f,  1f,1f,1f, -1f,1f,1f,  -1f,1f,1f, -1f,1f,-1f,
        // Top Point
        -1f,1f,-1f, 0f,2.5f,0f, 1f,1f,-1f, 0f,2.5f,0f, 1f,1f,1f, 0f,2.5f,0f, -1f,1f,1f, 0f,2.5f,0f,
        // Bottom Point
        -1f,1f,-1f, 0f,-0.5f,0f, 1f,1f,-1f, 0f,-0.5f,0f, 1f,1f,1f, 0f,-0.5f,0f, -1f,1f,1f, 0f,-0.5f,0f
    )

    // E: THE CAR (Existing Geometry)
    private val CAR_COORDS = floatArrayOf(
        -1.0f, 0.0f, -0.5f,  1.0f, 0.0f, -0.5f,  1.0f, 0.0f, -0.5f,  1.0f, 0.0f, 0.5f,
        1.0f, 0.0f, 0.5f,  -1.0f, 0.0f, 0.5f,    -1.0f, 0.0f, 0.5f, -1.0f, 0.0f, -0.5f,
        -1.0f, 0.5f, -0.5f,  1.0f, 0.5f, -0.5f,  1.0f, 0.5f, -0.5f,  1.0f, 0.5f, 0.5f,
        1.0f, 0.5f, 0.5f,  -1.0f, 0.5f, 0.5f,    -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, -0.5f,
        -1.0f, 0.0f, -0.5f, -1.0f, 0.5f, -0.5f,  1.0f, 0.0f, -0.5f,  1.0f, 0.5f, -0.5f,
        1.0f, 0.0f, 0.5f,   1.0f, 0.5f, 0.5f,    -1.0f, 0.0f, 0.5f,  -1.0f, 0.5f, 0.5f,
        -0.5f, 0.5f, -0.4f, -0.3f, 0.9f, -0.4f,  -0.3f, 0.9f, -0.4f,  0.3f, 0.9f, -0.4f,
        0.3f, 0.9f, -0.4f,  0.5f, 0.5f, -0.4f,   -0.5f, 0.5f, 0.4f, -0.3f, 0.9f, 0.4f,
        -0.3f, 0.9f, 0.4f,  0.3f, 0.9f, 0.4f,    0.3f, 0.9f, 0.4f,  0.5f, 0.5f, 0.4f,
        -0.3f, 0.9f, -0.4f, -0.3f, 0.9f, 0.4f,   0.3f, 0.9f, -0.4f,  0.3f, 0.9f, 0.4f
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

        // Create buffers for all shapes
        bufferCube = createBuffer(CUBE_COORDS)
        bufferPyramid = createBuffer(PYRAMID_COORDS)
        bufferPrism = createBuffer(PRISM_COORDS)
        bufferDiamond = createBuffer(DIAMOND_COORDS)
        bufferCar = createBuffer(CAR_COORDS)

        // Default to Car
        setShapeType("E")
    }

    private fun createBuffer(coords: FloatArray): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(coords.size * 4)
        bb.order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(coords)
        fb.position(0)
        return fb
    }

    // --- SWITCH LOGIC ---
    fun setShapeType(type: String) {
        val normalized = type.trim().uppercase()
        when {
            normalized.contains("A") -> {
                currentBuffer = bufferCube
                currentVertexCount = CUBE_COORDS.size / 3
                currentColor = floatArrayOf(1f, 0.2f, 0.2f, 1f) // RED
            }
            normalized.contains("B") -> {
                currentBuffer = bufferPyramid
                currentVertexCount = PYRAMID_COORDS.size / 3
                currentColor = floatArrayOf(0.2f, 1f, 0.2f, 1f) // GREEN
            }
            normalized.contains("C") -> {
                currentBuffer = bufferPrism
                currentVertexCount = PRISM_COORDS.size / 3
                currentColor = floatArrayOf(0.2f, 0.4f, 1f, 1f) // BLUE
            }
            normalized.contains("D") -> {
                currentBuffer = bufferDiamond
                currentVertexCount = DIAMOND_COORDS.size / 3
                currentColor = floatArrayOf(1f, 1f, 0f, 1f) // YELLOW
            }
            else -> { // "E" or anything else
                currentBuffer = bufferCar
                currentVertexCount = CAR_COORDS.size / 3
                currentColor = floatArrayOf(0f, 1f, 1f, 1f) // CYAN
            }
        }
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, modelMatrix: FloatArray) {
        if (currentBuffer == null) return

        GLES20.glUseProgram(program)

        val scaledModelMatrix = FloatArray(16)
        System.arraycopy(modelMatrix, 0, scaledModelMatrix, 0, 16)
        Matrix.scaleM(scaledModelMatrix, 0, SCALE_FACTOR, SCALE_FACTOR, SCALE_FACTOR)

        val mvpMatrix = FloatArray(16)
        val viewProjectionMatrix = FloatArray(16)

        Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, viewProjectionMatrix, 0, scaledModelMatrix, 0)

        GLES20.glUniformMatrix4fv(mvpMatrixParam, 1, false, mvpMatrix, 0)
        GLES20.glUniform4fv(colorParam, 1, currentColor, 0)

        GLES20.glEnableVertexAttribArray(positionParam)
        GLES20.glVertexAttribPointer(positionParam, 3, GLES20.GL_FLOAT, false, 0, currentBuffer)

        GLES20.glLineWidth(5.0f)
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, currentVertexCount)

        GLES20.glDisableVertexAttribArray(positionParam)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}