package com.harsh.arpose

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.LayerDrawable
import android.media.Image
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.ToggleButton
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

// Explicit import for AppState from AppConfig.kt
import com.harsh.arpose.AppState

class MainActivity : AppCompatActivity() {

    private lateinit var viewModel: MainViewModel

    // UI Views
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var tvPosition: TextView
    private lateinit var tvOrientation: TextView
    private lateinit var originOverlay: FrameLayout
    private lateinit var poseInfoPanel: LinearLayout
    private lateinit var resetButton: ImageButton
    private lateinit var settingsButton: ImageButton
    private lateinit var tvConnectionStatus: TextView
    private lateinit var statusIndicator: View
    private lateinit var warningOverlay: FrameLayout
    private lateinit var warningText: TextView
    private lateinit var warningIcon: ImageView
    private lateinit var originPromptText: TextView
    private lateinit var devModeSwitch: Switch
    private lateinit var packetLossSwitch: Switch
    private lateinit var recordingIndicator: LinearLayout
    private lateinit var progressFillDrawable: LayerDrawable

    // PiPER UI
    private lateinit var piperControlsPanel: LinearLayout
    private lateinit var togglePosition: ToggleButton
    private lateinit var toggleOrientation: ToggleButton
    private lateinit var gripperSeekbar: SeekBar
    // NEW: Piper Preset Home Button
    private lateinit var btnPiperHome: Button
    private lateinit var clutchButton: Button

    // Mobile UI
    private lateinit var mobileControlsPanel: LinearLayout
    private lateinit var scanQrButton: Button
    private lateinit var robotSelectionOverlay: LinearLayout

    // DEBUG UI
    private lateinit var qrOverlayView: QrOverlayView

    // AR
    private var arSession: Session? = null
    private var installRequested = false
    private lateinit var arCoreRenderer: ARCoreRenderer
    private var originAnchor: Anchor? = null
    private var currentCameraPose: com.google.ar.core.Pose? = null

    // Logic Flags
    @Volatile
    private var isLogicPaused = false
    @Volatile
    private var shouldScanQr = false

    // VULNERABILITY FIX 1: AtomicBoolean for Thread-Safe Scanning Lock
    // Prevents flooding the MLKit processor with frames faster than it can handle.
    private val isScanning = AtomicBoolean(false)

    private var scanRetryCount = 0
    private var isRendererSet = false

    private val barcodeScanner by lazy { BarcodeScanning.getClient() }

    companion object {
        private const val CAMERA_PERMISSION_CODE = 0
        private const val TAG = "MainActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Factory handles HapticManager internally
        val factory = MainViewModelFactory(applicationContext)
        viewModel = ViewModelProvider(this, factory)[MainViewModel::class.java]

        qrOverlayView = QrOverlayView(this)
        addContentView(qrOverlayView, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ))

