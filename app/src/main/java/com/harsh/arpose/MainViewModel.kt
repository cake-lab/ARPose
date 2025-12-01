package com.harsh.arpose

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.ar.core.Pose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.max

// --- Robot Configurations ---
enum class RobotMode(val label: String) {
    OMX("OMX Arm"),
    PIPER("PiPER Arm"),
    MOBILE("Mobile Robot")
}

data class RobotConfig(
    val minX: Float, val maxX: Float,
    val minY: Float, val maxY: Float,
    val minZ: Float, val maxZ: Float
)

// Define the strict states the UI can be in
enum class AppState {
    WAITING_FOR_CONNECTION,
    WAITING_FOR_STEADY,
    SETTING_ORIGIN,
    OPERATING,
    PAUSED_DISCONNECTED,
    PAUSED_TRACKING_LOST
}

// Data class for UI updates
data class UiState(
    val appState: AppState = AppState.WAITING_FOR_CONNECTION,
    val connectionStatus: String = "Disconnected",
    val poseText: String = "Position: 0,0,0",
    val orientationText: String = "Orientation: 0,0,0,1",
    val originProgress: Int = 0,
    val isRecording: Boolean = false,
    val isDevMode: Boolean = false,
    val currentRobot: RobotMode = RobotMode.OMX // Track selected robot
)

