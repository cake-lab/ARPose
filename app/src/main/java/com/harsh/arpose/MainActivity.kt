package com.harsh.arpose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.LayerDrawable
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max

class MainActivity : AppCompatActivity(), WebSocketManager.StatusListener {

    // --- UI Views ---
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var tvPosition: TextView
    private lateinit var tvOrientation: TextView
    private lateinit var originOverlay: FrameLayout
    private lateinit var poseInfoPanel: LinearLayout
    private lateinit var resetButton: ImageButton
    private lateinit var tvConnectionStatus: TextView
    private lateinit var statusIndicator: View

    // --- ARCore and Renderer ---
    private var arSession: Session? = null
    private var installRequested = false
    private lateinit var arCoreRenderer: ARCoreRenderer

    // --- WebSocket Manager ---
    private lateinit var webSocketManager: WebSocketManager
    private var lastSendTime: Long = 0
    private val sendInterval: Long = 33 // Throttles sending to ~30 Hz (1000ms / 30)

    // --- State Management ---
    private var isOriginSet = false
    private var originSetStartTime: Long? = null
    private var originAnchor: Anchor? = null
    private lateinit var progressFillDrawable: LayerDrawable
    private val arToRosRotation = floatArrayOf(0.707f, 0f, -0.707f, 0f)

    companion object {
        private const val CAMERA_PERMISSION_CODE = 0
        // Robot safety constraints
        private const val MIN_ROBOT_XZ = 0.15f
        private const val MAX_ROBOT_POSITION = 0.28f
        private const val MAX_ROBOT_Y_ABS = 0.28f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Find all views
        glSurfaceView = findViewById(R.id.gl_surface_view)
        tvPosition = findViewById(R.id.tv_position)
        tvOrientation = findViewById(R.id.tv_orientation)
        originOverlay = findViewById(R.id.origin_overlay)
        poseInfoPanel = findViewById(R.id.pose_info_panel)
        resetButton = findViewById(R.id.reset_button)
        tvConnectionStatus = findViewById(R.id.tv_connection_status)
        statusIndicator = findViewById(R.id.status_indicator)
        val originBox = findViewById<View>(R.id.origin_box)
        progressFillDrawable = originBox.background as LayerDrawable

        // Setup GLSurfaceView
        glSurfaceView.preserveEGLContextOnPause = true
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)

