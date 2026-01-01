package com.harsh.arpose.rendering

import android.content.Context
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Renders 3D shapes.
 * UX UPDATE v6.0: Converted from Wireframe (GL_LINES) to Solid Translucent (GL_TRIANGLES)
 * for better visibility in AR.
 */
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
    // UX FIX: Lowered Alpha to 0.6 for Glass Effect
    private var currentColor = floatArrayOf(0f, 1f, 1f, 0.9f)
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

    // C: HEX PRISM (Solid)
    // Top Hex (4 tris), Bottom Hex (4 tris), 6 Sides (2 tris each)
    // Simplified: Just the vertical shell (6 quads) + Top/Bottom fans
    private val PRISM_COORDS = run {
        val h = 0.866f // sqrt(3)/2
        // Bottom verts (y=0)
        val b1=floatArrayOf(1f,0f,0f); val b2=floatArrayOf(0.5f,0f,h); val b3=floatArrayOf(-0.5f,0f,h)
        val b4=floatArrayOf(-1f,0f,0f); val b5=floatArrayOf(-0.5f,0f,-h); val b6=floatArrayOf(0.5f,0f,-h)
        // Top verts (y=2)
        val t1=floatArrayOf(1f,2f,0f); val t2=floatArrayOf(0.5f,2f,h); val t3=floatArrayOf(-0.5f,2f,h)
        val t4=floatArrayOf(-1f,2f,0f); val t5=floatArrayOf(-0.5f,2f,-h); val t6=floatArrayOf(0.5f,2f,-h)

        floatArrayOf(
            // Sides
            *quad(b1, b2, t2, t1), *quad(b2, b3, t3, t2), *quad(b3, b4, t4, t3),
            *quad(b4, b5, t5, t4), *quad(b5, b6, t6, t5), *quad(b6, b1, t1, t6),
            // Top (Fan center at 0,2,0)
            0f,2f,0f, t1[0],t1[1],t1[2], t2[0],t2[1],t2[2],
            0f,2f,0f, t2[0],t2[1],t2[2], t3[0],t3[1],t3[2],
            0f,2f,0f, t3[0],t3[1],t3[2], t4[0],t4[1],t4[2],
            0f,2f,0f, t4[0],t4[1],t4[2], t5[0],t5[1],t5[2],
            0f,2f,0f, t5[0],t5[1],t5[2], t6[0],t6[1],t6[2],
            0f,2f,0f, t6[0],t6[1],t6[2], t1[0],t1[1],t1[2],
            // Bottom (Fan center at 0,0,0) - Reversed winding
            0f,0f,0f, b2[0],b2[1],b2[2], b1[0],b1[1],b1[2],
            0f,0f,0f, b3[0],b3[1],b3[2], b2[0],b2[1],b2[2],
            0f,0f,0f, b4[0],b4[1],b4[2], b3[0],b3[1],b3[2],
            0f,0f,0f, b5[0],b5[1],b5[2], b4[0],b4[1],b4[2],
            0f,0f,0f, b6[0],b6[1],b6[2], b5[0],b5[1],b5[2],
            0f,0f,0f, b1[0],b1[1],b1[2], b6[0],b6[1],b6[2]
        )
    }

    // D: DIAMOND / OCTAHEDRON (Solid)
    // 8 Faces (Triangles)
    private val DIAMOND_COORDS = run {
        val top = floatArrayOf(0f, 2.5f, 0f)
        val bot = floatArrayOf(0f, -0.5f, 0f)
        val fl = floatArrayOf(-1f, 1f, 1f); val fr = floatArrayOf(1f, 1f, 1f)
        val bl = floatArrayOf(-1f, 1f, -1f); val br = floatArrayOf(1f, 1f, -1f)
        // Center ring is square for simplicity of definition (fl, fr, br, bl)

        floatArrayOf(
            // Top Pyramid
            fl[0],fl[1],fl[2], fr[0],fr[1],fr[2], top[0],top[1],top[2], // Front
            fr[0],fr[1],fr[2], br[0],br[1],br[2], top[0],top[1],top[2], // Right
            br[0],br[1],br[2], bl[0],bl[1],bl[2], top[0],top[1],top[2], // Back
            bl[0],bl[1],bl[2], fl[0],fl[1],fl[2], top[0],top[1],top[2], // Left
            // Bottom Pyramid
            fr[0],fr[1],fr[2], fl[0],fl[1],fl[2], bot[0],bot[1],bot[2], // Front
            br[0],br[1],br[2], fr[0],fr[1],fr[2], bot[0],bot[1],bot[2], // Right
            bl[0],bl[1],bl[2], br[0],br[1],br[2], bot[0],bot[1],bot[2], // Back
            fl[0],fl[1],fl[2], bl[0],bl[1],bl[2], bot[0],bot[1],bot[2]  // Left
        )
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
                // RED semi-transparent
                currentColor = floatArrayOf(1f, 0.2f, 0.2f, 0.6f)
            }
            normalized.contains("B") -> {
                currentBuffer = bufferPyramid
                currentVertexCount = PYRAMID_COORDS.size / 3
                // GREEN semi-transparent
                currentColor = floatArrayOf(0.2f, 1f, 0.2f, 0.6f)
            }
            normalized.contains("C") -> {
                currentBuffer = bufferPrism
                currentVertexCount = PRISM_COORDS.size / 3
                // BLUE semi-transparent
                currentColor = floatArrayOf(0.2f, 0.4f, 1f, 0.6f)
            }
            normalized.contains("D") -> {
                currentBuffer = bufferDiamond
                currentVertexCount = DIAMOND_COORDS.size / 3
                // YELLOW semi-transparent
                currentColor = floatArrayOf(1f, 1f, 0f, 0.6f)
            }
            else -> { // "E" or anything else
                currentBuffer = bufferCar
                currentVertexCount = CAR_COORDS.size / 3
                // CYAN semi-transparent
                currentColor = floatArrayOf(0f, 1f, 1f, 0.6f)
            }
        }
    }

    fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, modelMatrix: FloatArray) {
        if (currentBuffer == null) return

        GLES20.glUseProgram(program)

        // UX FIX: Enable Blending for "Glass Effect"
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        // Optional: Disable Depth Mask if you want objects to look purely "ghostly"
        // and not occlude themselves, but usually leaving depth test on
        // with solid shapes looks better.
        // GLES20.glDepthMask(false)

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

        // UX FIX: Draw Solid Triangles instead of Lines
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, currentVertexCount)

        GLES20.glDisableVertexAttribArray(positionParam)

        // Cleanup state
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}