class MainViewModel(
    private val repository: RoboticsRepository,
    private val imuManager: ImuManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Logic Variables
    private var originSetStartTime: Long? = null
    private var steadyStartTime: Long? = null
    private val arToRosRotation = floatArrayOf(0.707f, 0f, -0.707f, 0f)

    // Active Safety Constraints (Default to OMX)
    private var activeConfig = CONFIG_OMX

    companion object {
        private val STEADY_TIME_MS = 1500L

        // --- Workspace Definitions (Meters) ---
        // OMX: Current Defaults
        private val CONFIG_OMX = RobotConfig(0.15f, 0.28f, -0.28f, 0.28f, 0.15f, 0.28f)

        // PiPER: 0.5cm - 30cm, +/- 25cm Y, 0.5cm - 40cm Z
        private val CONFIG_PIPER = RobotConfig(0.005f, 0.30f, -0.25f, 0.25f, 0.005f, 0.40f)

        // Mobile Robot: No real limits (set high)
        private val CONFIG_MOBILE = RobotConfig(-10.0f, 10.0f, -10.0f, 10.0f, -2.0f, 2.0f)
    }

    init {
        viewModelScope.launch {
            repository.connectionState.collect { status ->
                handleConnectionChange(status)
            }
        }
    }

    // --- Lifecycle Hooks (CRITICAL FIX) ---
    fun onResume() {
        imuManager.start()
        onIpChanged() // Trigger connection check
    }

    fun onPause() {
        imuManager.stop()
        repository.stopLogging() // Safety stop
    }

    // --- Robot Selection ---
    fun selectRobotMode(mode: RobotMode) {
        activeConfig = when (mode) {
            RobotMode.OMX -> CONFIG_OMX
            RobotMode.PIPER -> CONFIG_PIPER
            RobotMode.MOBILE -> CONFIG_MOBILE
        }
        _uiState.value = _uiState.value.copy(currentRobot = mode)
    }

    // --- Input Events ---

    fun toggleDevMode(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(isDevMode = enabled)
        if (enabled) {
            repository.disconnect()
            transitionTo(AppState.WAITING_FOR_STEADY)
        } else {
            resetSystem()
        }
    }

    fun onResetClicked() {
        resetSystem()
    }

    fun onIpChanged() {
        repository.reconnect()
    }

    fun onTrackingLost() {
        if (_uiState.value.appState == AppState.OPERATING) {
            transitionTo(AppState.PAUSED_TRACKING_LOST)
        }
    }

    // The Heartbeat
    fun processFrame(cameraPose: Pose, timestampNs: Long, originAnchorPose: Pose?) {
        val currentState = _uiState.value.appState

        if (currentState == AppState.PAUSED_TRACKING_LOST) {
            transitionTo(AppState.OPERATING)
            return
        }

        when (currentState) {
            AppState.WAITING_FOR_STEADY -> checkSteadiness()
            AppState.SETTING_ORIGIN -> handleOriginSetting()
            AppState.OPERATING -> {
                if (originAnchorPose != null) {
                    handleOperatingMode(cameraPose, originAnchorPose, timestampNs)
                }
            }
            else -> { /* Do nothing */ }
        }
    }

    private fun handleConnectionChange(status: String) {
        val isConnected = status == "Connected"
        val currentUi = _uiState.value

        _uiState.value = currentUi.copy(connectionStatus = status)

        if (currentUi.isDevMode) return

        if (isConnected) {
            if (currentUi.appState == AppState.WAITING_FOR_CONNECTION || currentUi.appState == AppState.PAUSED_DISCONNECTED) {
                transitionTo(AppState.WAITING_FOR_STEADY)
            }
        } else {
            if (currentUi.appState == AppState.OPERATING) {
                transitionTo(AppState.PAUSED_DISCONNECTED)
                startReconnectTimer()
            } else if (currentUi.appState != AppState.PAUSED_DISCONNECTED) {
                transitionTo(AppState.WAITING_FOR_CONNECTION)
            }
        }
    }

    private fun handleOperatingMode(cameraPose: Pose, anchorPose: Pose, timestampNs: Long) {
        // Safety: If sensors aren't steady (e.g. dropped phone), handle here.
        // For now, we trust the user in OP mode, but could add "Dead Man" checks.

        // 1. Transform AR -> ROS
        val relativePose = anchorPose.inverse().compose(cameraPose)
        val transformedTranslation = PoseUtils.rotateVector(arToRosRotation, relativePose.translation)
        val relativeRotationAR = relativePose.rotationQuaternion
        val arToRosRotationInverse = PoseUtils.inverse(arToRosRotation)
        val tempRotation = PoseUtils.multiply(arToRosRotation, relativeRotationAR)
        val finalRotation = PoseUtils.multiply(tempRotation, arToRosRotationInverse)

        // 2. Dynamic Clamping (Using activeConfig)
        val rawX = transformedTranslation[0]
        val rawY = transformedTranslation[1]
        val rawZ = transformedTranslation[2]

        // Apply Clamps
        val finalX = rawX.coerceIn(activeConfig.minX, activeConfig.maxX)
        val finalY = rawY.coerceIn(activeConfig.minY, activeConfig.maxY)
        val finalZ = rawZ.coerceIn(activeConfig.minZ, activeConfig.maxZ)

        // 3. Send
        val finalPose = Pose(floatArrayOf(finalX, finalY, finalZ), finalRotation)
        val shouldSend = !_uiState.value.isDevMode
        repository.sendAndLogPose(finalPose, timestampNs, shouldSend)

        // 4. Update UI Text
        val posStr = "Pos: %.2f, %.2f, %.2f".format(Locale.US, finalX, finalY, finalZ)
        val rotStr = "Rot: %.2f, %.2f, %.2f, %.2f".format(Locale.US, finalRotation[0], finalRotation[1], finalRotation[2], finalRotation[3])

        _uiState.value = _uiState.value.copy(poseText = posStr, orientationText = rotStr)
    }

    private fun checkSteadiness() {
        if (imuManager.isSteady()) {
            if (steadyStartTime == null) steadyStartTime = System.currentTimeMillis()
            if (System.currentTimeMillis() - steadyStartTime!! >= STEADY_TIME_MS) {
                transitionTo(AppState.SETTING_ORIGIN)
            }
        } else {
            steadyStartTime = null
        }
    }

    private fun handleOriginSetting() {
        if (!imuManager.isSteady()) {
            transitionTo(AppState.WAITING_FOR_STEADY)
            originSetStartTime = null
            return
        }

        if (originSetStartTime == null) originSetStartTime = System.currentTimeMillis()

        val elapsed = System.currentTimeMillis() - originSetStartTime!!
        val progress = (elapsed / 1500.0f).coerceIn(0.0f, 1.0f)

        _uiState.value = _uiState.value.copy(originProgress = (progress * 10000).toInt())

        if (progress >= 1.0f) {
            transitionTo(AppState.OPERATING)
        }
    }

    private fun startReconnectTimer() {
        viewModelScope.launch {
            delay(5000)
            repository.reconnect()
        }
    }

    private fun resetSystem() {
        repository.disconnect()
        repository.stopLogging()
        originSetStartTime = null
        steadyStartTime = null

        if (_uiState.value.isDevMode) {
            transitionTo(AppState.WAITING_FOR_STEADY)
        } else {
            repository.reconnect()
            transitionTo(AppState.WAITING_FOR_CONNECTION)
        }
    }

    private fun transitionTo(newState: AppState) {
        val isRecording = newState == AppState.OPERATING
        if (isRecording != _uiState.value.isRecording) {
            if (isRecording) repository.startLogging() else repository.stopLogging()
        }
        _uiState.value = _uiState.value.copy(appState = newState, isRecording = isRecording)
    }
}

class MainViewModelFactory(private val context: Context) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            val repo = RoboticsRepository(context)
            val imu = ImuManager(context)
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(repo, imu) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}