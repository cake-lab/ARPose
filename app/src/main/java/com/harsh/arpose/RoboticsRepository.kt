package com.harsh.arpose

import android.content.Context
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

class RoboticsRepository(context: Context) {

    private val webSocketManager = WebSocketManager(context)
    private val motionLogger = MotionLogger(context)

    // Scope for background processing (channel consumer)
    private val repoScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val jsonBuilder = StringBuilder(512)

    private val poseChannel = Channel<PoseData>(Channel.CONFLATED)

    private data class PoseData(
        val pose: Pose,
        val timestampNs: Long,
        val shouldSendNetwork: Boolean,
        val gripper: Float
    )

    val connectionState: StateFlow<String> = webSocketManager.connectionState

    init {
        repoScope.launch {
            for (data in poseChannel) {
                processPose(data)
            }
        }
    }

    // NEW: Bridge to Manager
    fun setPacketLossSimulation(enabled: Boolean) {
        webSocketManager.isSimulatingLoss = enabled
    }

    fun connect() = webSocketManager.start()
    fun disconnect() = webSocketManager.stop()
    fun reconnect() = webSocketManager.reconnect()

    fun startLogging() = motionLogger.startSession()
    fun stopLogging() = motionLogger.stopSession()

    // Defect 2 Fix: Missing Cleanup
    fun cleanup() {
        try {
            // 1. Stop Network
            webSocketManager.stop()

            // 2. Stop Disk I/O (Flushes data) & Close Executor
            motionLogger.close()

            // 3. Cancel the scope to stop processing the channel
            repoScope.cancel()
        } catch (e: Exception) {
            // Log but don't crash on cleanup
            android.util.Log.e("RoboticsRepo", "Error during cleanup: ${e.message}")
        }
    }

    fun sendAndLogPose(pose: Pose, timestampNs: Long, shouldSendNetwork: Boolean, gripper: Float = 0.0f) {
        // Only send if scope is active
        if (repoScope.isActive) {
            poseChannel.trySend(PoseData(pose, timestampNs, shouldSendNetwork, gripper))
        }
    }

    private fun processPose(data: PoseData) {
        motionLogger.logFrame(data.timestampNs, data.pose)

        if (data.shouldSendNetwork) {
            val t = data.pose.translation
            val q = data.pose.rotationQuaternion
            val timeSec = data.timestampNs / 1_000_000_000.0

            jsonBuilder.setLength(0)
            jsonBuilder.append("{\"position\":{\"x\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", t[0]))
            jsonBuilder.append(",\"y\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", t[1]))
            jsonBuilder.append(",\"z\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", t[2]))
            jsonBuilder.append(",\"qx\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", q[0]))
            jsonBuilder.append(",\"qy\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", q[1]))
            jsonBuilder.append(",\"qz\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", q[2]))
            jsonBuilder.append(",\"qw\":")
            jsonBuilder.append(String.format(Locale.US, "%.4f", q[3]))
            jsonBuilder.append("},\"gripper\":")
            jsonBuilder.append(String.format(Locale.US, "%.2f", data.gripper))
            jsonBuilder.append(",\"capture_timestamp\":")
            jsonBuilder.append(String.format(Locale.US, "%.6f", timeSec))
            jsonBuilder.append("}")

            webSocketManager.sendMessage(jsonBuilder.toString())
        }
    }

    // Helper to check scope status without exposing the whole scope
    private val CoroutineScope.isActive: Boolean
        get() = this.coroutineContext[kotlinx.coroutines.Job]?.isActive ?: true
}