        setupViews()
        setupObservers()
        setupListeners()
    }

    private fun setupViews() {
        glSurfaceView = findViewById(R.id.gl_surface_view)
        tvPosition = findViewById(R.id.tv_position)
        tvOrientation = findViewById(R.id.tv_orientation)
        originOverlay = findViewById(R.id.origin_overlay)
        poseInfoPanel = findViewById(R.id.pose_info_panel)
        resetButton = findViewById(R.id.reset_button)
        settingsButton = findViewById(R.id.settings_button)
        tvConnectionStatus = findViewById(R.id.tv_connection_status)
        statusIndicator = findViewById(R.id.status_indicator)
        warningOverlay = findViewById(R.id.warning_overlay)
        warningText = findViewById(R.id.warning_text)
        warningIcon = findViewById(R.id.warning_icon)
        originPromptText = findViewById(R.id.origin_prompt_text)
        devModeSwitch = findViewById(R.id.dev_mode_switch)
        packetLossSwitch = findViewById(R.id.switch_packet_loss)
        recordingIndicator = findViewById(R.id.recording_indicator)

        piperControlsPanel = findViewById(R.id.piper_controls_panel)
        togglePosition = findViewById(R.id.toggle_position)
        toggleOrientation = findViewById(R.id.toggle_orientation)
        gripperSeekbar = findViewById(R.id.gripper_seekbar)
        // NEW: Bind the new Home button
        btnPiperHome = findViewById(R.id.btn_piper_home)
        clutchButton = findViewById(R.id.clutch_button)

        mobileControlsPanel = findViewById(R.id.mobile_controls_panel)
        scanQrButton = findViewById(R.id.btn_scan_qr)

        robotSelectionOverlay = findViewById(R.id.robot_selection_overlay)

        val originBox = findViewById<View>(R.id.origin_box)
        progressFillDrawable = originBox.background as LayerDrawable

        glSurfaceView.preserveEGLContextOnPause = true
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)

        val blink = AlphaAnimation(0.0f, 1.0f)
        blink.duration = 500
        blink.startOffset = 20
        blink.repeatMode = Animation.REVERSE
        blink.repeatCount = Animation.INFINITE
        recordingIndicator.getChildAt(0).startAnimation(blink)

        resetButton.bringToFront()
        settingsButton.bringToFront()
        qrOverlayView.bringToFront()
    }

    private fun setupObservers() {
        lifecycleScope.launch {
            viewModel.uiState.collectLatest { state -> updateUi(state) }
        }
    }

    private fun setupListeners() {
        resetButton.setOnClickListener {
            originAnchor?.detach()
            originAnchor = null
            if (::arCoreRenderer.isInitialized) {
                arCoreRenderer.originAnchor = null
                arCoreRenderer.carAnchor?.detach()
                arCoreRenderer.carAnchor = null
                arCoreRenderer.clearTrajectory()
            }
            qrOverlayView.clear()
            viewModel.onResetClicked()
        }

        // Long Press Reset to Send Home
        resetButton.setOnLongClickListener {
            viewModel.sendHomeCommand()
            // Toast removed here to prevent double toast, handled in ViewModel
            true
        }

        settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        devModeSwitch.setOnCheckedChangeListener { _, isChecked ->
            viewModel.toggleDevMode(isChecked)
            if (!isChecked) {
                originAnchor?.detach()
                originAnchor = null
                if (::arCoreRenderer.isInitialized) {
                    arCoreRenderer.originAnchor = null
                    arCoreRenderer.carAnchor?.detach()
                    arCoreRenderer.carAnchor = null
                    arCoreRenderer.clearTrajectory()
                }
            }
        }

        packetLossSwitch.setOnCheckedChangeListener { _, isChecked ->
            viewModel.togglePacketLossSimulation(isChecked)
        }

        findViewById<Button>(R.id.btn_select_omx).setOnClickListener { viewModel.selectRobotMode(RobotMode.OMX) }
        findViewById<Button>(R.id.btn_select_piper).setOnClickListener { viewModel.selectRobotMode(RobotMode.PIPER) }
        findViewById<Button>(R.id.btn_select_mobile).setOnClickListener { viewModel.selectRobotMode(RobotMode.MOBILE) }

        togglePosition.setOnCheckedChangeListener { _, isChecked -> viewModel.togglePositionTracking(isChecked) }
        toggleOrientation.setOnCheckedChangeListener { _, isChecked -> viewModel.toggleOrientationTracking(isChecked) }

        gripperSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                viewModel.setGripperValue(progress / 100f)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // NEW: Listener for Piper Home Preset
        btnPiperHome.setOnClickListener {
            // Hardcoded Preset values:
            // Position: [0.06, 0.0, 0.2]
            // Rotation: [0, 0, 0, 1]
            val presetPos = floatArrayOf(0.06f, 0f, 0.2f)
            val presetRot = floatArrayOf(0f, 0f, 0f, 1f)
            viewModel.sendPresetPose(presetPos, presetRot)
        }

        clutchButton.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.background.setTint(0xFF00FF00.toInt())
                    viewModel.setClutch(true, currentCameraPose, originAnchor?.pose)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.performClick()
                    v.isPressed = false
                    v.background.setTint(0xFFFF4444.toInt())
                    viewModel.setClutch(false, null, null)
                    true
                }
                else -> false
            }
        }

        scanQrButton.setOnClickListener {
            Log.d(TAG, "Scan QR Button Clicked")
            Toast.makeText(this, "Scanning...", Toast.LENGTH_SHORT).show()
            shouldScanQr = true
            scanRetryCount = 0
            qrOverlayView.clear()
        }

        // UX DEFECT FIX: Handle Back Press Logic
        // Intercepts the back gesture to prevent accidental app closure during operation.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val state = viewModel.uiState.value
                if (state.appState == AppState.ROBOT_SELECTION) {
                    // If on selection screen, allow normal exit (disable callback to let system handle it)
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                } else {
                    // UX Defect Fix: Gracefully disconnect and return to selection screen.
                    // This is cleaner than restarting the Activity via Intent.
                    // The ViewModel state change will trigger updateUi to show the selection overlay.
                    viewModel.disconnect()
                }
            }
        })
    }

    private fun updateUi(state: UiState) {
        tvConnectionStatus.text = state.connectionStatus
        statusIndicator.isActivated = state.connectionStatus == "Connected" || state.isDevMode
        tvPosition.text = state.poseText
        tvOrientation.text = state.orientationText
        progressFillDrawable.findDrawableByLayerId(R.id.progress_fill).level = state.originProgress
        recordingIndicator.visibility = if (state.isRecording) View.VISIBLE else View.GONE

        // Sync Switch State
        if (packetLossSwitch.isChecked != state.isPacketLossSimulated) {
            packetLossSwitch.isChecked = state.isPacketLossSimulated
        }

        if (state.appState == AppState.ROBOT_SELECTION) {
            robotSelectionOverlay.visibility = View.VISIBLE
            findViewById<View>(R.id.connection_status_group).visibility = View.GONE
            settingsButton.visibility = View.VISIBLE
            resetButton.visibility = View.GONE
            devModeSwitch.visibility = View.GONE
            packetLossSwitch.visibility = View.GONE // Hide here
            piperControlsPanel.visibility = View.GONE
            mobileControlsPanel.visibility = View.GONE
            return
        } else {
            robotSelectionOverlay.visibility = View.GONE
            findViewById<View>(R.id.connection_status_group).visibility = View.VISIBLE
        }

        if (state.appState == AppState.OPERATING && state.currentRobotLabel == "PIPER") {
            piperControlsPanel.visibility = View.VISIBLE
        } else {
            piperControlsPanel.visibility = View.GONE
        }

        if (state.appState == AppState.OPERATING && state.currentRobotLabel == "MOBILE") {
            mobileControlsPanel.visibility = View.VISIBLE
        } else {
            mobileControlsPanel.visibility = View.GONE
        }

        when (state.appState) {
            AppState.WAITING_FOR_CONNECTION -> {
                originOverlay.visibility = View.GONE
                warningOverlay.visibility = View.VISIBLE
                poseInfoPanel.visibility = View.GONE
                warningText.text = "Waiting for Connection..."
                devModeSwitch.visibility = View.VISIBLE
                packetLossSwitch.visibility = View.VISIBLE
                settingsButton.visibility = View.VISIBLE
                resetButton.visibility = View.GONE
            }
            AppState.WAITING_FOR_STEADY -> {
                originPromptText.text = "Aim at origin and hold steady"
                originOverlay.visibility = View.VISIBLE
                warningOverlay.visibility = View.GONE
                poseInfoPanel.visibility = View.GONE
                devModeSwitch.visibility = View.VISIBLE
                packetLossSwitch.visibility = View.VISIBLE
                settingsButton.visibility = View.VISIBLE
                resetButton.visibility = View.VISIBLE
            }
            AppState.SETTING_ORIGIN -> {
                originPromptText.text = "Setting origin..."
                originOverlay.visibility = View.VISIBLE
                resetButton.visibility = View.VISIBLE
            }
            AppState.OPERATING -> {
                originOverlay.visibility = View.GONE
                warningOverlay.visibility = View.GONE
                poseInfoPanel.visibility = View.VISIBLE
                devModeSwitch.visibility = View.GONE
                packetLossSwitch.visibility = View.GONE
                settingsButton.visibility = View.GONE
                resetButton.visibility = View.VISIBLE
            }
            AppState.PAUSED_DISCONNECTED -> {
                originOverlay.visibility = View.GONE
                warningOverlay.visibility = View.VISIBLE
                poseInfoPanel.visibility = View.GONE
                warningText.text = "CONNECTION LOST"
                settingsButton.visibility = View.VISIBLE
                resetButton.visibility = View.VISIBLE
            }
            AppState.PAUSED_TRACKING_LOST -> {
                originOverlay.visibility = View.GONE
                warningOverlay.visibility = View.GONE
                poseInfoPanel.visibility = View.GONE
                warningText.text = "TRACKING LOST"
                resetButton.visibility = View.VISIBLE
            }
            else -> {}
        }
    }

    private fun handleFrameUpdate(frame: Frame) {
        if (isLogicPaused) return

        val camera = frame.camera
        currentCameraPose = camera.pose

        // QR Scan Logic
        // VULNERABILITY FIX 1: Apply Atomic Lock. If isScanning is true, skip this frame.
        if (shouldScanQr && !isScanning.get()) {
            isScanning.set(true) // Acquire lock

            // Define image variable outside to ensure scope visibility in catch
            var image: Image? = null
            try {
                image = frame.acquireCameraImage()
                val inputImage = InputImage.fromMediaImage(image, 90)

                barcodeScanner.process(inputImage)
                    .addOnSuccessListener { barcodes ->
                        // PHASE 4 FIX / VULN 4 FIX: Context Leak Prevention
                        // If activity is destroying, avoid touching UI elements or leaking context.
                        if (isDestroyed || isFinishing) {
                            image.close()
                            return@addOnSuccessListener
                        }

                        val imgWidth = image.width.toFloat()
                        val imgHeight = image.height.toFloat()

                        // Close image immediately on success
                        image.close()

                        if (barcodes.isNotEmpty()) {
                            shouldScanQr = false
                            val code = barcodes[0]
                            val rawValue = code.rawValue ?: "Unknown"

                            arCoreRenderer.setShapeType(rawValue)

                            val bounds = code.boundingBox
                            if (bounds != null) {
                                val centerImage = floatArrayOf(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                                val centerView = FloatArray(2)

                                frame.transformCoordinates2d(
                                    Coordinates2d.IMAGE_PIXELS, centerImage,
                                    Coordinates2d.VIEW, centerView
                                )

                                runOnUiThread {
                                    val rect = RectF(
                                        centerView[0] - 100, centerView[1] - 100,
                                        centerView[0] + 100, centerView[1] + 100
                                    )
                                    qrOverlayView.setRect(rect)
                                    Toast.makeText(this, "QR Found! Placing 3D Anchor...", Toast.LENGTH_SHORT).show()
                                }

                                val hits = frame.hitTest(centerView[0], centerView[1])

                                var planeHit = hits.firstOrNull {
                                    val trackable = it.trackable
                                    trackable is com.google.ar.core.Plane && trackable.isPoseInPolygon(it.hitPose)
                                }

                                if (planeHit == null) {
                                    planeHit = hits.firstOrNull { it.trackable is com.google.ar.core.Point }
                                }

                                if (planeHit != null) {
                                    val hitPose = planeHit.hitPose
                                    val poseBelow = Pose(
                                        floatArrayOf(hitPose.tx(), hitPose.ty() - 0.10f, hitPose.tz()),
                                        hitPose.rotationQuaternion
                                    )
                                    val carAnchor = planeHit.trackable.createAnchor(poseBelow)
                                    arCoreRenderer.carAnchor = carAnchor
                                } else {
                                    val forwardPose = camera.pose.compose(Pose.makeTranslation(0f, -0.1f, -1.0f))
                                    val fallbackAnchor = arSession?.createAnchor(forwardPose)
                                    arCoreRenderer.carAnchor = fallbackAnchor
                                    runOnUiThread { Toast.makeText(this, "No surface. Spawning mid-air.", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        } else {
                            if (scanRetryCount < 30) {
                                scanRetryCount++
                            } else {
                                shouldScanQr = false
                                runOnUiThread { Toast.makeText(this, "No QR found. Retry.", Toast.LENGTH_SHORT).show() }
                            }
                        }
                    }
                    .addOnFailureListener {
                        // Close image immediately on failure
                        image.close()
                        shouldScanQr = false
                    }
                    .addOnCompleteListener {
                        // CRITICAL FIX: Release lock after task completes (success or failure)
                        isScanning.set(false)
                    }
            } catch (e: Exception) {
                // CRITICAL FIX: Ensure image is closed if setup fails (e.g. InputImage format exception)
                image?.close()
                shouldScanQr = false
                isScanning.set(false) // Release lock if initial setup crashed
                Log.e(TAG, "Scan Exception", e)
            }
        }

        if (camera.trackingState != TrackingState.TRACKING) {
            viewModel.onTrackingLost()
            return
        }

        if (viewModel.uiState.value.appState == AppState.OPERATING && originAnchor == null) {
            originAnchor = arSession?.createAnchor(camera.pose)
            arCoreRenderer.originAnchor = originAnchor
        }

        // CRITICAL FIX: Stale Anchor Drift prevention
        // Only pass anchor pose if it is actively tracking. If PAUSED/STOPPED, pass null to stop robot.
        val validAnchorPose = if (originAnchor?.trackingState == TrackingState.TRACKING) {
            originAnchor?.pose
        } else {
            null
        }

        viewModel.processFrame(camera.pose, frame.timestamp, validAnchorPose)

        if (viewModel.uiState.value.appState == AppState.OPERATING) {
            arCoreRenderer.addTrajectoryPoint(camera.pose.tx(), camera.pose.ty(), camera.pose.tz())
        }
    }

    private fun setupRenderer() {
        if (isRendererSet || ::arCoreRenderer.isInitialized) return
        val session = arSession ?: return
        arCoreRenderer = ARCoreRenderer(this, session) { frame -> handleFrameUpdate(frame) }
        glSurfaceView.setRenderer(arCoreRenderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        isRendererSet = true
    }

    private fun configureSession() {
        arSession?.let { session ->
            val config = Config(session)
            config.focusMode = Config.FocusMode.AUTO
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            session.configure(config)
        }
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
                configureSession()
                setupRenderer()
            } catch (e: Exception) {
                handleSessionCreationError(e); return
            }
        }
        try {
            arSession?.resume()
        } catch (e: CameraNotAvailableException) {
            Toast.makeText(this, "Camera Error", Toast.LENGTH_LONG).show(); arSession = null; return
        }
        glSurfaceView.onResume()
        viewModel.onResume()
    }

    override fun onPause() {
        super.onPause()
        glSurfaceView.onPause()
        arSession?.pause()
        viewModel.onPause()
    }

    private fun handleSessionCreationError(e: Exception) {
        Toast.makeText(this, "AR Error: $e", Toast.LENGTH_LONG).show()
        finish()
    }

    inner class QrOverlayView(context: Context) : View(context) {
        private val paint = Paint().apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 8f
        }
        private var rect: RectF? = null

        fun setRect(r: RectF) {
            rect = r
            invalidate()
        }

        fun clear() {
            rect = null
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            rect?.let { canvas.drawRect(it, paint) }
        }
    }
}