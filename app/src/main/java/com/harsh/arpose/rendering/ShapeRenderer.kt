package com.harsh.arpose.rendering

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI

/**
 * Renders 3D shapes.
 * UX UPDATE v7.1:
 * - Rotation corrected to Z-Axis.
 * - Shape C -> Cuboid.
 * - Shape D -> Cylinder.
 * - Maintained Solid Opaque Rendering with Depth Testing.
 */
class ShapeRenderer {
    private var program = 0
    private var positionParam = 0
    private var colorParam = 0
    private var mvpMatrixParam = 0

    // Buffers for each shape
    private var bufferCube: FloatBuffer? = null
    private var bufferPyramid: FloatBuffer? = null
    private var bufferCuboid: FloatBuffer? = null    // Formerly Prism
    private var bufferCylinder: FloatBuffer? = null  // Formerly Diamond
    private var bufferCar: FloatBuffer? = null

    // State
    private var currentBuffer: FloatBuffer? = null
    // UX FIX: Alpha set to 1.0 for Solid Rendering
    private var currentColor = floatArrayOf(0f, 1f, 1f, 1.0f)
    private var currentVertexCount = 0

    // Scale Factor: Shrink raw meters to desk size (approx 30cm)
    private val SCALE_FACTOR = 0.15f

    // --- GEOMETRY DEFINITIONS (GL_TRIANGLES) ---
    // Helper to build a quad from 2 triangles
    private fun quad(p1: FloatArray, p2: FloatArray, p3: FloatArray, p4: FloatArray): FloatArray {
        return floatArrayOf(
            p1[0], p1[1], p1[2], p2[0], p2[1], p2[2], p3[0], p3[1], p3[2], // Tri 1
            p1[0], p1[1], p1[2], p3[0], p3[1], p3[2], p4[0], p4[1], p4[2]  // Tri 2
        )
    }

    // A: CUBE (Solid)
    // 6 Faces * 2 Triangles * 3 Verts = 36 vertices
    private val CUBE_COORDS = run {
        val fBL = floatArrayOf(-1f, 0f, 1f); val fBR = floatArrayOf(1f, 0f, 1f)
        val fTL = floatArrayOf(-1f, 2f, 1f); val fTR = floatArrayOf(1f, 2f, 1f)
        val bBL = floatArrayOf(-1f, 0f, -1f); val bBR = floatArrayOf(1f, 0f, -1f)
        val bTL = floatArrayOf(-1f, 2f, -1f); val bTR = floatArrayOf(1f, 2f, -1f)

        floatArrayOf(
            *quad(fBL, fBR, fTR, fTL), // Front
            *quad(bBR, bBL, bTL, bTR), // Back
            *quad(bBL, fBL, fTL, bTL), // Left
            *quad(fBR, bBR, bTR, fTR), // Right
            *quad(fTL, fTR, bTR, bTL), // Top
            *quad(bBL, bBR, fBR, fBL)  // Bottom
        )
    }

    // B: PYRAMID (Solid)
    // Base (2 tris) + 4 Sides (1 tri each) = 6 tris * 3 = 18 vertices
    private val PYRAMID_COORDS = floatArrayOf(
        // Base (Square)
        -1f,0f,-1f,  -1f,0f,1f,   1f,0f,1f,
        -1f,0f,-1f,   1f,0f,1f,   1f,0f,-1f,
        // Sides
        -1f,0f,1f,   1f,0f,1f,    0f,2f,0f, // Front
        1f,0f,1f,    1f,0f,-1f,   0f,2f,0f, // Right
        1f,0f,-1f,  -1f,0f,-1f,   0f,2f,0f, // Back
        -1f,0f,-1f,  -1f,0f,1f,   0f,2f,0f  // Left
    )

