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

class WebSocketManager(private val context: Context) {

    // Modern State Management: No more callbacks
    private val _connectionState = MutableStateFlow("Disconnected")
    val connectionState: StateFlow<String> = _connectionState.asStateFlow()

    private var webSocket: WebSocket? = null
    private val client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .connectTimeout(3000, TimeUnit.MILLISECONDS)
        .build()

    // Internal scope for socket operations to avoid blocking callers
    private val socketScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    companion object {
        const val KEY_ROBOT_IP = "robot_ip_address"
        const val DEFAULT_IP = "192.168.1.55"
        const val PORT = "8765"
    }

    fun start() {
        if (webSocket != null) return
        connect()
    }

    fun stop() {
        try {
            webSocket?.close(1000, "App closed")
            webSocket = null
            _connectionState.value = "Disconnected"
        } catch (e: Exception) {
            Log.e("WebSocketManager", "Error stopping: ${e.message}")
        }
    }

    fun reconnect() {
        stop()
        start()
    }

    fun sendMessage(message: String) {
        // Fire and forget on IO thread
        socketScope.launch {
            if (webSocket != null) {
                webSocket?.send(message)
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
        val savedIp = prefs.getString(KEY_ROBOT_IP, DEFAULT_IP) ?: DEFAULT_IP
        return "ws://$savedIp:$PORT"
    }
}