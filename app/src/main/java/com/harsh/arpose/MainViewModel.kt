package com.harsh.arpose

import android.content.Context
import androidx.lifecycle.AndroidViewModel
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
import android.app.Application

data class UiState(
    val appState: AppState = AppState.ROBOT_SELECTION,
    val connectionStatus: String = "Disconnected",
    val poseText: String = "Position: 0,0,0",
    val orientationText: String = "Orientation: 0,0,0,1",
    val originProgress: Int = 0,
    val isRecording: Boolean = false,
    val isDevMode: Boolean = false,
    val currentRobotLabel: String = "OMX",
    val isPositionTracking: Boolean = true,
    val isOrientationTracking: Boolean = true,
    val gripperValue: Float = 0.0f,
    val isClutchEngaged: Boolean = false,
    val isPacketLossSimulated: Boolean = false
)

class MainViewModel(
    application: Application,
    private val repository: RoboticsRepository,
    private val imuManager: ImuManager
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var originSetStartTime: Long? = null
    private var steadyStartTime: Long? = null

    // Coordinate transformation from ARCore (Y-up) to ROS (Z-up)
    private val arToRosRotation = floatArrayOf(0.707f, 0f, -0.707f, 0f)

    // Phase 3: Configurable Home Pose
    // Default to 0,0,0 but updated via refreshConfig()
    private var robotHomePose = floatArrayOf(0f, 0f, 0f)

    private var startRosPosition: FloatArray? = null     // Captured on session start or clutch re-engagement
    private var lastFrozenPose: Pose? = null // Stores the Pre-Mapped (Raw ROS) pose
    private var activeConfig: ActiveRobotConfig? = null

    // Defect 1 Fix: Flag to recalculate start pos
    private var pendingUnclutch = false

    companion object {
        private val STEADY_TIME_MS = 1500L
    }

    init {
        viewModelScope.launch {
            repository.connectionState.collect { status ->
                handleConnectionChange(status)
            }
        }
        refreshConfig()
    }

    fun onResume() {
        refreshConfig()
        imuManager.start()
        onIpChanged()
    }

    fun onPause() {
        imuManager.stop()
        repository.stopLogging()
    }

    override fun onCleared() {
        super.onCleared()
        // Defect 2 Fix (Part B): Call repository cleanup when ViewModel dies
        repository.cleanup()
    }

    private fun refreshConfig() {
        val config = AppConfig.getActiveConfig(getApplication())
        activeConfig = config

        // NEW: Load configurable Home Pose
        robotHomePose[0] = config.homeX
        robotHomePose[1] = config.homeY
        robotHomePose[2] = config.homeZ

        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val mode = prefs.getString(AppConfig.KEY_ROBOT_MODE, "OMX") ?: "OMX"
        _uiState.value = _uiState.value.copy(currentRobotLabel = mode)
    }

    // Toggle Simulation
    fun togglePacketLossSimulation(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(isPacketLossSimulated = enabled)
        repository.setPacketLossSimulation(enabled)
    }

    fun selectRobotMode(mode: RobotMode) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val editor = prefs.edit()
        editor.putString(AppConfig.KEY_ROBOT_MODE, mode.name)
        val config = AppConfig.getSavedRobotConfig(getApplication(), mode)
        editor.putFloat(AppConfig.KEY_LIM_X_MIN, config.minX)
        editor.putFloat(AppConfig.KEY_LIM_X_MAX, config.maxX)
        editor.putFloat(AppConfig.KEY_LIM_Y_MIN, config.minY)
        editor.putFloat(AppConfig.KEY_LIM_Y_MAX, config.maxY)
        editor.putFloat(AppConfig.KEY_LIM_Z_MIN, config.minZ)
        editor.putFloat(AppConfig.KEY_LIM_Z_MAX, config.maxZ)
        editor.apply()
        refreshConfig()
        if (_uiState.value.appState == AppState.ROBOT_SELECTION) {
            if (_uiState.value.connectionStatus == "Connected") {
                transitionTo(AppState.WAITING_FOR_STEADY)
            } else {
                transitionTo(AppState.WAITING_FOR_CONNECTION)
            }
        }
    }

    // Anti-Snap Logic
    // Defect 1 Fix: Do not overwrite Home. Use flag to recalculate Start relative to Home.
    fun setClutch(engaged: Boolean, currentArPose: Pose?, originPose: Pose?) {
        val wasEngaged = _uiState.value.isClutchEngaged
        _uiState.value = _uiState.value.copy(isClutchEngaged = engaged)

        // When transitioning from Released -> Engaged (Button Pressed)
        if (!wasEngaged && engaged) {
            pendingUnclutch = true
        }
    }

    fun setGripperValue(value: Float) { _uiState.value = _uiState.value.copy(gripperValue = value) }
    fun togglePositionTracking(enabled: Boolean) { _uiState.value = _uiState.value.copy(isPositionTracking = enabled) }
    fun toggleOrientationTracking(enabled: Boolean) { _uiState.value = _uiState.value.copy(isOrientationTracking = enabled) }

    fun toggleDevMode(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(isDevMode = enabled)
        if (enabled) {
            repository.disconnect()
            transitionTo(AppState.WAITING_FOR_STEADY)
        } else { resetSystem() }
    }

    fun onResetClicked() { resetSystem() }
    fun onIpChanged() { repository.reconnect() }

    fun onTrackingLost() {
        if (_uiState.value.appState == AppState.OPERATING) transitionTo(AppState.PAUSED_TRACKING_LOST)
    }

    fun processFrame(cameraPose: Pose, timestampNs: Long, originAnchorPose: Pose?) {
        val currentState = _uiState.value.appState
        if (currentState == AppState.PAUSED_TRACKING_LOST) {
            transitionTo(AppState.OPERATING)
            return
        }
        when (currentState) {
            AppState.WAITING_FOR_STEADY -> checkSteadiness()
            AppState.SETTING_ORIGIN -> handleOriginSetting()
            AppState.OPERATING -> if (originAnchorPose != null) handleOperatingMode(cameraPose, originAnchorPose, timestampNs)
            else -> { }
        }
    }

    // Relative Control & Heartbeat Logic
    private fun handleOperatingMode(cameraPose: Pose, anchorPose: Pose, timestampNs: Long) {
        val config = activeConfig ?: return
        val state = _uiState.value

        // 1. Calculate Absolute Position relative to AR Origin
        val relativePose = anchorPose.inverse().compose(cameraPose)
        val currentRosPos = PoseUtils.rotateVector(arToRosRotation, relativePose.translation)

        // 2. Capture Start Position (if first frame)
        if (startRosPosition == null) {
            startRosPosition = currentRosPos.clone()
        }

        // Defect 1 Fix: Recalculate Start Pose if pending unclutch
        if (pendingUnclutch && lastFrozenPose != null) {
            // Formula: Start = Home + Current - LastFrozen
            // This ensures: Target = Home + (Current - Start) == LastFrozen
            startRosPosition!![0] = robotHomePose[0] + currentRosPos[0] - lastFrozenPose!!.tx()
            startRosPosition!![1] = robotHomePose[1] + currentRosPos[1] - lastFrozenPose!!.ty()
            startRosPosition!![2] = robotHomePose[2] + currentRosPos[2] - lastFrozenPose!!.tz()
            pendingUnclutch = false
        }

        var targetX: Float
        var targetY: Float
        var targetZ: Float

        // 3. Determine Target based on Clutch State
        // For Piper/Mobile: If Clutch Engaged (Button Down), Move. Else, Freeze.
        // For OMX (Default): Always Move unless logic changes, but applying relative logic globally.
        val isClutchedMoving = if (state.currentRobotLabel == "PIPER") state.isClutchEngaged else true

        if (isClutchedMoving) {
            // RELATIVE CONTROL LOGIC: Target = Home + (Current - Start)
            targetX = robotHomePose[0] + (currentRosPos[0] - startRosPosition!![0])
            targetY = robotHomePose[1] + (currentRosPos[1] - startRosPosition!![1])
            targetZ = robotHomePose[2] + (currentRosPos[2] - startRosPosition!![2])
        } else {
            // CLUTCH HEARTBEAT LOGIC: Target = Last Frozen Position (Watchdog Feed)
            targetX = lastFrozenPose?.tx() ?: 0f
            targetY = lastFrozenPose?.ty() ?: 0f
            targetZ = lastFrozenPose?.tz() ?: 0f
        }

        // 4. Map & Scale (Standard Mapping)
        val inputVector = floatArrayOf(targetX, targetY, targetZ)
        var outX = inputVector[config.mapX] * config.scale; if (config.invX) outX *= -1f
        var outY = inputVector[config.mapY] * config.scale; if (config.invY) outY *= -1f
        var outZ = inputVector[config.mapZ] * config.scale; if (config.invZ) outZ *= -1f

        // 5. Apply Safety Limits
        val finalX = if (state.isPositionTracking) outX.coerceIn(config.minX, config.maxX) else 0f
        val finalY = if (state.isPositionTracking) outY.coerceIn(config.minY, config.maxY) else 0f
        val finalZ = if (state.isPositionTracking) outZ.coerceIn(config.minZ, config.maxZ) else 0f

        // 6. Orientation Logic
        val relativeRotationAR = relativePose.rotationQuaternion
        val arToRosRotationInverse = PoseUtils.inverse(arToRosRotation)
        val tempRotation = PoseUtils.multiply(arToRosRotation, relativeRotationAR)
        val finalRotation = PoseUtils.multiply(tempRotation, arToRosRotationInverse)
        val targetRot = if (state.isOrientationTracking) finalRotation else floatArrayOf(0f, 0f, 0f, 1f)

        // 7. Update Last Frozen Pose (PRE-MAPPED) for Anti-Snap Math
        if (isClutchedMoving) {
            lastFrozenPose = Pose(floatArrayOf(targetX, targetY, targetZ), targetRot)
        }

        val finalPose = Pose(floatArrayOf(finalX, finalY, finalZ), targetRot)
        val shouldSend = !state.isDevMode

        // 8. Send to Robot (Includes Heartbeat logic if !isClutchedMoving)
        repository.sendAndLogPose(finalPose, timestampNs, shouldSend, state.gripperValue)

        val posStr = "Pos: %.2f, %.2f, %.2f".format(Locale.US, finalX, finalY, finalZ)
        val rotStr = "Rot: %.2f, %.2f, %.2f, %.2f".format(Locale.US, targetRot[0], targetRot[1], targetRot[2], targetRot[3])
        _uiState.value = _uiState.value.copy(poseText = posStr, orientationText = rotStr)
    }

    private fun handleConnectionChange(status: String) {
        val isConnected = status == "Connected"
        val currentUi = _uiState.value
        _uiState.value = currentUi.copy(connectionStatus = status)
        if (currentUi.isDevMode) return
        if (currentUi.appState == AppState.ROBOT_SELECTION) return
        if (isConnected) {
            if (currentUi.appState == AppState.WAITING_FOR_CONNECTION || currentUi.appState == AppState.PAUSED_DISCONNECTED) transitionTo(AppState.WAITING_FOR_STEADY)
        } else {
            if (currentUi.appState == AppState.OPERATING) {
                transitionTo(AppState.PAUSED_DISCONNECTED)
                startReconnectTimer()
            } else if (currentUi.appState != AppState.PAUSED_DISCONNECTED) {
                transitionTo(AppState.WAITING_FOR_CONNECTION)
            }
        }
    }

    private fun checkSteadiness() {
        if (imuManager.isSteady()) {
            if (steadyStartTime == null) steadyStartTime = System.currentTimeMillis()
            if (System.currentTimeMillis() - steadyStartTime!! >= STEADY_TIME_MS) transitionTo(AppState.SETTING_ORIGIN)
        } else steadyStartTime = null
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
        if (progress >= 1.0f) transitionTo(AppState.OPERATING)
    }

    private fun startReconnectTimer() { viewModelScope.launch { delay(5000); repository.reconnect() } }

    private fun resetSystem() {
        repository.disconnect()
        repository.stopLogging()
        originSetStartTime = null
        steadyStartTime = null
        lastFrozenPose = null
        startRosPosition = null // Reset Relative Control
        if (_uiState.value.isDevMode) transitionTo(AppState.WAITING_FOR_STEADY)
        else {
            repository.reconnect()
            transitionTo(AppState.WAITING_FOR_CONNECTION)
        }
    }

    private fun transitionTo(newState: AppState) {
        val isRecording = newState == AppState.OPERATING
        // If entering Operating mode, ensure start position is reset to capture fresh state
        if (newState == AppState.OPERATING) {
            startRosPosition = null
        }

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
            val app = context.applicationContext as Application
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(app, repo, imu) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}