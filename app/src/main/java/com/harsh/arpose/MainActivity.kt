package com.harsh.arpose

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.inputmethod.InputMethodManager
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import android.graphics.drawable.LayerDrawable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    // ... [Variables, onCreate, setupViews, setupObservers - same as before] ...
    private lateinit var viewModel: MainViewModel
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
    private lateinit var recordingIndicator: LinearLayout
    private lateinit var progressFillDrawable: LayerDrawable
    private lateinit var piperControlsPanel: LinearLayout
    private lateinit var togglePosition: ToggleButton
    private lateinit var toggleOrientation: ToggleButton
    private lateinit var gripperSeekbar: SeekBar
    private lateinit var clutchButton: Button
    private var arSession: Session? = null
    private var installRequested = false
    private lateinit var arCoreRenderer: ARCoreRenderer
    private var originAnchor: Anchor? = null
    private var currentCameraPose: com.google.ar.core.Pose? = null
    companion object { private const val CAMERA_PERMISSION_CODE = 0 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val factory = MainViewModelFactory(applicationContext)
        viewModel = ViewModelProvider(this, factory)[MainViewModel::class.java]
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
        recordingIndicator = findViewById(R.id.recording_indicator)
        piperControlsPanel = findViewById(R.id.piper_controls_panel)
        togglePosition = findViewById(R.id.toggle_position)
        toggleOrientation = findViewById(R.id.toggle_orientation)
        gripperSeekbar = findViewById(R.id.gripper_seekbar)
        clutchButton = findViewById(R.id.clutch_button)
        findViewById<View>(R.id.robot_selection_overlay)?.visibility = View.GONE
        val originBox = findViewById<View>(R.id.origin_box)
        progressFillDrawable = originBox.background as LayerDrawable
        glSurfaceView.preserveEGLContextOnPause = true
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        val blink = AlphaAnimation(0.0f, 1.0f)
        blink.duration = 500
        blink.startOffset = 20
        blink.repeatMode = Animation.REVERSE
        blink.repeatCount = Animation.INFINITE
        recordingIndicator.getChildAt(0).startAnimation(blink)
    }

    private fun setupObservers() {
        lifecycleScope.launch { viewModel.uiState.collectLatest { state -> updateUi(state) } }
    }

    private fun setupListeners() {
        resetButton.setOnClickListener {
            originAnchor?.detach()
            originAnchor = null
            if (::arCoreRenderer.isInitialized) {
                arCoreRenderer.originAnchor = null
                arCoreRenderer.clearTrajectory()
            }
            viewModel.onResetClicked()
        }
        settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        devModeSwitch.setOnCheckedChangeListener { _, isChecked ->
            viewModel.toggleDevMode(isChecked)
            if (!isChecked) {
                originAnchor?.detach()
                originAnchor = null
                if (::arCoreRenderer.isInitialized) {
                    arCoreRenderer.originAnchor = null
                    arCoreRenderer.clearTrajectory()
                }
            }
        }
        findViewById<Button>(R.id.btn_select_omx)?.setOnClickListener { viewModel.selectRobotMode(RobotMode.OMX) }
        findViewById<Button>(R.id.btn_select_piper)?.setOnClickListener { viewModel.selectRobotMode(RobotMode.PIPER) }
        findViewById<Button>(R.id.btn_select_mobile)?.setOnClickListener { viewModel.selectRobotMode(RobotMode.MOBILE) }
        togglePosition.setOnCheckedChangeListener { _, isChecked -> viewModel.togglePositionTracking(isChecked) }
        toggleOrientation.setOnCheckedChangeListener { _, isChecked -> viewModel.toggleOrientationTracking(isChecked) }
        gripperSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                viewModel.setGripperValue(progress / 100f)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // FIX: Add performClick to satisfy Lint/Accessibility
        clutchButton.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.background.setTint(0xFF00FF00.toInt())
                    viewModel.setClutch(true, currentCameraPose, originAnchor?.pose)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.performClick() // <-- Added
                    v.isPressed = false
                    v.background.setTint(0xFFFF4444.toInt())
                    viewModel.setClutch(false, null, null)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.background.setTint(0xFFFF4444.toInt())
                    viewModel.setClutch(false, null, null)
                    true
                }
                else -> false
            }
        }
    }

    private fun updateUi(state: UiState) {
        tvConnectionStatus.text = state.connectionStatus
        statusIndicator.isActivated = state.connectionStatus == "Connected" || state.isDevMode
        tvPosition.text = state.poseText
        tvOrientation.text = state.orientationText
        progressFillDrawable.findDrawableByLayerId(R.id.progress_fill).level = state.originProgress
        recordingIndicator.visibility = if (state.isRecording) View.VISIBLE else View.GONE

        if (state.appState == AppState.ROBOT_SELECTION) {
            findViewById<View>(R.id.robot_selection_overlay).visibility = View.VISIBLE
            findViewById<View>(R.id.connection_status_group).visibility = View.GONE
            settingsButton.visibility = View.VISIBLE
            resetButton.visibility = View.GONE
            devModeSwitch.visibility = View.GONE
            piperControlsPanel.visibility = View.GONE
            return
        } else {
            findViewById<View>(R.id.robot_selection_overlay).visibility = View.GONE
            findViewById<View>(R.id.connection_status_group).visibility = View.VISIBLE
        }

        if (state.appState == AppState.OPERATING && state.currentRobotLabel == "PIPER") {
            piperControlsPanel.visibility = View.VISIBLE
        } else {
            piperControlsPanel.visibility = View.GONE
        }

        when (state.appState) {
            AppState.WAITING_FOR_CONNECTION -> {
                originOverlay.visibility = View.GONE
                warningOverlay.visibility = View.VISIBLE
                poseInfoPanel.visibility = View.GONE
                warningText.text = "Waiting for Connection..."
                devModeSwitch.visibility = View.VISIBLE
                settingsButton.visibility = View.VISIBLE
                resetButton.visibility = View.GONE
            }
            AppState.WAITING_FOR_STEADY -> {
                originPromptText.text = "Aim at origin and hold steady"
                originOverlay.visibility = View.VISIBLE
                warningOverlay.visibility = View.GONE
                poseInfoPanel.visibility = View.GONE
                devModeSwitch.visibility = View.VISIBLE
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
                warningOverlay.visibility = View.VISIBLE
                poseInfoPanel.visibility = View.GONE
                warningText.text = "TRACKING LOST"
                resetButton.visibility = View.VISIBLE
            }
            else -> {}
        }
    }

    private fun handleFrameUpdate(frame: Frame) {
        val camera = frame.camera
        currentCameraPose = camera.pose

        if (camera.trackingState != TrackingState.TRACKING) {
            viewModel.onTrackingLost()
            return
        }

        if (viewModel.uiState.value.appState == AppState.OPERATING && originAnchor == null) {
            originAnchor = arSession?.createAnchor(camera.pose)
            arCoreRenderer.originAnchor = originAnchor
        }

        viewModel.processFrame(camera.pose, frame.timestamp, originAnchor?.pose)

        if (viewModel.uiState.value.appState == AppState.OPERATING) {
            arCoreRenderer.addTrajectoryPoint(camera.pose.tx(), camera.pose.ty(), camera.pose.tz())
        }
    }

    private fun setupRenderer() {
        if (::arCoreRenderer.isInitialized) return
        val session = arSession ?: return
        arCoreRenderer = ARCoreRenderer(this, session) { frame -> handleFrameUpdate(frame) }
        glSurfaceView.setRenderer(arCoreRenderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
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
}