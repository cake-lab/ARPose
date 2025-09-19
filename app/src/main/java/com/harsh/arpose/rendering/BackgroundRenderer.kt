package com.harsh.arpose.rendering // Make sure this is inside the 'rendering' package

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * This class is a helper for rendering the AR camera background stream.
 * It contains boilerplate OpenGL code provided by Google's ARCore examples.
 * Its main job is to take the camera texture from ARCore and draw it
 * efficiently onto the full screen.
 */
class BackgroundRenderer {
    // Buffers for holding the geometry of a simple square (quad)
    private var quadCoords: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null

    // OpenGL program and attribute handles
    private var quadProgram = 0
    private var quadPositionAttrib = 0
    private var quadTexCoordAttrib = 0
    var textureId = -1
        private set

    /**
     * Sets up the OpenGL resources for drawing the background.
     * This must be called on the GL thread.
     */
    fun createOnGlThread() {
        // Generate a texture name
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        textureId = textures[0]
        val textureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(textureTarget, textureId)

        // Set texture parameters
        GLES30.glTexParameteri(textureTarget, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(textureTarget, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(textureTarget, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(textureTarget, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)

        // Compile shaders
        val vertexShader = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER)
        GLES30.glShaderSource(vertexShader, VERTEX_SHADER)
        GLES30.glCompileShader(vertexShader)

        val fragmentShader = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER)
        GLES30.glShaderSource(fragmentShader, FRAGMENT_SHADER)
        GLES30.glCompileShader(fragmentShader)

        // Link shaders into a program
        quadProgram = GLES30.glCreateProgram()
        GLES30.glAttachShader(quadProgram, vertexShader)
        GLES30.glAttachShader(quadProgram, fragmentShader)
        GLES30.glLinkProgram(quadProgram)
        GLES30.glUseProgram(quadProgram)

        // Get attribute locations
        quadPositionAttrib = GLES30.glGetAttribLocation(quadProgram, "a_Position")
        quadTexCoordAttrib = GLES30.glGetAttribLocation(quadProgram, "a_TexCoord")

        // Create buffers for the quad's vertices
        val bbCoords = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
        bbCoords.order(ByteOrder.nativeOrder())
        quadCoords = bbCoords.asFloatBuffer()
        quadCoords?.put(QUAD_COORDS)
        quadCoords?.position(0)

        val bbTexCoords = ByteBuffer.allocateDirect(QUAD_TEX_COORDS_TRANSFORMED.size * 4)
        bbTexCoords.order(ByteOrder.nativeOrder())
        quadTexCoords = bbTexCoords.asFloatBuffer()
        quadTexCoords?.put(QUAD_TEX_COORDS_TRANSFORMED)
        quadTexCoords?.position(0)
    }

    /**
     * Draws the AR background image. This must be called on the GL thread.
     */
    fun draw(frame: Frame) {
        if (frame.hasDisplayGeometryChanged()) {
            // *** THIS IS THE CORRECTED LINE ***
            // The method requires two arguments: input and output.
            // We pass the same buffer for both to perform the transformation in-place.
            frame.transformDisplayUvCoords(quadTexCoords, quadTexCoords)
        }

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUseProgram(quadProgram)
        GLES30.glVertexAttribPointer(quadPositionAttrib, 2, GLES30.GL_FLOAT, false, 0, quadCoords)
        GLES30.glVertexAttribPointer(quadTexCoordAttrib, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)
        GLES30.glEnableVertexAttribArray(quadPositionAttrib)
        GLES30.glEnableVertexAttribArray(quadTexCoordAttrib)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(quadPositionAttrib)
        GLES30.glDisableVertexAttribArray(quadTexCoordAttrib)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    // Companion object holds constants and shader code
    companion object {
        private val QUAD_COORDS = floatArrayOf(-1.0f, -1.0f, -1.0f, 1.0f, 1.0f, -1.0f, 1.0f, 1.0f)
        private val QUAD_TEX_COORDS_TRANSFORMED = floatArrayOf(0.0f, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f, 0.0f)

        // Vertex shader: positions the vertices of the quad
        private const val VERTEX_SHADER = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                v_TexCoord = a_TexCoord;
                gl_Position = a_Position;
            }
        """

        // Fragment shader: samples the camera texture and colors the quad
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, v_TexCoord);
            }
        """
    }
}

