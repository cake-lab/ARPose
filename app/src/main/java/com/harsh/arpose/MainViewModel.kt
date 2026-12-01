package com.harsh.arpose

import android.app.Application
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.ar.core.Pose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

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
    private val imuManager: ImuManager,
    private val hapticManager: HapticManager
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var originSetStartTime: Long? = null
    private var steadyStartTime: Long? = null

    private val arToRosRotation = floatArrayOf(0.707f, 0f, -0.707f, 0f)

    // Protected State
    private val stateMutex = Mutex()

    // Flag to block AR updates while Homing
    private val isHoming = AtomicBoolean(false)

    @Volatile
    private var startRosPosition: FloatArray? = null

    @Volatile
    private var rotationOffset: FloatArray? = null

    private var lastFrozenPose: Pose? = null
    private var activeConfig: ActiveRobotConfig? = null

    @Volatile
    private var latestRemoteState: RemoteRobotState? = null

    private var lastSentTarget: Pose? = null
    private var consecutiveVelocityViolations = 0
    private var framesProcessed = 0

    private val pendingUnclutch = AtomicBoolean(false)
    private val isClutchEngagedAtomic = AtomicBoolean(false)

    // Real-time gripper: sent on slider change regardless of clutch, max 20 Hz with trailing send
    private var lastGripperSentValue: Float? = null
    private var lastGripperSentMs = 0L
    private var gripperSendJob: kotlinx.coroutines.Job? = null
    private val gripperMinIntervalMs = 50L
    private val gripperRetryMs = 150L

    companion object {
        private val STEADY_TIME_MS = 1500L
        private const val VELOCITY_CAP_METERS = 0.15f
    }

    init {
        viewModelScope.launch {
            repository.connectionState.collect { status -> handleConnectionChange(status) }
        }
        viewModelScope.launch {
            repository.remoteRobotState.collect { state -> latestRemoteState = state }
        }
        refreshConfig()
    }

    // Helper to ensure Quaternions are unit length (length = 1.0)
    private fun normalizeQuaternion(q: FloatArray) {
        val len = sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3])
        if (len > 0.0001f) {
            q[0] /= len
            q[1] /= len
            q[2] /= len
            q[3] /= len
        } else {
            q[0] = 0f; q[1] = 0f; q[2] = 0f; q[3] = 1f
        }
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
        Log.i("MainViewModel", "onCleared: Cleanup.")
        repository.cleanup()
    }

    private fun refreshConfig() {
        val config = AppConfig.getActiveConfig(getApplication())
        activeConfig = config

        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val mode = prefs.getString(AppConfig.KEY_ROBOT_MODE, "OMX") ?: "OMX"
        _uiState.value = _uiState.value.copy(currentRobotLabel = mode)
    }

    fun togglePacketLossSimulation(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(isPacketLossSimulated = enabled)
        repository.setPacketLossSimulation(enabled)
    }

    fun selectRobotMode(mode: RobotMode) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val editor = prefs.edit()
        editor.putString(AppConfig.KEY_ROBOT_MODE, mode.name)
        // Note: Individual Limits Saving removed from here as SettingsActivity handles it per mode.
        // We just save the mode and reload.
        editor.apply()
        latestRemoteState = null // never seed targets from the previous robot's pose

        refreshConfig()

        if (_uiState.value.appState == AppState.ROBOT_SELECTION) {
            if (_uiState.value.connectionStatus == "Connected") {
                transitionTo(AppState.WAITING_FOR_STEADY)
            } else {
                transitionTo(AppState.WAITING_FOR_CONNECTION)
            }
        }
    }

    fun setClutch(engaged: Boolean, currentArPose: Pose?, originPose: Pose?) {
        val wasEngaged = _uiState.value.isClutchEngaged
        _uiState.value = _uiState.value.copy(isClutchEngaged = engaged)
        isClutchEngagedAtomic.set(engaged)
        if (wasEngaged != engaged) hapticManager.vibrateClick()
        if (!wasEngaged && engaged) pendingUnclutch.set(true)
    }

    fun setGripperValue(value: Float) {
        if (value == 0.0f || value == 1.0f) {
            if (_uiState.value.gripperValue != value) hapticManager.vibrateClick()
        }
        _uiState.value = _uiState.value.copy(gripperValue = value)
        scheduleGripperSend()
    }

    private fun scheduleGripperSend() {
        val state = _uiState.value
        val isArmRobot = state.currentRobotLabel == "PIPER" || state.currentRobotLabel == "OMX"
        if (state.isDevMode || !isArmRobot) return
        gripperSendJob?.cancel()
        val wait = (lastGripperSentMs + gripperMinIntervalMs - System.currentTimeMillis()).coerceAtLeast(0L)
        gripperSendJob = viewModelScope.launch {
            if (wait > 0) delay(wait)
            // Keep retrying until the latest value is delivered (or superseded/cancelled), so a
            // transient send failure never leaves the robot out of sync until the next slider move.
            while (isActive) {
                val cur = _uiState.value
                if (cur.isDevMode || !(cur.currentRobotLabel == "PIPER" || cur.currentRobotLabel == "OMX")) return@launch
                val v = cur.gripperValue  // latest value at send time (trailing send)
                if (v == lastGripperSentValue) return@launch
                if (repository.sendGripper(v)) {
                    lastGripperSentValue = v
                    lastGripperSentMs = System.currentTimeMillis()
                    return@launch
                }
                delay(gripperRetryMs)
            }
        }
    }

    fun togglePositionTracking(enabled: Boolean) {
        hapticManager.vibrateClick()
        _uiState.value = _uiState.value.copy(isPositionTracking = enabled)
    }

    fun toggleOrientationTracking(enabled: Boolean) {
        hapticManager.vibrateClick()
        _uiState.value = _uiState.value.copy(isOrientationTracking = enabled)
    }

    fun toggleDevMode(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(isDevMode = enabled)
        if (enabled) {
            repository.disconnect()
            transitionTo(AppState.WAITING_FOR_STEADY)
        } else {
            viewModelScope.launch { resetSystem() }
        }
    }

    fun onResetClicked() {
        hapticManager.vibrateClick()
        viewModelScope.launch { resetSystem() }
    }

    fun disconnect() {
        viewModelScope.launch {
            repository.disconnect()
            repository.stopLogging()
            stateMutex.withLock {
                lastFrozenPose = null
                startRosPosition = null
                rotationOffset = null
                lastSentTarget = null
                framesProcessed = 0
                consecutiveVelocityViolations = 0
            }
            transitionTo(AppState.ROBOT_SELECTION)
        }
    }

    // TASK 4: SUSTAINED HOME COMMAND
    fun sendHomeCommand() {
        val config = activeConfig ?: return

        viewModelScope.launch(Dispatchers.IO) {
            // 1. Enter Homing Mode (Blocks AR updates)
            isHoming.set(true)

            withContext(Dispatchers.Main) {
                // FORCE UNCLUTCH and UI Feedback
                _uiState.value = _uiState.value.copy(
                    poseText = "HOMING...",
                    orientationText = "Hold Steady",
                    isClutchEngaged = false
                )
                isClutchEngagedAtomic.set(false)
                Toast.makeText(getApplication(), "Homing...", Toast.LENGTH_SHORT).show()
            }

            // 2. Load Home Pose from Configuration
            val homePos = floatArrayOf(config.homeX, config.homeY, config.homeZ)
            val homeRot = floatArrayOf(config.homeQx, config.homeQy, config.homeQz, config.homeQw)
            normalizeQuaternion(homeRot)

            val homePose = Pose(homePos, homeRot)

            // 3. Reset Internal State
            stateMutex.withLock {
                startRosPosition = null
                rotationOffset = null
                lastFrozenPose = homePose
                pendingUnclutch.set(false)
                lastSentTarget = null
                framesProcessed = 0
                consecutiveVelocityViolations = 0
            }

            // 4. Sustained Loop (2 Seconds)
            val startTime = System.currentTimeMillis()
            var loopSuccess = true

            while (System.currentTimeMillis() - startTime < 2000 && isActive) {
                val sent = repository.sendPoseSynchronous(
                    pose = homePose,
                    timestampNs = System.nanoTime(),
                    gripper = _uiState.value.gripperValue
                )
                if (!sent) loopSuccess = false
                delay(30) // ~33Hz update rate
            }

            isHoming.set(false) // Release lock

            withContext(Dispatchers.Main) {
                if (loopSuccess) {
                    hapticManager.vibrateSuccess()
                    _uiState.value = _uiState.value.copy(
                        poseText = "HOME REACHED",
                        orientationText = "Ready"
                    )
                } else {
                    hapticManager.vibrateWarning()
                    _uiState.value = _uiState.value.copy(
                        poseText = "HOME INCOMPLETE",
                        orientationText = "Network Issues"
                    )
                }
            }
        }
    }

    fun onIpChanged() { repository.reconnect() }

    fun onTrackingLost() {
        if (_uiState.value.appState == AppState.OPERATING) {
            hapticManager.vibrateWarning()
            transitionTo(AppState.PAUSED_TRACKING_LOST)
        }
    }

    fun processFrame(cameraPose: Pose, timestampNs: Long, originAnchorPose: Pose?) {
        // CRITICAL FIX: Block updates if Homing loop is running
        if (isHoming.get()) return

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
                    viewModelScope.launch {
                        stateMutex.withLock {
                            handleOperatingMode(cameraPose, originAnchorPose, timestampNs)
                        }
                    }
                }
            }
            else -> { }
        }
    }

    private fun isIdentityRot(q: FloatArray): Boolean {
        return abs(q[0]) < 1e-3 && abs(q[1]) < 1e-3 && abs(q[2]) < 1e-3 && abs(q[3] - 1f) < 1e-3
    }

    private fun handleOperatingMode(cameraPose: Pose, anchorPose: Pose, timestampNs: Long) {
        val config = activeConfig ?: return
        val state = _uiState.value

        // Robot Specific Home Pose used for offsets
        val homeX = config.homeX
        val homeY = config.homeY
        val homeZ = config.homeZ
        val homeRot = floatArrayOf(config.homeQx, config.homeQy, config.homeQz, config.homeQw)

        val relativePose = anchorPose.inverse().compose(cameraPose)
        val currentRosPos = PoseUtils.rotateVector(arToRosRotation, relativePose.translation)

        val relativeRotationAR = relativePose.rotationQuaternion
        val arToRosRotationInverse = PoseUtils.inverse(arToRosRotation)
        val tempRotation = PoseUtils.multiply(arToRosRotation, relativeRotationAR)
        val currentRosRot = PoseUtils.multiply(tempRotation, arToRosRotationInverse)

        if (startRosPosition == null) {
            startRosPosition = currentRosPos.clone()
            rotationOffset = null
            framesProcessed = 0
            consecutiveVelocityViolations = 0

            val remote = latestRemoteState
            if (remote != null) {
                val remoteRot = remote.pose.rotationQuaternion
                val currentRotInverse = PoseUtils.inverse(currentRosRot)
                rotationOffset = PoseUtils.multiply(remoteRot, currentRotInverse)
                lastFrozenPose = remote.pose
            }
        }

        if (pendingUnclutch.compareAndSet(true, false)) {
            val remote = latestRemoteState

            if (remote != null) {
                startRosPosition!![0] = homeX + currentRosPos[0] - remote.pose.tx()
                startRosPosition!![1] = homeY + currentRosPos[1] - remote.pose.ty()
                startRosPosition!![2] = homeZ + currentRosPos[2] - remote.pose.tz()

                val remoteRot = remote.pose.rotationQuaternion
                val currentRotInverse = PoseUtils.inverse(currentRosRot)
                rotationOffset = PoseUtils.multiply(remoteRot, currentRotInverse)

                lastFrozenPose = remote.pose
                framesProcessed = 0
                consecutiveVelocityViolations = 0

            } else if (lastFrozenPose != null) {
                startRosPosition!![0] = homeX + currentRosPos[0] - lastFrozenPose!!.tx()
                startRosPosition!![1] = homeY + currentRosPos[1] - lastFrozenPose!!.ty()
                startRosPosition!![2] = homeZ + currentRosPos[2] - lastFrozenPose!!.tz()

                val lastRot = lastFrozenPose!!.rotationQuaternion
                val currentRotInverse = PoseUtils.inverse(currentRosRot)
                rotationOffset = PoseUtils.multiply(lastRot, currentRotInverse)
            }
        }

        var targetX: Float
        var targetY: Float
        var targetZ: Float
        var targetRot: FloatArray

        // UNIFIED LOGIC: Use generic robot label logic.
        // Piper and OMX both act as "Arm" robots requiring Clutch.
        val isArmRobot = state.currentRobotLabel == "PIPER" || state.currentRobotLabel == "OMX"
        val isClutched = isClutchEngagedAtomic.get()
        val isMaster = if (isArmRobot) isClutched else true

        if (isMaster) {
            targetX = homeX + (currentRosPos[0] - startRosPosition!![0])
            targetY = homeY + (currentRosPos[1] - startRosPosition!![1])
            targetZ = homeZ + (currentRosPos[2] - startRosPosition!![2])

            if (state.isOrientationTracking) {
                if (rotationOffset == null) {
                    if (lastFrozenPose != null) {
                        val lastRot = lastFrozenPose!!.rotationQuaternion
                        val currentRotInverse = PoseUtils.inverse(currentRosRot)
                        rotationOffset = PoseUtils.multiply(lastRot, currentRotInverse)
                    } else if (latestRemoteState != null) {
                        val remoteRot = latestRemoteState!!.pose.rotationQuaternion
                        val currentRotInverse = PoseUtils.inverse(currentRosRot)
                        rotationOffset = PoseUtils.multiply(remoteRot, currentRotInverse)
                    }
                }

                val baseOffset = rotationOffset ?: floatArrayOf(0f, 0f, 0f, 1f)
                targetRot = PoseUtils.multiply(baseOffset, currentRosRot)
            } else {
                targetRot = homeRot
            }

        } else {
            // PASSIVE / UNCLUTCHED
            val remote = latestRemoteState
            if (remote != null && isArmRobot) {
                targetX = remote.pose.tx()
                targetY = remote.pose.ty()
                targetZ = remote.pose.tz()

                val remoteRot = remote.pose.rotationQuaternion
                if (isIdentityRot(remoteRot) && lastFrozenPose != null && !isIdentityRot(lastFrozenPose!!.rotationQuaternion)) {
                    targetRot = lastFrozenPose!!.rotationQuaternion
                } else {
                    targetRot = remoteRot
                }
            } else {
                targetX = lastFrozenPose?.tx() ?: 0f
                targetY = lastFrozenPose?.ty() ?: 0f
                targetZ = lastFrozenPose?.tz() ?: 0f
                targetRot = lastFrozenPose?.rotationQuaternion ?: floatArrayOf(0f, 0f, 0f, 1f)
            }
        }

        var outX = targetX; var outY = targetY; var outZ = targetZ
        val tempInput = floatArrayOf(targetX, targetY, targetZ)
        outX = tempInput[config.mapX] * config.scale; if (config.invX) outX *= -1f
        outY = tempInput[config.mapY] * config.scale; if (config.invY) outY *= -1f
        outZ = tempInput[config.mapZ] * config.scale; if (config.invZ) outZ *= -1f

        var finalX = if (state.isPositionTracking) outX.coerceIn(config.minX, config.maxX) else 0f
        var finalY = if (state.isPositionTracking) outY.coerceIn(config.minY, config.maxY) else 0f
        var finalZ = if (state.isPositionTracking) outZ.coerceIn(config.minZ, config.maxZ) else 0f

        if (isMaster && lastSentTarget != null) {
            val dx = finalX - lastSentTarget!!.tx()
            val dy = finalY - lastSentTarget!!.ty()
            val dz = finalZ - lastSentTarget!!.tz()
            val dist = sqrt(dx * dx + dy * dy + dz * dz)

            if (dist > VELOCITY_CAP_METERS) {
                if (framesProcessed < 10) {
                    startRosPosition = currentRosPos.clone()
                    targetX = homeX; targetY = homeY; targetZ = homeZ
                    val inputVector = floatArrayOf(targetX, targetY, targetZ)
                    outX = inputVector[config.mapX] * config.scale; if (config.invX) outX *= -1f
                    outY = inputVector[config.mapY] * config.scale; if (config.invY) outY *= -1f
                    outZ = inputVector[config.mapZ] * config.scale; if (config.invZ) outZ *= -1f
                    finalX = if (state.isPositionTracking) outX.coerceIn(config.minX, config.maxX) else 0f
                    finalY = if (state.isPositionTracking) outY.coerceIn(config.minY, config.maxY) else 0f
                    finalZ = if (state.isPositionTracking) outZ.coerceIn(config.minZ, config.maxZ) else 0f
                    consecutiveVelocityViolations = 0
                } else {
                    consecutiveVelocityViolations++
                    if (consecutiveVelocityViolations > 10) {
                        consecutiveVelocityViolations = 0
                    } else {
                        return
                    }
                }
            } else {
                consecutiveVelocityViolations = 0
            }
        } else if (!isMaster) {
            consecutiveVelocityViolations = 0
        }

        framesProcessed++
        lastFrozenPose = Pose(floatArrayOf(targetX, targetY, targetZ), targetRot)
        val finalPose = Pose(floatArrayOf(finalX, finalY, finalZ), targetRot)
        lastSentTarget = finalPose

        if (state.isPositionTracking && isMaster) {
            hapticManager.checkAndVibrateBoundaries(finalX, config.minX, config.maxX)
            hapticManager.checkAndVibrateBoundaries(finalY, config.minY, config.maxY)
            hapticManager.checkAndVibrateBoundaries(finalZ, config.minZ, config.maxZ)
        }

        val shouldSend = !state.isDevMode && isMaster
        repository.sendAndLogPose(finalPose, timestampNs, shouldSend, state.gripperValue)

        val posStr = "Pos: %.2f, %.2f, %.2f".format(Locale.US, finalX, finalY, finalZ)
        val rotStr = "Rot: %.2f, %.2f, %.2f, %.2f".format(Locale.US, targetRot[0], targetRot[1], targetRot[2], targetRot[3])
        _uiState.value = _uiState.value.copy(poseText = posStr, orientationText = rotStr)
    }

    private fun handleConnectionChange(status: String) {
        val isConnected = status == "Connected"
        if (isConnected) lastGripperSentValue = null else latestRemoteState = null
        val currentUi = _uiState.value
        _uiState.value = currentUi.copy(connectionStatus = status)
        if (currentUi.isDevMode) return
        if (currentUi.appState == AppState.ROBOT_SELECTION) return
        if (isConnected) {
            hapticManager.vibrateSuccess()
            if (currentUi.appState == AppState.WAITING_FOR_CONNECTION || currentUi.appState == AppState.PAUSED_DISCONNECTED) transitionTo(AppState.WAITING_FOR_STEADY)
        } else {
            if (currentUi.appState == AppState.OPERATING) {
                hapticManager.vibrateWarning()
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
        if (progress >= 1.0f) {
            hapticManager.vibrateSuccess()
            transitionTo(AppState.OPERATING)
        }
    }

    private fun startReconnectTimer() { viewModelScope.launch { delay(5000); repository.reconnect() } }

    private suspend fun resetSystem() {
        repository.disconnect()
        repository.stopLogging()
        stateMutex.withLock {
            lastFrozenPose = null
            startRosPosition = null
            rotationOffset = null
            lastSentTarget = null
            framesProcessed = 0
            consecutiveVelocityViolations = 0
        }
        if (_uiState.value.isDevMode) transitionTo(AppState.WAITING_FOR_STEADY)
        else {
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
            val haptics = HapticManager(context)
            val app = context.applicationContext as Application
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(app, repo, imu, haptics) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
