package com.harsh.arpose // Make sure this matches your package name

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.harsh.arpose.rendering.BackgroundRenderer // This will show an error initially
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * A class that handles the rendering of the ARCore camera feed and extracts pose data.
 *
 * This class sets up the OpenGL environment for ARCore to draw into.
 * The most important part is the onDrawFrame() method, which is called
 * repeatedly by the system (around 30-60 times per second). Inside this method,
 * we get the latest tracking information from ARCore.
 */
class ARCoreRenderer(
    private val session: Session,
    // This is a "lambda function" or "callback". We will pass a function from
    // MainActivity into this renderer. The renderer will then call that function
    // on every frame, sending the latest pose data back to the main UI thread.
    private val onPoseUpdate: (translation: FloatArray, rotation: FloatArray) -> Unit
) : GLSurfaceView.Renderer {

    // This is a helper class that handles the complex task of drawing the
    // camera image onto the screen. We will create it in the next step.
    private val backgroundRenderer = BackgroundRenderer()

    // A flag to ensure we only set up the camera texture once.
    private var hasSetTextureNames = false

    /**
     * Called once when the GLSurfaceView is created.
     * Use this to set up the initial OpenGL state.
     */
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Set the background color. This is visible only briefly before the camera feed starts.
        GLES30.glClearColor(0.1f, 0.1f, 0.1f, 1.0f)

        // Prepare the background renderer.
        backgroundRenderer.createOnGlThread()
    }

    /**
     * Called when the surface's size changes (e.g., screen rotation).
     */
    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        // Set the OpenGL viewport to match the new size.
        GLES30.glViewport(0, 0, width, height)
        // Notify ARCore that the display geometry has changed. This is crucial for correct tracking.
        session.setDisplayGeometry(0, width, height)
    }

    /**
     * Called on every frame to draw the scene. This is our main loop.
     */
    override fun onDrawFrame(gl: GL10?) {
        // Clear the screen to black before drawing the new frame.
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        // If the session is null, don't proceed.
        if (session == null) {
            return
        }

        // Must be called before session.update()
        if (!hasSetTextureNames) {
            session.setCameraTextureNames(intArrayOf(backgroundRenderer.textureId))
            hasSetTextureNames = true
        }

        // CRITICAL STEP: Get the latest tracking data from ARCore.
        // This call updates the camera pose, discovered planes, etc.
        val frame: Frame = session.update()

        // Draw the camera feed onto the screen.
        backgroundRenderer.draw(frame)

        // Get the camera object from the current frame. The camera holds the pose information.
        val camera = frame.camera

        // Get the 6-Degrees-of-Freedom pose of the camera in the world coordinate system.
        val pose = camera.pose
        val translation = pose.translation // Position (X, Y, Z) as a FloatArray
        val rotation = pose.rotationQuaternion // Orientation (QX, QY, QZ, QW) as a FloatArray

        // Use our callback function to send the fresh pose data back to MainActivity.
        onPoseUpdate(translation, rotation)
    }
}
