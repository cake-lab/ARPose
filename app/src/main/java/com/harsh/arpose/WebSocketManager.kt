package com.harsh.arpose

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * Manages the WebSocket connection to the ROS2 server.
 * This class handles connecting, sending messages, and auto-reconnecting.
 */
class WebSocketManager(private val listener: StatusListener) {

    // The hard-coded address of your ROS2 WebSocket bridge
    companion object {
//        private const val SERVER_URL = "ws://130.215.173.204:8765"
          private const val SERVER_URL = "ws://192.168.1.81:8765"

    }

    // Interface to send status updates back to the MainActivity
    interface StatusListener {
        fun onStatusUpdate(status: String)
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(3, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var webSocket: WebSocket? = null
    private var isConnected = false

    // The listener that handles WebSocket events
    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            super.onOpen(webSocket, response)
            isConnected = true
            listener.onStatusUpdate("Connected")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // We don't expect messages from the server, but can handle them here if needed.
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            super.onClosing(webSocket, code, reason)
            isConnected = false
            listener.onStatusUpdate("Disconnected")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            super.onClosed(webSocket, code, reason)
            isConnected = false
            listener.onStatusUpdate("Disconnected")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            super.onFailure(webSocket, t, response)
            isConnected = false
            listener.onStatusUpdate("Disconnected")
        }
    }

    /**
     * Starts the WebSocket connection.
     */
    fun start() {
        val request = Request.Builder().url(SERVER_URL).build()
        webSocket = client.newWebSocket(request, socketListener)
    }

    /**
     * Closes the WebSocket connection.
     */
    fun stop() {
        webSocket?.close(1000, "Activity stopped")
    }

    /**
     * Sends a text message over the WebSocket.
     */
    fun sendMessage(message: String) {
        if (isConnected) {
            webSocket?.send(message)
        }
    }
}
