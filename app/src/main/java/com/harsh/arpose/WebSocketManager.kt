package com.harsh.arpose

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

// NEW: Data class to hold the parsed state from the robot (The "Hot Potato")
data class RemoteRobotState(
    val pose: Pose,
    val timestamp: Long,
    val gripper: Float
)

class WebSocketManager(private val context: Context) {

    private val _connectionState = MutableStateFlow("Disconnected")
    val connectionState: StateFlow<String> = _connectionState.asStateFlow()

    // LEGACY: SharedFlow for generic messages (like ACKs)
    // Preserves single-user flow by ensuring "ack":"HOME" messages still get through.
    private val _incomingMessages = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingMessages: SharedFlow<String> = _incomingMessages.asSharedFlow()

    // NEW: Dedicated Flow for Robot State Broadcasts
    // Replay = 1 ensures the most recent state is always available for "Latch" logic.
    private val _remoteRobotState = MutableSharedFlow<RemoteRobotState>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val remoteRobotState: SharedFlow<RemoteRobotState> = _remoteRobotState.asSharedFlow()

    private var webSocket: WebSocket? = null

    // VULNERABILITY FIX 6: Atomic flag to prevent race conditions during rapid connect calls
    private val isConnecting = AtomicBoolean(false)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .connectTimeout(3000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val socketScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    var isSimulatingLoss: Boolean = false

    fun start() {
        // Double check: If already connected or currently connecting, do nothing.
        if (webSocket != null || isConnecting.get()) return

        socketScope.launch { connect() }
    }

    fun stop() {
        socketScope.launch {
            try {
                // Reset flags
                isConnecting.set(false)

                webSocket?.close(1000, "App closed")
                webSocket = null
                _connectionState.value = "Disconnected"
            } catch (e: Exception) {
                Log.e("WebSocketManager", "Error stopping: ${e.message}")
            }
        }
    }

    fun reconnect() {
        socketScope.launch {
            try {
                isConnecting.set(false) // Force reset connecting state
                webSocket?.close(1000, "Reconnecting")
                webSocket = null
            } catch (e: Exception) { /* Ignore */ }

            connect()
        }
    }

    // FIX: Phantom Command - Return Boolean status (True = Sent, False = Failed/Dropped)
    fun sendMessage(message: String): Boolean {
        // Packet Loss Logic
        if (isSimulatingLoss) {
            if (Random.nextFloat() < 0.05f) {
                Log.w("WebSocketManager", "Simulating 5% Packet Loss - Dropped Frame")
                return false
            }
        }

        val ws = webSocket
        if (ws != null) {
            try {
                val success = ws.send(message)
                if (!success) {
                    Log.w("WebSocketManager", "Send returned false (queue full or closing)")
                }
                return success
            } catch (e: Exception) {
                Log.e("WebSocketManager", "Send failed: ${e.message}")

                // VULNERABILITY FIX 7: Immediate State Update on Write Failure.
                // Don't wait for heartbeat timeout; inform UI immediately.
                if (_connectionState.value == "Connected") {
                    _connectionState.value = "Connection Failed"
                }
                return false
            }
        }
        return false
    }

    private fun connect() {
        // VULNERABILITY FIX 6: Guard against double-entry
        if (!isConnecting.compareAndSet(false, true)) {
            Log.d("WebSocketManager", "Connection already in progress, skipping.")
            return
        }

        try {
            val targetUrl = determineUrl()
            _connectionState.value = "Connecting..."
            Log.d("WebSocketManager", "Attempting connection to: $targetUrl")

            val request = Request.Builder().url(targetUrl).build()

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isConnecting.set(false) // Connection complete
                    _connectionState.value = "Connected"
                }

                // NEW: Handle parsing and routing of incoming messages
                override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            // Robust Parsing: Attempt to parse as JSON first
                            // If it fails or isn't "robot_state", fallback to generic message.
                            val json = JSONObject(text)

                            if (json.optString("type") == "robot_state") {
                                // 1. Extract Fields
                                val timestamp = json.optLong("timestamp", System.currentTimeMillis())
                                val gripper = json.optDouble("gripper", 0.0).toFloat()

                                val posJson = json.optJSONObject("position")
                                val rotJson = json.optJSONObject("orientation")

                                if (posJson != null && rotJson != null) {
                                    val tx = posJson.optDouble("x", 0.0).toFloat()
                                    val ty = posJson.optDouble("y", 0.0).toFloat()
                                    val tz = posJson.optDouble("z", 0.0).toFloat()

                                    val qx = rotJson.optDouble("x", 0.0).toFloat()
                                    val qy = rotJson.optDouble("y", 0.0).toFloat()
                                    val qz = rotJson.optDouble("z", 0.0).toFloat()
                                    val qw = rotJson.optDouble("w", 1.0).toFloat()

                                    // 2. Construct Pose
                                    val pose = Pose(
                                        floatArrayOf(tx, ty, tz),
                                        floatArrayOf(qx, qy, qz, qw)
                                    )

                                    // 3. Emit to Hot Potato Flow
                                    _remoteRobotState.tryEmit(RemoteRobotState(pose, timestamp, gripper))
                                }
                            } else {
                                // Not a robot state (e.g., "ack": "HOME") - Pass to legacy flow
                                _incomingMessages.tryEmit(text)
                            }

                        } catch (e: Exception) {
                            // If JSON parsing fails, it might be a raw string message or malformed.
                            // Pass it to legacy flow to be safe (Baseline Preservation).
                            _incomingMessages.tryEmit(text)
                        }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    isConnecting.set(false)
                    _remoteRobotState.resetReplayCache()
                    _connectionState.value = "Disconnected"
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isConnecting.set(false)
                    Log.e("WebSocketManager", "Connection failed: ${t.message}")
                    _remoteRobotState.resetReplayCache()
                    _connectionState.value = "Connection Failed"
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isConnecting.set(false)
                    _connectionState.value = "Disconnected"
                }
            })
        } catch (e: Exception) {
            isConnecting.set(false)
            _connectionState.value = "Connection Failed"
            Log.e("WebSocketManager", "Setup failed: ${e.message}")
        }
    }

    private fun determineUrl(): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val ip = prefs.getString(AppConfig.KEY_ROBOT_IP, "192.168.1.55") ?: "192.168.1.55"
        val port = prefs.getString(AppConfig.KEY_ROBOT_PORT, "8765") ?: "8765"
        return "ws://$ip:$port"
    }
}