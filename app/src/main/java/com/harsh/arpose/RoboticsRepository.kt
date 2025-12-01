package com.harsh.arpose

import android.content.Context
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

class RoboticsRepository(context: Context) {

    private val webSocketManager = WebSocketManager(context)
    private val motionLogger = MotionLogger(context)

    // Optimized: Single persistent background thread for data processing
    private val repoScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Performance: Reusable StringBuilder
    private val jsonBuilder = StringBuilder(512)

    // Queue for incoming frames (Capacity 60 to handle slight jitter without blocking)
    private val poseChannel = Channel<PoseData>(capacity = 60)

    private data class PoseData(
        val pose: Pose,
        val timestampNs: Long,
        val shouldSendNetwork: Boolean
    )

    val connectionState: StateFlow<String> = webSocketManager.connectionState

    init {
        // Start the single worker implementation
        repoScope.launch {
            for (data in poseChannel) {
                processPose(data)
            }
        }
    }

    fun connect() = webSocketManager.start()
    fun disconnect() = webSocketManager.stop()
    fun reconnect() = webSocketManager.reconnect()

    fun startLogging() = motionLogger.startSession()
    fun stopLogging() = motionLogger.stopSession()

    // 1. Fast Entry Point (Called from AR Thread)
    fun sendAndLogPose(pose: Pose, timestampNs: Long, shouldSendNetwork: Boolean) {
        // Non-blocking trySend. If buffer is full (rare), we drop the frame (conflation)
        // to preserve system stability and prevent lag.
        poseChannel.trySend(PoseData(pose, timestampNs, shouldSendNetwork))
    }

    // 2. Heavy Processing (Runs linearly on IO thread)
    private fun processPose(data: PoseData) {
        motionLogger.logFrame(data.timestampNs, data.pose)

        if (data.shouldSendNetwork) {
            val t = data.pose.translation
            val q = data.pose.rotationQuaternion
            val timeSec = data.timestampNs / 1_000_000_000.0

            // Zero-Allocation JSON construction
            // No synchronization needed here as this coroutine is sequential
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
            jsonBuilder.append("},\"capture_timestamp\":")
            jsonBuilder.append(String.format(Locale.US, "%.6f", timeSec))
            jsonBuilder.append("}")

            webSocketManager.sendMessage(jsonBuilder.toString())
        }
    }
}