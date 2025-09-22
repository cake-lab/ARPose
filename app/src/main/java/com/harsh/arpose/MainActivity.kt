package com.harsh.arpose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.LayerDrawable
import android.opengl.GLSurfaceView
import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), WebSocketManager.StatusListener {

    // --- UI Views ---
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var tvPosition: TextView
    private lateinit var tvOrientation: TextView
    private lateinit var originOverlay: FrameLayout
    private lateinit var poseInfoPanel: LinearLayout
    private lateinit var resetButton: ImageButton // Changed from Button
    private lateinit var tvConnectionStatus: TextView
    private lateinit var connectionStatusDot: View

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
        resetButton = findViewById(R.id.reset_button) // Now an ImageButton
        tvConnectionStatus = findViewById(R.id.tv_connection_status)
        connectionStatusDot = findViewById(R.id.connection_status_dot)
        val originBox = findViewById<View>(R.id.origin_box)
        progressFillDrawable = originBox.background as LayerDrawable

        // Setup GLSurfaceView
        glSurfaceView.preserveEGLContextOnPause = true
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)

        resetButton.setOnClickListener { resetOrigin() }

        // Initialize the WebSocketManager
        webSocketManager = WebSocketManager(this)
    }

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_CODE)
            return
        }

        if (arSession == null) {
            // ARCore session creation logic...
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
        webSocketManager.start() // Start networking
    }

    override fun onPause() {
        super.onPause()
        glSurfaceView.onPause()
        arSession?.pause()
        webSocketManager.stop() // Stop networking
    }

    override fun onStatusUpdate(status: String) {
        runOnUiThread {
            tvConnectionStatus.text = status
            val dotDrawable = if (status == "Connected") R.drawable.status_dot_connected else R.drawable.status_dot_disconnected
            connectionStatusDot.background = ContextCompat.getDrawable(this, dotDrawable)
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
        arCoreRenderer = ARCoreRenderer(session) { cameraPose -> runOnUiThread { handleFrameUpdate(cameraPose) } }
        glSurfaceView.setRenderer(arCoreRenderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private fun handleFrameUpdate(cameraPose: Pose) {
        if (isOriginSet) {
            originAnchor?.let { anchor ->
                val relativePose = anchor.pose.inverse().compose(cameraPose)
                val transformedTranslation = Quaternion.rotateVector(arToRosRotation, relativePose.translation)
                val transformedRotation = Quaternion.multiply(arToRosRotation, relativePose.rotationQuaternion)
                val transformedPose = Pose(transformedTranslation, transformedRotation)
                updatePoseUi(transformedPose)

                // Throttle sending to 30 Hz
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSendTime > sendInterval) {
                    lastSendTime = currentTime
                    sendPoseData(transformedPose)
                }
            }
        } else {
            // Origin setting logic...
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

    private fun sendPoseData(pose: Pose) {
        val t = pose.translation
        val q = pose.rotationQuaternion

        // Create the JSON structure matching your Python script
        val positionJson = JSONObject().apply {
            put("x", t[0].toDouble())
            put("y", t[1].toDouble())
            put("z", t[2].toDouble())
        }
        val orientationJson = JSONObject().apply {
            put("x", q[0].toDouble())
            put("y", q[1].toDouble())
            put("z", q[2].toDouble())
            put("w", q[3].toDouble())
        }
        val messageJson = JSONObject().apply {
            put("position", positionJson)
            put("orientation", orientationJson)
            put("timestamp", System.currentTimeMillis() / 1000.0)
        }
        webSocketManager.sendMessage(messageJson.toString())
    }

    private fun updatePoseUi(pose: Pose) {
        val t = pose.translation
        val q = pose.rotationQuaternion
        tvPosition.text = String.format(Locale.US, "Position (X, Y, Z): %.2f, %.2f, %.2f", t[0], t[1], t[2])
        tvOrientation.text = String.format(Locale.US, "Orientation (X, Y, Z, W): %.2f, %.2f, %.2f, %.2f", q[0], q[1], q[2], q[3])
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == CAMERA_PERMISSION_CODE && !(results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "Camera permission is needed to run this application", Toast.LENGTH_LONG).show()
            finish()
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

