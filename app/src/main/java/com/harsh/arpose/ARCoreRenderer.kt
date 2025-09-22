package com.harsh.arpose

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.google.ar.core.Anchor
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.harsh.arpose.rendering.BackgroundRenderer
import com.harsh.arpose.rendering.CoordinateAxisRenderer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * A class that handles the rendering of the ARCore camera feed and extracts pose data.
 */
class ARCoreRenderer(
    private val session: Session,
    private val onPoseUpdate: (Pose) -> Unit
) : GLSurfaceView.Renderer {

    private val backgroundRenderer = BackgroundRenderer()
    var originAnchor: Anchor? = null

    // This is now public (the 'private' keyword has been removed)
    val coordinateAxisRenderer = CoordinateAxisRenderer()

    private var hasSetTextureNames = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.1f, 0.1f, 0.1f, 1.0f)
        backgroundRenderer.createOnGlThread()
        coordinateAxisRenderer.createOnGlThread()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        session.setDisplayGeometry(0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        if (!hasSetTextureNames) {
            session.setCameraTextureNames(intArrayOf(backgroundRenderer.textureId))
            hasSetTextureNames = true
        }

        val frame: Frame = session.update()
        backgroundRenderer.draw(frame)

        val camera = frame.camera
        val viewMatrix = FloatArray(16)
        val projectionMatrix = FloatArray(16)
        camera.getViewMatrix(viewMatrix, 0)
        camera.getProjectionMatrix(projectionMatrix, 0, 0.1f, 100.0f)

        // Draw the coordinate axes if the origin has been set
        coordinateAxisRenderer.draw(originAnchor, viewMatrix, projectionMatrix)

        // Pass the latest camera pose back to the MainActivity for logic processing
        onPoseUpdate(camera.pose)
    }
}

