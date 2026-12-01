package com.harsh.arpose.mounted

import org.json.JSONObject

/**
 * Protocol layer of the Mounted recorder, free of Android classes. Not thread-safe: the Android
 * wrapper (MountedRecorder) calls every method from one recorder thread.
 *
 * It only ever sends hello / ack / heartbeat (and later pose_monitor / time_sync) messages. It has no
 * way to produce a pose target, so a mounted phone can never move a robot.
 */
class MountedCore(
    private val controller: RecordingController,
    private val send: (String) -> Unit,
    private val appVersion: String,
    private val device: String,
    private val nowUtcMs: () -> Long,
    private val nowElapsedNs: () -> Long,
    private val currentUid: () -> String,
    private val sync: TimeSyncEstimator = TimeSyncEstimator(),
    /** Battery, thermal, storage: filled in by the Android wrapper. */
    private val deviceStatus: () -> Map<String, Any?> = { emptyMap() },
    private val files: FileOps? = null
) {
    private val pings = HashMap<Long, Long>() // id -> t_phone_send_ns
    private var nextPingId = 1L
    private class Calib(val seq: Long, val id: String, val startNs: Long, val endNs: Long, val avg: PoseAverager = PoseAverager())
    private var recvNs = 0L // arrival time of the command being handled

    private val monitor = MonitorThrottle()
    private val monitorJump = JumpDetector()
    private val still = StillWindow()
    private var calib: Calib? = null
    private var lastFrame: FrameSample? = null
    private var lastFrameElapsedNs = 0L
    private val frameTimes = ArrayDeque<Long>()

    val syncEstimator get() = sync

    private companion object {
        val NO_ACK = Ack(null, null, true)
    }

    fun helloJson(): String = JSONObject()
        .put("type", "hello").put("v", PROTOCOL_VERSION).put("app", "ARPose")
        .put("app_version", appVersion).put("device", device).put("mode", "mounted").toString()

    fun onFrame(f: FrameSample) {
        lastFrame = f
        lastFrameElapsedNs = f.tElapsedNs
        frameTimes.addLast(f.tElapsedNs)
        while (frameTimes.isNotEmpty() && f.tElapsedNs - frameTimes.first() > 1_000_000_000L) frameTimes.removeFirst()
        controller.onFrame(f)
        still.add(f.tElapsedNs, f.tracking, f.world)
        val mm = monitorJump.onSample(f.tracking, f.world)
        if (monitor.shouldEmit(f.tElapsedNs)) send(monitorJson(f, monitorJump.isJump(mm)))
        calib?.let { c ->
            if (f.tElapsedNs >= c.startNs) c.avg.add(f.tracking, f.world) // never average frames from before the command
            if (f.tElapsedNs >= c.endNs) finishCalib(c)
        }
    }

    /** Called about once a second: finishes a calibration window even if frames stopped arriving. */
    fun tick() {
        val c = calib ?: return
        if (nowElapsedNs() >= c.endNs + 500_000_000L) finishCalib(c)
    }

    private fun finishCalib(c: Calib) {
        calib = null
        val r = c.avg.result()
        controller.writeEvent("calib:" + c.id.ifEmpty { "x" }, ctx())
        fun r2(v: Double): Double? = if (v.isNaN()) null else Math.round(v * 100) / 100.0
        val ack = Ack(
            c.seq, "calib_sample", true, extra = mapOf(
                "id" to c.id, "n" to r.n, "p" to r.p, "q" to r.q,
                "std_mm" to r2(r.stdMm), "std_deg" to r2(r.stdDeg), "ok" to r.ok
            )
        )
        send(ack.toJson().toString())
    }

    private fun ctx(): Ctx {
        val now = nowElapsedNs()
        val last = lastFrame
        val arcore = if (last == null) 0L else last.tArcoreNs + (now - lastFrameElapsedNs)
        return Ctx(now, arcore, nowUtcMs(), currentUid())
    }

    /** Sends one time-sync ping; the reply carries t_orin_recv_ns and t_orin_send_ns. */
    fun sendPing() {
        val id = nextPingId++
        val t0 = nowElapsedNs()
        pings[id] = t0
        if (pings.size > 64) pings.remove(pings.keys.minOrNull())
        send(JSONObject().put("type", "time_sync").put("v", PROTOCOL_VERSION).put("id", id).put("t_phone_send_ns", t0).toString())
    }

    private fun onTimeSync(o: JSONObject, recvNs: Long) {
        val id = o.optLong("id", -1)
        if (o.has("t_orin_recv_ns") && o.has("t_orin_send_ns")) {
            // reply to our ping: classic NTP four-timestamp estimate (all phone times on the elapsed clock)
            val t0 = pings.remove(id) ?: return
            val s1 = o.optLong("t_orin_recv_ns"); val s2 = o.optLong("t_orin_send_ns")
            val rtt = (recvNs - t0) - (s2 - s1)
            val offset = ((s1 - t0) + (s2 - recvNs)) / 2
            sync.addSample(rtt, offset)
        } else if (o.has("t_orin_send_ns")) {
            // the Orin is pinging us: answer with our receive/send times
            send(JSONObject().put("type", "time_sync").put("v", PROTOCOL_VERSION).put("id", id)
                .put("t_orin_send_ns", o.optLong("t_orin_send_ns"))
                .put("t_phone_recv_ns", recvNs).put("t_phone_send_ns", nowElapsedNs()).toString())
        }
    }

    /** A new Orin connection must not inherit the previous one's monitor stream or time-sync state. */
    fun onNewConnection() {
        monitor.setRate(0)
        sync.reset()
        pings.clear()
    }

    fun onText(text: String, recvNs: Long = nowElapsedNs()) {
        this.recvNs = recvNs
        when (val p = CommandParser.parse(text)) {
            is Parsed.Err -> send(p.ack.toJson().toString())
            is Parsed.Cmd -> dispatch(p.command).let { if (it !== NO_ACK) send(it.toJson().toString()) }
            is Parsed.TimeSync -> onTimeSync(p.json, recvNs)
            Parsed.Ignored -> Unit
        }
    }

    private fun dispatch(c: Command): Ack = when (c) {
        is Command.Status -> Ack(c.seq, c.action, true, extra = heartbeatFields())
        is Command.BeginSession, is Command.ResetOrigin, is Command.Start, is Command.Stop,
        is Command.Mark, is Command.EndSession -> controller.handle(c, ctx())
        is Command.CalibSample -> startCalib(c)
        is Command.SetMonitor -> {
            monitor.setRate(c.hz)
            Ack(c.seq, c.action, true, extra = mapOf("hz" to c.hz))
        }
        is Command.Preflight -> Ack(c.seq, c.action, true, extra = preflight())
        is Command.ListFiles -> {
            val f = files
            if (f == null) Ack.err(c.seq, c.action, "storage_error")
            else {
                // hashing many files must not block frames, heartbeats or time sync: done on the file worker
                f.list { list, err ->
                    val ack = if (list != null) Ack(c.seq, c.action, true, extra = mapOf("files" to list))
                    else Ack.err(c.seq, c.action, "storage_error", mapOf("detail" to err))
                    send(ack.toJson().toString())
                }
                NO_ACK
            }
        }
        is Command.UploadFile -> {
            val f = files
            if (f == null) Ack.err(c.seq, c.action, "storage_error")
            else { f.upload(c.file, c.url, c.runId) { ok, msg -> send(Ack(c.seq, c.action, ok, if (ok) null else "storage_error", mapOf("file" to c.file, "detail" to msg)).toJson().toString()) }; NO_ACK }
        }
        else -> Ack.err(c.seq, c.action, "unknown_action") // preflight/monitor/list_files: later steps
    }

    /** Returns NO_ACK on success: the real ack is sent when the window ends. */
    private fun startCalib(c: Command.CalibSample): Ack {
        if (calib != null) return Ack.err(c.seq, c.action, "busy")
        val start = if (recvNs != 0L) recvNs else nowElapsedNs()
        calib = Calib(c.seq, c.id, start, start + c.durationMs * 1_000_000L)
        return NO_ACK
    }

    private fun monitorJson(f: FrameSample, jump: Boolean): String {
        val o = JSONObject().put("type", "pose_monitor").put("v", PROTOCOL_VERSION)
            .put("t_arcore_ns", f.tArcoreNs).put("t_orin_ns", f.tElapsedNs + sync.offsetNs)
            .put("tracking", if (f.tracking) 1 else 0).put("jump", if (jump) 1 else 0)
        f.world?.normalized()?.let {
            o.put("p", Ack.toJsonValue(doubleArrayOf(it.px, it.py, it.pz)))
            o.put("q", Ack.toJsonValue(doubleArrayOf(it.qx, it.qy, it.qz, it.qw)))
        }
        return o.toString()
    }

    private fun frameStale(): Boolean = lastFrame == null || nowElapsedNs() - lastFrameElapsedNs > 500_000_000L

    fun preflight(): Map<String, Any?> {
        val h = heartbeatFields()
        val stale = frameStale()
        return Preflight.evaluate(
            still.trackingOk() && !stale, (h["fps"] as Double), h["battery"] as? Int, h["charging"] as? Boolean,
            h["thermal"] as? String, (h["free_mb"] as? Number)?.toLong(),
            h["sync_rtt_ms"] as? Double, controller.sessionId, controller.sessionBroken, if (stale) null else still.driftMm()
        )
    }

    fun heartbeatFields(): Map<String, Any?> {
        val f = lastFrame
        val stale = frameStale()
        val fps = if (stale || frameTimes.size < 2) 0.0 else
            Math.round((frameTimes.size - 1) * 1e10 / (frameTimes.last() - frameTimes.first()).coerceAtLeast(1)) / 10.0
        val m = LinkedHashMap<String, Any?>()
        m["mode"] = "mounted"
        m["session_id"] = controller.sessionId
        m["session_broken"] = controller.sessionBroken
        m["recording"] = controller.isRecording
        m["run_id"] = controller.runId
        m["rows"] = controller.rows
        m["dropped"] = controller.dropped
        m["jumps"] = controller.jumps
        m["fps"] = fps
        m["tracking"] = if (f == null || stale) "NONE" else if (f.tracking) "TRACKING" else "LOST"
        m["failure"] = if (stale) "NO_FRAMES" else f?.failure ?: "NONE"
        m["origin_set"] = controller.originSet
        m["sync_offset_ns"] = sync.offsetNs
        m["sync_rtt_ms"] = if (sync.samples == 0) null else sync.minRttNs / 1e6
        m["app_version"] = appVersion
        m.putAll(deviceStatus())
        return m
    }

    fun heartbeatJson(): String {
        val o = JSONObject().put("type", "heartbeat").put("v", PROTOCOL_VERSION)
        for ((k, v) in heartbeatFields()) o.put(k, Ack.toJsonValue(v))
        return o.toString()
    }
}
