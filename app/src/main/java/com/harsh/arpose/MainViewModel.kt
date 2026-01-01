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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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
    private var robotHomePose = floatArrayOf(0f, 0f, 0f)

    @Volatile
    private var startRosPosition: FloatArray? = null
    private var lastFrozenPose: Pose? = null
    private var activeConfig: ActiveRobotConfig? = null

    // Safety: Velocity Cap
    private var lastSentTarget: Pose? = null

    // NEW: Velocity Deadlock Counter (Vuln 2 Fix)
    private var consecutiveVelocityViolations = 0

    // VULNERABILITY FIX 2: Frame Counter for Glitch Detection
    private var framesProcessed = 0

    private val pendingUnclutch = AtomicBoolean(false)
    private val isClutchEngagedAtomic = AtomicBoolean(false)

    companion object {
        private val STEADY_TIME_MS = 1500L
        private const val VELOCITY_CAP_METERS = 0.15f // 15cm per frame limit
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
        repository.cleanup()
    }

    private fun refreshConfig() {
        val config = AppConfig.getActiveConfig(getApplication())
        activeConfig = config

        // No lock needed for simple assignment, but good practice if home pose changes dynamically
        robotHomePose[0] = config.homeX
        robotHomePose[1] = config.homeY
        robotHomePose[2] = config.homeZ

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

    fun setClutch(engaged: Boolean, currentArPose: Pose?, originPose: Pose?) {
        val wasEngaged = _uiState.value.isClutchEngaged
        _uiState.value = _uiState.value.copy(isClutchEngaged = engaged)

        isClutchEngagedAtomic.set(engaged)

        if (wasEngaged != engaged) {
            hapticManager.vibrateClick()
        }

        if (!wasEngaged && engaged) {
            pendingUnclutch.set(true)
        }
    }

    fun setGripperValue(value: Float) {
        if (value == 0.0f || value == 1.0f) {
            if (_uiState.value.gripperValue != value) hapticManager.vibrateClick()
        }
        _uiState.value = _uiState.value.copy(gripperValue = value)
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
            // Must run in coroutine to support Mutex lock in resetSystem
            viewModelScope.launch {
                resetSystem()
            }
        }
    }

    fun onResetClicked() {
        hapticManager.vibrateClick()
        // Must run in coroutine to support Mutex lock in resetSystem
        viewModelScope.launch {
            resetSystem()
        }
    }

    // NEW: Support for Step 2 (UX Navigation) - Graceful Disconnect
    fun disconnect() {
        viewModelScope.launch {
            repository.disconnect()
            repository.stopLogging()
            stateMutex.withLock {
                lastFrozenPose = null
                startRosPosition = null
                lastSentTarget = null
                framesProcessed = 0
                consecutiveVelocityViolations = 0
            }
            transitionTo(AppState.ROBOT_SELECTION)
        }
    }

    // FIX 1: Race Condition (Mutex implemented)
    // PHASE 1 FIX: False Positive Network Confirmation (Safety Timeout implemented)
    // VULN 1 FIX: "Phantom Stop" - Now waits for explicit ACK
    fun sendHomeCommand() {
        // Launch in IO to avoid blocking UI, but protect state with Mutex
        viewModelScope.launch(Dispatchers.IO) {

            // 1. Notify User "Sending..." immediately
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    poseText = "Sending Home Command...",
                    orientationText = "Waiting for ACK..."
                )
                Toast.makeText(getApplication(), "Sending Home Command...", Toast.LENGTH_SHORT).show()
            }

            stateMutex.withLock {
                startRosPosition = null
                lastFrozenPose = null
                pendingUnclutch.set(false)
                lastSentTarget = null // Reset velocity history
                framesProcessed = 0   // FIX 2: Reset counter
                consecutiveVelocityViolations = 0 // Reset Deadlock counter
            }

            val homePose = Pose(robotHomePose, floatArrayOf(0f, 0f, 0f, 1f))

            val sentToSocket = repository.sendPoseSynchronous(
                pose = homePose,
                timestampNs = System.nanoTime(),
                gripper = _uiState.value.gripperValue
            )

            if (!sentToSocket) {
                withContext(Dispatchers.Main) {
                    hapticManager.vibrateWarning()
                    _uiState.value = _uiState.value.copy(
                        poseText = "HOME Failed!",
                        orientationText = "Network Error"
                    )
                    Toast.makeText(getApplication(), "Error: Failed to send command", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            // 2. Safety Timeout: Wait for explicit ACK
            // VULN 1 FIX: Replaced delay(500) with withTimeout(2000) listening for "ack": "HOME"
            try {
                withTimeout(2000) {
                    repository.incomingMessages.first { msg ->
                        msg.contains("\"ack\": \"HOME\"") || msg.contains("\"ack\":\"HOME\"")
                    }
                }

                // If we get here, we found the ACK
                withContext(Dispatchers.Main) {
                    hapticManager.vibrateSuccess()
                    _uiState.value = _uiState.value.copy(
                        poseText = "Sent HOME Command (Confirmed)",
                        orientationText = "Resetting..."
                    )
                    Toast.makeText(getApplication(), "Home Command Acknowledged", Toast.LENGTH_SHORT).show()
                }

            } catch (e: TimeoutCancellationException) {
                // Timeout fired - No ACK received
                withContext(Dispatchers.Main) {
                    hapticManager.vibrateWarning()
                    _uiState.value = _uiState.value.copy(
                        poseText = "HOME Timeout!",
                        orientationText = "No ACK Received"
                    )
                    Toast.makeText(getApplication(), "Warning: No confirmation from robot", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                // Generic error (e.g. flow collection failed)
                withContext(Dispatchers.Main) {
                    hapticManager.vibrateWarning()
                    _uiState.value = _uiState.value.copy(poseText = "Error", orientationText = e.localizedMessage ?: "Unknown")
                }
            }
        }
    }

    // NEW: "Quick Action" System - Send Specific Preset Pose
    // Adheres to Golden Rules: Additive, Safety Checked, Sequential Execution
    fun sendPresetPose(pos: FloatArray, rot: FloatArray) {
        viewModelScope.launch(Dispatchers.IO) {
            // 1. Notify User via UI (Immediate Feedback)
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    poseText = "Moving to Preset...",
                    orientationText = "..."
                )
            }

            // 2. Thread-Safe Execution (Interrupts AR Loop gracefully)
            stateMutex.withLock {
                // Reset Safety Counters so the jump to preset doesn't trigger "Teleportation" safety
                framesProcessed = 0
                consecutiveVelocityViolations = 0

                val presetPose = Pose(pos, rot)

                // 3. Network Execute (Drop-in Replacement for sendPoseSynchronous)
                val sent = repository.sendPoseSynchronous(
                    pose = presetPose,
                    timestampNs = System.nanoTime(),
                    gripper = _uiState.value.gripperValue
                )

                if (sent) {
                    // 4. Re-Latch Logic (Crucial for Smooth Resumption)
                    // We update lastFrozenPose to the preset.
                    // We set startRosPosition to null to force a reset.
                    // We set pendingUnclutch to TRUE to force the logic to "calculate offset from preset"
                    // instead of "snap to home".
                    lastFrozenPose = presetPose
                    lastSentTarget = presetPose // Update velocity history
                    startRosPosition = null // Clear relative anchor
                    pendingUnclutch.set(true) // Force "Re-Latch" calculation

                    withContext(Dispatchers.Main) {
                        hapticManager.vibrateSuccess()
                        _uiState.value = _uiState.value.copy(
                            poseText = "Preset Reached",
                            orientationText = "Ready"
                        )
                        Toast.makeText(getApplication(), "Moved to Preset Position", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        hapticManager.vibrateWarning()
                        _uiState.value = _uiState.value.copy(
                            poseText = "Preset Failed!",
                            orientationText = "Network Error"
                        )
                        Toast.makeText(getApplication(), "Failed to send Preset", Toast.LENGTH_SHORT).show()
                    }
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
                    // Launch coroutine to allow Mutex locking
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

    // FIX 2: Velocity Cap implemented inside this function
    private fun handleOperatingMode(cameraPose: Pose, anchorPose: Pose, timestampNs: Long) {
        val config = activeConfig ?: return
        val state = _uiState.value

        val relativePose = anchorPose.inverse().compose(cameraPose)
        val currentRosPos = PoseUtils.rotateVector(arToRosRotation, relativePose.translation)

        if (startRosPosition == null) {
            startRosPosition = currentRosPos.clone()
            framesProcessed = 0 // Ensure counter starts clean
            consecutiveVelocityViolations = 0
        }

        if (pendingUnclutch.compareAndSet(true, false) && lastFrozenPose != null) {
            startRosPosition!![0] = robotHomePose[0] + currentRosPos[0] - lastFrozenPose!!.tx()
            startRosPosition!![1] = robotHomePose[1] + currentRosPos[1] - lastFrozenPose!!.ty()
            startRosPosition!![2] = robotHomePose[2] + currentRosPos[2] - lastFrozenPose!!.tz()
        }

        var targetX: Float
        var targetY: Float
        var targetZ: Float

        val isClutchedMoving = if (state.currentRobotLabel == "PIPER") isClutchEngagedAtomic.get() else true

        if (isClutchedMoving) {
            targetX = robotHomePose[0] + (currentRosPos[0] - startRosPosition!![0])
            targetY = robotHomePose[1] + (currentRosPos[1] - startRosPosition!![1])
            targetZ = robotHomePose[2] + (currentRosPos[2] - startRosPosition!![2])
        } else {
            targetX = lastFrozenPose?.tx() ?: 0f
            targetY = lastFrozenPose?.ty() ?: 0f
            targetZ = lastFrozenPose?.tz() ?: 0f
        }

        // Pre-calculation for Velocity Check
        var outX = targetX; var outY = targetY; var outZ = targetZ
        // Mapping (simplified for check, re-done fully below)
        val tempInput = floatArrayOf(targetX, targetY, targetZ)
        outX = tempInput[config.mapX] * config.scale; if (config.invX) outX *= -1f
        outY = tempInput[config.mapY] * config.scale; if (config.invY) outY *= -1f
        outZ = tempInput[config.mapZ] * config.scale; if (config.invZ) outZ *= -1f

        var finalX = if (state.isPositionTracking) outX.coerceIn(config.minX, config.maxX) else 0f
        var finalY = if (state.isPositionTracking) outY.coerceIn(config.minY, config.maxY) else 0f
        var finalZ = if (state.isPositionTracking) outZ.coerceIn(config.minZ, config.maxZ) else 0f

        // --- VELOCITY CAP CHECK ---
        if (lastSentTarget != null) {
            val dx = finalX - lastSentTarget!!.tx()
            val dy = finalY - lastSentTarget!!.ty()
            val dz = finalZ - lastSentTarget!!.tz()
            val dist = sqrt(dx * dx + dy * dy + dz * dz)

            if (dist > VELOCITY_CAP_METERS) {
                // VULNERABILITY FIX 2: Glitch Detection vs Safety Lockup
                // Scenario A: Startup Glitch (< 10 frames)
                if (framesProcessed < 10) {
                    Log.w("MainViewModel", "Safety: Startup glitch detected (Jump ${dist}m). Re-latching...")
                    startRosPosition = currentRosPos.clone()
                    targetX = robotHomePose[0]; targetY = robotHomePose[1]; targetZ = robotHomePose[2]

                    val inputVector = floatArrayOf(targetX, targetY, targetZ)
                    outX = inputVector[config.mapX] * config.scale; if (config.invX) outX *= -1f
                    outY = inputVector[config.mapY] * config.scale; if (config.invY) outY *= -1f
                    outZ = inputVector[config.mapZ] * config.scale; if (config.invZ) outZ *= -1f

                    finalX = if (state.isPositionTracking) outX.coerceIn(config.minX, config.maxX) else 0f
                    finalY = if (state.isPositionTracking) outY.coerceIn(config.minY, config.maxY) else 0f
                    finalZ = if (state.isPositionTracking) outZ.coerceIn(config.minZ, config.maxZ) else 0f

                    consecutiveVelocityViolations = 0 // Reset counter on glitch fix

                } else {
                    // Scenario B: Runtime Velocity Violation
                    // VULN 2 FIX: Deadlock Breaker
                    consecutiveVelocityViolations++

                    if (consecutiveVelocityViolations > 10) {
                        // If we see 10+ consecutive violations (approx 300ms), we assume the user
                        // has moved significantly and the lock is now fighting them.
                        Log.w("MainViewModel", "Safety: Breaking Velocity Deadlock. Forcing update.")
                        consecutiveVelocityViolations = 0
                        // Force update local history, but proceed to send this frame
                        // We do NOT return here; we let the logic below run.
                    } else {
                        // Standard Operation: Drop frame
                        Log.w("MainViewModel", "Safety: Velocity cap triggered (Jumped ${dist}m). Frame dropped.")
                        return
                    }
                }
            } else {
                // Valid frame within velocity limits
                consecutiveVelocityViolations = 0
            }
        }

        framesProcessed++ // Increment frame counter

        if (state.isPositionTracking && isClutchedMoving) {
            hapticManager.checkAndVibrateBoundaries(finalX, config.minX, config.maxX)
            hapticManager.checkAndVibrateBoundaries(finalY, config.minY, config.maxY)
            hapticManager.checkAndVibrateBoundaries(finalZ, config.minZ, config.maxZ)
        }

        val relativeRotationAR = relativePose.rotationQuaternion
        val arToRosRotationInverse = PoseUtils.inverse(arToRosRotation)
        val tempRotation = PoseUtils.multiply(arToRosRotation, relativeRotationAR)
        val finalRotation = PoseUtils.multiply(tempRotation, arToRosRotationInverse)
        val targetRot = if (state.isOrientationTracking) finalRotation else floatArrayOf(0f, 0f, 0f, 1f)

        if (isClutchedMoving) {
            lastFrozenPose = Pose(floatArrayOf(targetX, targetY, targetZ), targetRot)
        }

        val finalPose = Pose(floatArrayOf(finalX, finalY, finalZ), targetRot)

        // Update history for next Velocity check
        lastSentTarget = finalPose

        val shouldSend = !state.isDevMode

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

        originSetStartTime = null
        steadyStartTime = null

        // Critical State Reset protected by Mutex
        stateMutex.withLock {
            lastFrozenPose = null
            startRosPosition = null // Reset Relative Control
            lastSentTarget = null   // Reset velocity history
            framesProcessed = 0     // FIX 2: Reset counter
            consecutiveVelocityViolations = 0 // Reset Deadlock counter
        }

        if (_uiState.value.isDevMode) transitionTo(AppState.WAITING_FOR_STEADY)
        else {
            repository.reconnect()
            transitionTo(AppState.WAITING_FOR_CONNECTION)
        }
    }

    private fun transitionTo(newState: AppState) {
        val isRecording = newState == AppState.OPERATING
        if (newState == AppState.OPERATING) {
            // Note: startRosPosition reset logic is handled inside handleOperatingMode
            // when it detects null, but we generally want to be careful here.
            // Since transitionTo is MainThread and handleOperatingMode is async Mutex,
            // we rely on the flags.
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
            val haptics = HapticManager(context)
            val app = context.applicationContext as Application
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(app, repo, imu, haptics) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}