package com.harsh.arpose.mounted

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * WebSocket client to the Orin. Reconnects forever with backoff (1,2,4,8,16,30,30... s), pings every 5 s,
 * ignores callbacks from stale sockets. A connection drop never touches the recorder.
 * Callbacks run on OkHttp threads; the owner re-posts to its recorder thread.
 */
class MountedLink(
    private val url: String,
    private val onOpen: () -> Unit,
    private val onText: (String) -> Unit,
    private val onState: (Boolean) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // no 3 s read timeout: a quiet server is fine
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mounted-link").apply { isDaemon = true } }
    private val backoff = Backoff()
    private var socket: WebSocket? = null
    private var generation = 0
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var connected = false
    @Volatile private var stopped = true

    val isConnected get() = connected

    @Synchronized fun start() {
        if (!stopped) return
        stopped = false
        connectNow()
    }

    @Synchronized fun stop() {
        stopped = true
        pending?.cancel(false)
        generation++
        socket?.close(1000, "bye")
        socket = null
        setConnected(false)
    }

    fun shutdown() {
        stop()
        timer.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    fun send(text: String): Boolean = socket?.send(text) ?: false

    @Synchronized private fun connectNow() {
        if (stopped) return
        val gen = ++generation
        socket?.cancel()
        val req = try { Request.Builder().url(url).build() } catch (e: Exception) { scheduleReconnect(gen); return }
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!current(gen)) return
                backoff.reset()
                setConnected(true)
                onOpen()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (current(gen)) onText(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (current(gen)) ws.close(code, reason)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) = lost(gen)
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) = lost(gen)
        })
    }

    @Synchronized private fun current(gen: Int) = !stopped && gen == generation

    private fun lost(gen: Int) {
        synchronized(this) {
            if (!current(gen)) return
            socket = null
        }
        setConnected(false)
        scheduleReconnect(gen)
    }

    @Synchronized private fun scheduleReconnect(gen: Int) {
        if (stopped || gen != generation) return
        val delay = backoff.nextSeconds()
        pending = timer.schedule({ connectNow() }, delay, TimeUnit.SECONDS)
    }

    private fun setConnected(v: Boolean) {
        if (connected != v) { connected = v; onState(v) }
    }
}
