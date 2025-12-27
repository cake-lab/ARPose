package com.harsh.arpose

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class WebSocketManager(private val context: Context) {

    private val _connectionState = MutableStateFlow("Disconnected")
    val connectionState: StateFlow<String> = _connectionState.asStateFlow()

    private var webSocket: WebSocket? = null
    private val client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .connectTimeout(3000, TimeUnit.MILLISECONDS)
        .build()

    private val socketScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Packet Loss Flag (Preserved)
    @Volatile
    var isSimulatingLoss: Boolean = false

    fun start() {
        if (webSocket != null) return
        socketScope.launch { connect() }
    }

    fun stop() {
        socketScope.launch {
            try {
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
                webSocket?.close(1000, "Reconnecting")
                webSocket = null
            } catch (e: Exception) { /* Ignore */ }
            connect()
        }
    }

    fun sendMessage(message: String) {
        socketScope.launch {
            // Packet Loss Logic (Preserved)
            if (isSimulatingLoss) {
                // Drop 5% of packets
                if (Random.nextFloat() < 0.05f) {
                    Log.w("WebSocketManager", "Simulating 5% Packet Loss - Dropped Frame")
                    return@launch
                }
            }

            if (webSocket != null) {
                // FIX: Wrap send in try-catch to prevent crashes on unstable networks
                try {
                    val success = webSocket?.send(message) ?: false
                    if (!success) {
                        Log.w("WebSocketManager", "Send returned false (queue full or closing)")
                    }
                } catch (e: Exception) {
                    Log.e("WebSocketManager", "Send failed: ${e.message}")
                    // Optional: trigger reconnect or update state if critical
                }
            }
        }
    }

    private fun connect() {
        val targetUrl = determineUrl()
        _connectionState.value = "Connecting..."
        Log.d("WebSocketManager", "Attempting connection to: $targetUrl")

        val request = Request.Builder().url(targetUrl).build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _connectionState.value = "Connected"
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                _connectionState.value = "Disconnected"
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e("WebSocketManager", "Connection failed: ${t.message}")
                _connectionState.value = "Connection Failed"
            }
        })
    }

    private fun determineUrl(): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val ip = prefs.getString(AppConfig.KEY_ROBOT_IP, "192.168.1.55") ?: "192.168.1.55"
        val port = prefs.getString(AppConfig.KEY_ROBOT_PORT, "8765") ?: "8765"
        return "ws://$ip:$port"
    }
}