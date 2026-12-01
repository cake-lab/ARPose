package com.harsh.arpose.mounted

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Android wrapper: ONE recorder thread runs commands, frames, flushes and heartbeats, so the controller needs no
 * locks and a slow disk never blocks the GL thread. Frames are queued (bounded); overflow is counted in
 * [queueDrops] and reported in the heartbeat instead of being lost silently.
 */
class MountedRecorder(context: Context, serverUrl: String, appVersion: String) {
    private val sinks = MediaStoreSinkFactory(context.applicationContext)
    private val sync = TimeSyncEstimator()
    private val fileOps = AndroidFileOps(sinks, serverUrl)
    private val controller = RecordingController(
        sinks, { sync.offsetNs },
        {
            mapOf(
                "app_version" to appVersion, "device" to "${Build.MANUFACTURER} ${Build.MODEL}", "android" to Build.VERSION.RELEASE,
                "sdk" to Build.VERSION.SDK_INT, "sync_offset_ns" to sync.offsetNs, "sync_rtt_ms" to (if (sync.samples == 0) null else sync.minRttNs / 1e6),
                "sync_samples" to sync.samples, "sync_uncertainty_ms" to (if (sync.samples == 0) null else sync.uncertaintyNs / 1e6)
            )
        }
    )

    @Volatile private var uid: String = "" // set by newArcoreSession(); empty until ARCore runs
    private val queue = LinkedBlockingQueue<Runnable>(2000)
    private val exec = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, queue) { r -> Thread(r, "mounted-recorder") }
    private val heartbeatExec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mounted-heartbeat").apply { isDaemon = true } }
    private val pendingFrames = AtomicInteger(0)
    private val pendingCommands = AtomicInteger(0)
    @Volatile private var recordingFlag = false
    @Volatile private var sessionFlag = false
    val queueDrops = AtomicLong(0)

    private lateinit var link: MountedLink
    private val core = MountedCore(
        controller, { link.send(it) }, appVersion, "${Build.MANUFACTURER} ${Build.MODEL}",
        { System.currentTimeMillis() }, { SystemClock.elapsedRealtimeNanos() }, { uid }, sync,
        { deviceStatus() + mapOf("queue_drops" to queueDrops.get()) },
        fileOps
    )

    @Volatile var lastBanner: Banner = Banner("IDLE", false)
        private set

    data class Banner(val text: String, val alarm: Boolean)

    init {
        link = MountedLink(
            serverUrl,
            onOpen = { post { core.onNewConnection(); link.send(core.helloJson()); syncRound() } },
            onText = { t ->
                val recv = SystemClock.elapsedRealtimeNanos() // stamp on arrival, before any queueing
                val isCommand = t.contains("\"command\"")
                if (isCommand) pendingCommands.incrementAndGet()
                val queued = post { try { core.onText(t, recv); recordingFlag = controller.isRecording; sessionFlag = controller.sessionId != null } finally { if (isCommand) pendingCommands.decrementAndGet() } }
                if (!queued && isCommand) pendingCommands.decrementAndGet()
            },
            onState = { _ -> }
        )
    }

    val connected get() = link.isConnected

    fun start() {
        post { sinks.finalizePendingFromCrash() }
        link.start()
        heartbeatExec.scheduleAtFixedRate({
            if (++beat % 10 == 0 && link.isConnected) syncRound()
            post {
                core.tick()
                if (link.isConnected) link.send(core.heartbeatJson())
                lastBanner = computeBanner()
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    /** Called whenever the ARCore Session object is (re)created. */
    fun newArcoreSession() { uid = java.util.UUID.randomUUID().toString() }

    /** Called from the GL thread for every new frame. Cheap: it only queues. */
    fun onFrame(f: FrameSample) {
        if (pendingFrames.incrementAndGet() > 1500) { pendingFrames.decrementAndGet(); queueDrops.incrementAndGet(); return }
        try {
            exec.execute {
                try { core.onFrame(f) } catch (e: Exception) { Log.e(TAG, "frame failed", e) } finally { pendingFrames.decrementAndGet() }
            }
        } catch (e: Exception) {
            pendingFrames.decrementAndGet(); queueDrops.incrementAndGet()
        }
    }

    fun currentUid() = uid

    /** Flush (not stop) on pause so a crash after resume loses nothing. */
    fun flushNow() = post { controller.flushNow(SystemClock.elapsedRealtimeNanos()) }

    fun shutdown() {
        heartbeatExec.shutdownNow()
        link.shutdown()
        fileOps.shutdown()
        post { controller.closeAll(0L, SystemClock.elapsedRealtimeNanos()) }
        exec.shutdown() // queued tasks (including the close above) still run
    }

    /** Safe from any thread: true while a run is open or a command that may open one is still queued. */
    val isRecording get() = recordingFlag || pendingCommands.get() > 0

    /** True when swapping the recorder would lose nothing: no run, no open session, no command in flight. */
    val isIdle get() = !isRecording && !sessionFlag

    private fun post(r: () -> Unit): Boolean {
        return try {
            exec.execute { try { r() } catch (e: Exception) { Log.e(TAG, "recorder task failed", e) } }
            true
        } catch (e: Exception) {
            Log.w(TAG, "recorder rejected task: ${e.message}")
            false
        }
    }

    private val appContext = context.applicationContext
    private var beat = 0

    /** 8 ping/pong exchanges, 100 ms apart; the estimator keeps the minimum-RTT offset. */
    private fun syncRound() {
        for (i in 0 until 8) heartbeatExec.schedule({ post { if (link.isConnected) core.sendPing() } }, i * 100L, TimeUnit.MILLISECONDS)
    }

    private fun deviceStatus(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        try {
            val b = appContext.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                val level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                m["battery"] = if (level >= 0) Math.round(level * 100f / scale) else null
                val st = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
                m["charging"] = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {}
        try {
            val names = listOf("NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            m["thermal"] = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) names.getOrElse(pm.currentThermalStatus) { "UNKNOWN" } else "NONE"
        } catch (_: Exception) {}
        try {
            val st = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path)
            m["free_mb"] = st.availableBytes / (1024 * 1024)
        } catch (_: Exception) {}
        return m
    }

    private fun computeBanner(): Banner {
        val h = core.heartbeatFields()
        val conn = link.isConnected
        return when {
            h["session_broken"] == true -> Banner("SESSION BROKEN", true)
            h["recording"] == true && h["tracking"] != "TRACKING" -> Banner("REC ${h["run_id"]}  TRACKING LOST", true)
            h["recording"] == true -> Banner("REC ${h["run_id"]}  rows ${h["rows"]}  jumps ${h["jumps"]}" + if (conn) "" else "  DISCONNECTED", !conn)
            h["session_id"] != null -> Banner("SESSION ${h["session_id"]}" + if (conn) "" else "  DISCONNECTED", !conn)
            !conn -> Banner("DISCONNECTED", true)
            else -> Banner("IDLE", false)
        }
    }

    companion object { private const val TAG = "MountedRecorder" }
}
