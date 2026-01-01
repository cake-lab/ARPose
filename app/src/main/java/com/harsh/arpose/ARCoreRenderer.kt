package com.harsh.arpose

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix // FIX: Added import for Matrix operations
import com.google.ar.core.Anchor
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.harsh.arpose.rendering.ShapeRenderer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class ARCoreRenderer(
    private val context: Context,
    private val session: Session,
    private val onFrameUpdate: (Frame) -> Unit
) : GLSurfaceView.Renderer {

    private val backgroundRenderer = BackgroundRenderer()
    private val coordinateAxisRenderer = CoordinateAxisRenderer()
    private val trajectoryRenderer = TrajectoryRenderer()

    // NEW: Replaced CarRenderer with ShapeRenderer
    private val shapeRenderer = ShapeRenderer()

    var originAnchor: Anchor? = null
    var carAnchor: Anchor? = null

    private val pendingPoints = java.util.concurrent.ConcurrentLinkedQueue<FloatArray>()
    private var shouldClearTrajectory = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.1f, 0.1f, 0.1f, 1.0f)

        backgroundRenderer.createOnGlThread(context)
        coordinateAxisRenderer.createOnGlThread(context)

        // FIX: Pass dummy texture name to satisfy updated TrajectoryRenderer signature
        trajectoryRenderer.createOnGlThread(context, "trajectory_texture.png")

        shapeRenderer.createOnGlThread(context)

        session.setCameraTextureName(backgroundRenderer.getTextureId())
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        session.setDisplayGeometry(0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        try {
            val frame = session.update()
            onFrameUpdate(frame)

            backgroundRenderer.draw(frame)

            val camera = frame.camera
            val projectionMatrix = FloatArray(16)
            camera.getProjectionMatrix(projectionMatrix, 0, 0.1f, 100.0f)
            val viewMatrix = FloatArray(16)
            camera.getViewMatrix(viewMatrix, 0)

            // Trajectory
            if (shouldClearTrajectory) {
                trajectoryRenderer.clear()
                shouldClearTrajectory = false
            }
            while (!pendingPoints.isEmpty()) {
                val point = pendingPoints.poll()
                if (point != null) trajectoryRenderer.addPoint(point[0], point[1], point[2])
            }

            // FIX: Compute combined View-Projection matrix for the optimized TrajectoryRenderer
            val viewProjectionMatrix = FloatArray(16)
            Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
            trajectoryRenderer.draw(viewProjectionMatrix)

            // Origin
            originAnchor?.let { anchor ->
                if (anchor.trackingState == TrackingState.TRACKING) {
                    val modelMatrix = FloatArray(16)
                    anchor.pose.toMatrix(modelMatrix, 0)
                    coordinateAxisRenderer.draw(viewMatrix, projectionMatrix, modelMatrix)
                }
            }

            // NEW: Shape (Car/Cube/Etc)
            carAnchor?.let { anchor ->
                if (anchor.trackingState == TrackingState.TRACKING) {
                    val modelMatrix = FloatArray(16)
                    anchor.pose.toMatrix(modelMatrix, 0)
                    shapeRenderer.draw(viewMatrix, projectionMatrix, modelMatrix)
                }
            }

        } catch (e: NotYetAvailableException) {
            // Ignore
        }
    }

    fun addTrajectoryPoint(x: Float, y: Float, z: Float) {
        pendingPoints.add(floatArrayOf(x, y, z))
    }

    fun clearTrajectory() {
        shouldClearTrajectory = true
    }

    // NEW: Passthrough to change the shape
    fun setShapeType(type: String) {
        shapeRenderer.setShapeType(type)
    }
}