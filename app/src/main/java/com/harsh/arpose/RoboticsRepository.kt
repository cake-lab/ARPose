package com.harsh.arpose

import android.content.Context
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

class RoboticsRepository(context: Context) {

    private val webSocketManager = WebSocketManager(context)
    private val motionLogger = MotionLogger(context)

    // Scope for background processing (channel consumer)
    private val repoScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // VULNERABILITY FIX 4: Removed shared class-level StringBuilder to prevent potential threading issues.
    // private val jsonBuilder = StringBuilder(512)

    private val poseChannel = Channel<PoseData>(Channel.CONFLATED)

    private data class PoseData(
        val pose: Pose,
        val timestampNs: Long,
        val shouldSendNetwork: Boolean,
        val gripper: Float
    )

    val connectionState: StateFlow<String> = webSocketManager.connectionState

    // NEW: Expose incoming messages for "Phantom Stop" confirmation logic
    val incomingMessages: SharedFlow<String> = webSocketManager.incomingMessages

    init {
        repoScope.launch {
            for (data in poseChannel) {
                processPose(data)
            }
        }
    }

    fun setPacketLossSimulation(enabled: Boolean) {
        webSocketManager.isSimulatingLoss = enabled
    }

    fun connect() = webSocketManager.start()
    fun disconnect() = webSocketManager.stop()
    fun reconnect() = webSocketManager.reconnect()

    fun startLogging() = motionLogger.startSession()
    fun stopLogging() = motionLogger.stopSession()

    fun cleanup() {
        try {
            webSocketManager.stop()
            motionLogger.close()
            repoScope.cancel()
        } catch (e: Exception) {
            android.util.Log.e("RoboticsRepo", "Error during cleanup: ${e.message}")
        }
    }

    // FIX: Phantom Command - Return Boolean status from direct send, or void for async loop
    // Note: sendAndLogPose puts data into a channel for async processing.
    // It cannot return the network result synchronously for high-frequency data.
    // However, for single-shot commands (like Home), we might want a direct path or just log.
    // Given the requirement "sendHomeCommand" needs feedback, we add a synchronous method for critical commands.

    fun sendAndLogPose(pose: Pose, timestampNs: Long, shouldSendNetwork: Boolean, gripper: Float = 0.0f) {
        if (repoScope.isActive) {
            poseChannel.trySend(PoseData(pose, timestampNs, shouldSendNetwork, gripper))
        }
    }

    // NEW: Synchronous send for critical commands (like Home) to ensure "Success" UI is real
    fun sendPoseSynchronous(pose: Pose, timestampNs: Long, gripper: Float = 0.0f): Boolean {
        val t = pose.translation
        val q = pose.rotationQuaternion
        val timeSec = timestampNs / 1_000_000_000.0

        // Build JSON locally to avoid threading issues (Fix 4 applied here as well)
        val json = StringBuilder(512)
        json.append("{\"position\":{\"x\":")
        json.append(safeFormat(t[0])) // VULNERABILITY FIX 3: Use safeFormat
        json.append(",\"y\":")
        json.append(safeFormat(t[1]))
        json.append(",\"z\":")
        json.append(safeFormat(t[2]))
        json.append(",\"qx\":")
        json.append(safeFormat(q[0]))
        json.append(",\"qy\":")
        json.append(safeFormat(q[1]))
        json.append(",\"qz\":")
        json.append(safeFormat(q[2]))
        json.append(",\"qw\":")
        json.append(safeFormat(q[3]))
        json.append("},\"gripper\":")
        json.append(safeFormat(gripper))
        json.append(",\"capture_timestamp\":")
        json.append(String.format(Locale.US, "%.6f", timeSec))
        json.append("}")

        // Send immediately and return result
        val success = webSocketManager.sendMessage(json.toString())

        // Also log it asynchronously
        motionLogger.logFrame(timestampNs, pose)

        return success
    }

    private fun processPose(data: PoseData) {
        motionLogger.logFrame(data.timestampNs, data.pose)

        if (data.shouldSendNetwork) {
            val t = data.pose.translation
            val q = data.pose.rotationQuaternion
            val timeSec = data.timestampNs / 1_000_000_000.0

            // VULNERABILITY FIX 4: Use local StringBuilder (Thread Confinement)
            val jsonBuilder = StringBuilder(512)

            jsonBuilder.append("{\"position\":{\"x\":")
            jsonBuilder.append(safeFormat(t[0])) // VULNERABILITY FIX 3: Poison JSON Prevention
            jsonBuilder.append(",\"y\":")
            jsonBuilder.append(safeFormat(t[1]))
            jsonBuilder.append(",\"z\":")
            jsonBuilder.append(safeFormat(t[2]))
            jsonBuilder.append(",\"qx\":")
            jsonBuilder.append(safeFormat(q[0]))
            jsonBuilder.append(",\"qy\":")
            jsonBuilder.append(safeFormat(q[1]))
            jsonBuilder.append(",\"qz\":")
            jsonBuilder.append(safeFormat(q[2]))
            jsonBuilder.append(",\"qw\":")
            jsonBuilder.append(safeFormat(q[3]))
            jsonBuilder.append("},\"gripper\":")
            jsonBuilder.append(safeFormat(data.gripper))
            jsonBuilder.append(",\"capture_timestamp\":")
            jsonBuilder.append(String.format(Locale.US, "%.6f", timeSec))
            jsonBuilder.append("}")

            webSocketManager.sendMessage(jsonBuilder.toString())
        }
    }

    /**
     * VULNERABILITY FIX 3 (Helper):
     * Prevents NaN or Infinity from crashing the downstream ROS JSON parser.
     * Returns "0.0000" if the value is invalid.
     */
    private fun safeFormat(value: Float): String {
        return if (value.isNaN() || value.isInfinite()) {
            "0.0000"
        } else {
            String.format(Locale.US, "%.4f", value)
        }
    }

    private val CoroutineScope.isActive: Boolean
        get() = this.coroutineContext[kotlinx.coroutines.Job]?.isActive ?: true
}