    // C: CUBOID (Solid) - Replaces Hex Prism
    // A distinct rectangular box: Wider (X: -1.5 to 1.5) and Shorter (Y: 0 to 1) than the Cube
    private val CUBOID_COORDS = run {
        val fBL = floatArrayOf(-1.5f, 0f, 0.5f); val fBR = floatArrayOf(1.5f, 0f, 0.5f)
        val fTL = floatArrayOf(-1.5f, 1f, 0.5f); val fTR = floatArrayOf(1.5f, 1f, 0.5f)
        val bBL = floatArrayOf(-1.5f, 0f, -0.5f); val bBR = floatArrayOf(1.5f, 0f, -0.5f)
        val bTL = floatArrayOf(-1.5f, 1f, -0.5f); val bTR = floatArrayOf(1.5f, 1f, -0.5f)

        floatArrayOf(
            *quad(fBL, fBR, fTR, fTL), // Front
            *quad(bBR, bBL, bTL, bTR), // Back
            *quad(bBL, fBL, fTL, bTL), // Left
            *quad(fBR, bBR, bTR, fTR), // Right
            *quad(fTL, fTR, bTR, bTL), // Top
            *quad(bBL, bBR, fBR, fBL)  // Bottom
        )
    }

    // D: CYLINDER (Solid) - Replaces Diamond
    // 32-segment smooth cylinder
    private val CYLINDER_COORDS = run {
        val segments = 32
        val radius = 1.0f
        val height = 2.0f
        val verts = ArrayList<Float>()

        for (i in 0 until segments) {
            val theta = (i * 2.0 * PI / segments).toFloat()
            val nextTheta = ((i + 1) * 2.0 * PI / segments).toFloat()

            // Current points
            val x = radius * cos(theta)
            val z = radius * sin(theta)
            val nx = radius * cos(nextTheta)
            val nz = radius * sin(nextTheta)

            // Top Cap (Triangle Fan center 0,height,0)
            // Winding CCW
            verts.add(0f); verts.add(height); verts.add(0f)
            verts.add(nx); verts.add(height); verts.add(nz)
            verts.add(x); verts.add(height); verts.add(z)

            // Bottom Cap (Triangle Fan center 0,0,0)
            // Winding CCW (looking from bottom requires flipping order relative to top)
            verts.add(0f); verts.add(0f); verts.add(0f)
            verts.add(x); verts.add(0f); verts.add(z)
            verts.add(nx); verts.add(0f); verts.add(nz)

            // Side Quad
            // BL(x,0,z), BR(nx,0,nz), TR(nx,h,nz), TL(x,h,z)
            // Triangle 1
            verts.add(x); verts.add(0f); verts.add(z)
            verts.add(nx); verts.add(0f); verts.add(nz)
            verts.add(nx); verts.add(height); verts.add(nz)
            // Triangle 2
            verts.add(x); verts.add(0f); verts.add(z)
            verts.add(nx); verts.add(height); verts.add(nz)
            verts.add(x); verts.add(height); verts.add(z)
        }
        verts.toFloatArray()
    }