        resetButton.setOnClickListener { resetOrigin() }
        webSocketManager = WebSocketManager(this)
    }

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_CODE)
            return
        }

        if (arSession == null) {
            try {
                val installStatus = ArCoreApk.getInstance().requestInstall(this, !installRequested)
                if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true; return
                }
                arSession = Session(this)
            } catch (e: Exception) {
                handleSessionCreationError(e); return
            }
        }

        try {
            arSession?.resume()
            setupRenderer()
        } catch (e: CameraNotAvailableException) {
            Toast.makeText(this, "Camera not available.", Toast.LENGTH_LONG).show(); arSession = null; return
        }
        glSurfaceView.onResume()
        webSocketManager.start()
    }

    override fun onPause() {
        super.onPause()
        glSurfaceView.onPause()
        arSession?.pause()
        webSocketManager.stop()
    }

    override fun onStatusUpdate(status: String) {
        runOnUiThread {
            tvConnectionStatus.text = status
            val isConnected = status == "Connected"
            statusIndicator.isActivated = isConnected
        }
    }

    private fun resetOrigin() {
        isOriginSet = false
        originAnchor?.detach()
        originAnchor = null
        arCoreRenderer.originAnchor = null
        originSetStartTime = null
        originOverlay.visibility = View.VISIBLE
        poseInfoPanel.visibility = View.GONE
        resetButton.visibility = View.GONE
    }

    private fun setupRenderer() {
        val session = arSession ?: return
        arCoreRenderer = ARCoreRenderer(session) { frame -> runOnUiThread { handleFrameUpdate(frame) } }
        glSurfaceView.setRenderer(arCoreRenderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private fun handleFrameUpdate(frame: Frame) {
        val cameraPose = frame.camera.pose

        if (isOriginSet) {
            originAnchor?.let { anchor ->
                val relativePose = anchor.pose.inverse().compose(cameraPose)

                // --- CORRECT TRANSFORMATION LOGIC ---
                // 1. Transform the translation vector into the ROS coordinate frame.
                val rosAlignedTranslation = Quaternion.rotateVector(arToRosRotation, relativePose.translation)

                // 2. Transform the relative rotation from the ARCore frame to the ROS frame.
                // This results in an identity quaternion at the origin, as requested.
                val relativeRotationAR = relativePose.rotationQuaternion
                val arToRosRotationInverse = Quaternion.inverse(arToRosRotation)
                val tempRotation = Quaternion.multiply(arToRosRotation, relativeRotationAR)
                val finalRotation = Quaternion.multiply(tempRotation, arToRosRotationInverse)
                // --- END OF TRANSFORMATION LOGIC ---


                // --- APPLY ROBOT SAFETY CONSTRAINTS ---
                val cmdX = MIN_ROBOT_XZ + max(0f, rosAlignedTranslation[0])
                val cmdY = rosAlignedTranslation[1] // Y is centered around 0
                val cmdZ = MIN_ROBOT_XZ + max(0f, rosAlignedTranslation[2])

                val finalX = cmdX.coerceAtMost(MAX_ROBOT_POSITION)
                val finalY = cmdY.coerceIn(-MAX_ROBOT_Y_ABS, MAX_ROBOT_Y_ABS)
                val finalZ = cmdZ.coerceAtMost(MAX_ROBOT_POSITION)

                val finalTranslation = floatArrayOf(finalX, finalY, finalZ)
                val finalPose = Pose(finalTranslation, finalRotation)
                // --- END OF CONSTRAINTS ---

                updatePoseUi(finalPose)

                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSendTime > sendInterval) {
                    lastSendTime = currentTime
                    sendPoseData(finalPose, frame.timestamp)
                }
            }
        } else {
            if (originSetStartTime == null) {
                originSetStartTime = System.currentTimeMillis()
            }
            val elapsedTime = System.currentTimeMillis() - originSetStartTime!!
            val progress = (elapsedTime / 3000.0f).coerceIn(0.0f, 1.0f)
            progressFillDrawable.findDrawableByLayerId(R.id.progress_fill).level = (progress * 10000).toInt()
            if (progress >= 1.0f) {
                originAnchor = arSession?.createAnchor(cameraPose)
                isOriginSet = true
                arCoreRenderer.originAnchor = originAnchor
                originOverlay.visibility = View.GONE
                poseInfoPanel.visibility = View.VISIBLE
                resetButton.visibility = View.VISIBLE
            }
        }
    }

    private fun sendPoseData(pose: Pose, captureTimestampNanos: Long) {
        val t = pose.translation
        val q = pose.rotationQuaternion

        val positionJson = JSONObject().apply {
            put("x", t[0].toDouble())
            put("y", t[1].toDouble())
            put("z", t[2].toDouble())
            put("qx", q[0].toDouble())
            put("qy", q[1].toDouble())
            put("qz", q[2].toDouble())
            put("qw", q[3].toDouble())
        }

        val captureTimestampSecs = captureTimestampNanos / 1_000_000_000.0

        val finalJson = JSONObject().apply {
            put("position", positionJson)
            put("capture_timestamp", captureTimestampSecs)
        }

        webSocketManager.sendMessage(finalJson.toString())
    }

    private fun updatePoseUi(pose: Pose) {
        val t = pose.translation
        val q = pose.rotationQuaternion
        tvPosition.text = String.format(Locale.US, "Position (X, Y, Z): %.2f, %.2f, %.2f", t[0], t[1], t[2])
        tvOrientation.text = String.format(Locale.US, "Orientation (X, Y, Z, W): %.2f, %.2f, %.2f, %.2f", q[0], q[1], q[2], q[3])
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == CAMERA_PERMISSION_CODE) {
            if (results.isEmpty() || results[0] != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(
                    this,
                    "Camera permission is needed to run this application",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun handleSessionCreationError(e: Exception) {
        val message = when (e) {
            is UnavailableUserDeclinedInstallationException -> "Please install ARCore"
            else -> "Failed to create AR session: $e"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}