    // E: THE CAR (Solid Low-Poly)
    // Replaced lines with two boxes: Body and Cabin
    private val CAR_COORDS = run {
        // Body Box (Bottom) - Wide and low
        // y: 0.0 to 0.5, x: -1.0 to 1.0, z: -0.5 to 0.5
        val bFL = floatArrayOf(-1f,0f,0.5f); val bFR = floatArrayOf(1f,0f,0.5f)
        val bBL = floatArrayOf(-1f,0f,-0.5f); val bBR = floatArrayOf(1f,0f,-0.5f)
        val tFL = floatArrayOf(-1f,0.5f,0.5f); val tFR = floatArrayOf(1f,0.5f,0.5f)
        val tBL = floatArrayOf(-1f,0.5f,-0.5f); val tBR = floatArrayOf(1f,0.5f,-0.5f)

        // Cabin Box (Top) - Smaller, centered on top
        // y: 0.5 to 0.9, x: -0.5 to 0.5, z: -0.4 to 0.4
        val cFL = floatArrayOf(-0.5f,0.5f,0.4f); val cFR = floatArrayOf(0.5f,0.5f,0.4f)
        val cBL = floatArrayOf(-0.5f,0.5f,-0.4f); val cBR = floatArrayOf(0.5f,0.5f,-0.4f)
        val ctFL = floatArrayOf(-0.3f,0.9f,0.4f); val ctFR = floatArrayOf(0.3f,0.9f,0.4f)
        val ctBL = floatArrayOf(-0.3f,0.9f,-0.4f); val ctBR = floatArrayOf(0.3f,0.9f,-0.4f)

        floatArrayOf(
            // --- BODY ---
            *quad(bFL, bFR, tFR, tFL), // Front
            *quad(bBR, bBL, tBL, tBR), // Back
            *quad(bBL, bFL, tFL, tBL), // Left
            *quad(bFR, bBR, tBR, tFR), // Right
            *quad(tFL, tFR, tBR, tBL), // Top (Deck)
            *quad(bBL, bBR, bFR, bFL), // Bottom

            // --- CABIN ---
            *quad(cFL, cFR, ctFR, ctFL), // Front Windshield
            *quad(cBR, cBL, ctBL, ctBR), // Back Window
            *quad(cBL, cFL, ctFL, ctBL), // Left Window
            *quad(cFR, cBR, ctBR, ctFR), // Right Window
            *quad(ctFL, ctFR, ctBR, ctBL) // Roof
        )
    }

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
        bufferCuboid = createBuffer(CUBOID_COORDS)
        bufferCylinder = createBuffer(CYLINDER_COORDS)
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
                // RED Solid (Alpha = 1.0)
                currentColor = floatArrayOf(1f, 0.2f, 0.2f, 1.0f)
            }
            normalized.contains("B") -> {
                currentBuffer = bufferPyramid
                currentVertexCount = PYRAMID_COORDS.size / 3
                // GREEN Solid (Alpha = 1.0)
                currentColor = floatArrayOf(0.2f, 1f, 0.2f, 1.0f)
            }
            normalized.contains("C") -> {
                currentBuffer = bufferCuboid
                currentVertexCount = CUBOID_COORDS.size / 3
                // BLUE Solid (Alpha = 1.0)
                currentColor = floatArrayOf(0.2f, 0.4f, 1f, 1.0f)
            }
            normalized.contains("D") -> {
                currentBuffer = bufferCylinder
                currentVertexCount = CYLINDER_COORDS.size / 3
                // YELLOW Solid (Alpha = 1.0)
                currentColor = floatArrayOf(1f, 1f, 0f, 1.0f)
            }
            else -> { // "E" or anything else
                currentBuffer = bufferCar
                currentVertexCount = CAR_COORDS.size / 3
                // CYAN Solid (Alpha = 1.0)
                currentColor = floatArrayOf(0f, 1f, 1f, 1.0f)
            }
        }
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, modelMatrix: FloatArray) {
        if (currentBuffer == null) return

        GLES20.glUseProgram(program)

        // UX FIX: Enable Depth Test & Disable Blend for Solid Rendering
        // This ensures proper occlusion (no inside-out effect) and full opacity.
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)

        val scaledModelMatrix = FloatArray(16)
        System.arraycopy(modelMatrix, 0, scaledModelMatrix, 0, 16)

        // UX FIX: Rotate 90 degrees CCW around Z axis (Requested Update)
        // axis=(0,0,1)
        Matrix.rotateM(scaledModelMatrix, 0, 90f, 0f, 0f, 1f)

        Matrix.scaleM(scaledModelMatrix, 0, SCALE_FACTOR, SCALE_FACTOR, SCALE_FACTOR)

        val mvpMatrix = FloatArray(16)
        val viewProjectionMatrix = FloatArray(16)

        Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, viewProjectionMatrix, 0, scaledModelMatrix, 0)

        GLES20.glUniformMatrix4fv(mvpMatrixParam, 1, false, mvpMatrix, 0)
        GLES20.glUniform4fv(colorParam, 1, currentColor, 0)

        GLES20.glEnableVertexAttribArray(positionParam)
        GLES20.glVertexAttribPointer(positionParam, 3, GLES20.GL_FLOAT, false, 0, currentBuffer)

        // Draw Solid Triangles
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, currentVertexCount)

        GLES20.glDisableVertexAttribArray(positionParam)

        // RESTORE STATE
        // We must disable Depth Test and Re-enable Blend because subsequent renderers
        // (like UI overlays or 2D elements) might rely on the previous default state.
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}