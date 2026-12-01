package com.harsh.arpose.mounted

import org.json.JSONObject
import java.io.OutputStream
import java.security.MessageDigest

/** Destination of one run's lines. Implementations are used from the recorder thread only. */
interface RunSink {
    val fileName: String
    val dropped: Long
    fun writeLine(line: String)
    fun flush()
    /** Flushes, finalizes the file and returns its SHA-256 (hex). */
    fun close(): String
}

fun interface SinkFactory {
    @Throws(Exception::class)
    fun open(fileName: String): RunSink
}

/** RunSink over a plain stream; hashes exactly the bytes written. */
class StreamRunSink(
    override val fileName: String,
    private val out: OutputStream,
    /** Forces data to storage (fd.sync); called on every flush so a power loss costs about one flush interval. */
    private val sync: (() -> Unit)? = null
) : RunSink {
    private val md = MessageDigest.getInstance("SHA-256")
    private val buf = java.io.BufferedOutputStream(java.security.DigestOutputStream(out, md), 8192)
    override val dropped = 0L
    override fun writeLine(line: String) { buf.write((line + "\n").toByteArray(Charsets.UTF_8)) }
    override fun flush() { buf.flush(); out.flush(); try { sync?.invoke() } catch (_: Exception) {} }
    override fun close(): String {
        buf.flush(); out.flush(); out.close()
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Time context supplied with every command. */
data class Ctx(val elapsedNs: Long, val arcoreNs: Long, val utcMs: Long, val arcoreUid: String)

/**
 * Pure state machine for sessions and runs. Not thread-safe: call from ONE thread.
 * Tracking loss, disconnects and pause/resume never touch it; only commands start/stop runs.
 */
class RecordingController(
    private val sinks: SinkFactory,
    private val offsetNs: () -> Long = { 0L },
    private val headerMeta: () -> Map<String, Any?> = { emptyMap() },
    private val jumpThresholdMm: Double = 20.0,
    private val flushEveryRows: Int = 30,
    private val flushEveryNs: Long = 1_000_000_000L
) {
    private class Run(val id: String, val sink: RunSink, val jump: JumpDetector) {
        var rows = 0L
        var lastTArcore = Long.MIN_VALUE
        var rowsSinceFlush = 0
        var lastFlushNs = Long.MIN_VALUE
        var brokenMarked = false
        var lastUid: String? = null
        var writeErrors = 0L
    }

    private class Session(val id: String, var uid: String) {
        var origin: Pose7? = null
        var epoch = 0
        var runsStarted = 0
        var broken = false
        val runs = ArrayList<Map<String, Any?>>()
        var events: RunSink? = null
    }

    private var session: Session? = null
    private var run: Run? = null
    private var lastValidWorld: Pose7? = null
    private var lastWorldForRows: Pose7? = null
    private var lastFrameTracking = false
    private var lastFrameUid: String? = null

    val sessionId get() = session?.id
    val sessionBroken get() = session?.broken == true
    val originSet get() = session?.origin != null
    val originEpoch get() = session?.epoch ?: 0
    val runId get() = run?.id
    val isRecording get() = run != null
    val rows get() = run?.rows ?: 0L
    val dropped get() = (run?.sink?.dropped ?: 0L) + (run?.writeErrors ?: 0L)
    val jumps get() = run?.jump?.jumps ?: 0
    val maxJumpMm get() = run?.jump?.maxJumpMm ?: 0.0
    val lastWorld get() = lastValidWorld

    private fun tOrin(elapsedNs: Long) = elapsedNs + offsetNs()

    fun handle(cmd: Command, ctx: Ctx): Ack = when (cmd) {
        is Command.BeginSession -> begin(cmd, ctx)
        is Command.ResetOrigin -> resetOrigin(cmd)
        is Command.Start -> start(cmd, ctx)
        is Command.Stop -> stop(cmd)
        is Command.Mark -> mark(cmd, ctx)
        is Command.EndSession -> end(cmd)
        else -> Ack.err(cmd.seq, cmd.action, "unknown_action") // handled by the caller
    }

    private fun begin(c: Command.BeginSession, ctx: Ctx): Ack {
        val s = session
        if (s != null && s.id == c.sessionId) return sessionAck(c, s)
        val r = run
        if (r != null) return Ack.err(c.seq, c.action, "run_active", mapOf("active_run_id" to r.id))
        closeSession()
        val n = Session(c.sessionId, ctx.arcoreUid)
        session = n
        return sessionAck(c, n)
    }

    private fun sessionAck(c: Command, s: Session) = Ack(
        c.seq, c.action, true, extra = mapOf(
            "session_id" to s.id, "arcore_session_uid" to s.uid,
            "origin_set" to (s.origin != null), "origin_epoch" to s.epoch
        )
    )

    private fun resetOrigin(c: Command.ResetOrigin): Ack {
        val s = session ?: return Ack.err(c.seq, c.action, "no_session")
        val r = run
        if (r != null) return Ack.err(c.seq, c.action, "run_active", mapOf("active_run_id" to r.id))
        if (s.runsStarted > 0 && !c.force) return Ack.err(c.seq, c.action, "origin_locked")
        val p = lastValidWorld
        if (p == null || !lastFrameTracking || lastFrameUid != s.uid) return Ack.err(c.seq, c.action, "no_tracking")
        if (s.runsStarted > 0) s.epoch++
        val o = p.normalized()
        s.origin = o
        return Ack(
            c.seq, c.action, true, extra = mapOf(
                "origin_epoch" to s.epoch,
                "p" to doubleArrayOf(o.px, o.py, o.pz), "q" to doubleArrayOf(o.qx, o.qy, o.qz, o.qw)
            )
        )
    }

    private fun start(c: Command.Start, ctx: Ctx): Ack {
        val s = session ?: return Ack.err(c.seq, c.action, "no_session")
        val r = run
        if (r != null) {
            return if (r.id == c.runId) Ack(c.seq, c.action, true, extra = mapOf("run_id" to r.id, "file" to r.sink.fileName))
            else Ack.err(c.seq, c.action, "busy", mapOf("run_id" to c.runId, "active_run_id" to r.id))
        }
        val inSession = c.runId == s.id || c.runId.startsWith(s.id + "_")
        if (!inSession || (c.sessionId != null && c.sessionId != s.id))
            return Ack.err(c.seq, c.action, "session_mismatch", mapOf("run_id" to c.runId))
        if (s.broken) return Ack.err(c.seq, c.action, "session_lost", mapOf("run_id" to c.runId))
        val sink = try {
            sinks.open(RunFileNamer.name(c.runId, ctx.utcMs))
        } catch (e: Exception) {
            return Ack.err(c.seq, c.action, "storage_error", mapOf("run_id" to c.runId))
        }
        try {
            val meta = JSONObject()
            for ((k, v) in headerMeta()) meta.put(k, Ack.toJsonValue(v))
            meta.put("protocol", PROTOCOL_VERSION).put("session_id", s.id).put("arcore_session_uid", s.uid)
                .put("run_id", c.runId).put("origin_epoch", s.epoch).put("origin_set", s.origin != null)
            s.origin?.let {
                meta.put("origin", Ack.toJsonValue(mapOf(
                    "p" to doubleArrayOf(it.px, it.py, it.pz), "q" to doubleArrayOf(it.qx, it.qy, it.qz, it.qw)
                )))
            }
            sink.writeLine("# $meta")
            sink.writeLine(CsvRowFormatter.HEADER)
            sink.flush()
        } catch (e: Exception) {
            try { sink.close() } catch (_: Exception) {}
            return Ack.err(c.seq, c.action, "storage_error", mapOf("run_id" to c.runId))
        }
        lastWorldForRows = lastValidWorld
        run = Run(c.runId, sink, JumpDetector(jumpThresholdMm))
        s.runsStarted++
        return Ack(c.seq, c.action, true, extra = mapOf("run_id" to c.runId, "file" to sink.fileName))
    }

    private fun stop(c: Command.Stop): Ack {
        val r = run ?: return Ack.err(c.seq, c.action, "not_recording")
        if (c.runId != null && c.runId != r.id) return Ack.err(c.seq, c.action, "run_id_mismatch", mapOf("active_run_id" to r.id))
        return finishRun(c.seq, c.action)
    }

    private fun finishRun(seq: Long, action: String): Ack {
        val r = run!!
        val sha = try {
            r.sink.close()
        } catch (e: Exception) {
            session?.runs?.add(mapOf("run_id" to r.id, "file" to r.sink.fileName, "rows" to r.rows))
            run = null
            return Ack.err(seq, action, "storage_error", mapOf("run_id" to r.id, "file" to r.sink.fileName, "rows" to r.rows))
        }
        val out = mapOf(
            "run_id" to r.id, "file" to r.sink.fileName, "rows" to r.rows, "dropped" to (r.sink.dropped + r.writeErrors),
            "jumps" to r.jump.jumps, "max_jump_mm" to Math.round(r.jump.maxJumpMm * 10) / 10.0, "sha256" to sha
        )
        session?.runs?.add(mapOf("run_id" to r.id, "file" to r.sink.fileName, "rows" to r.rows))
        run = null
        return Ack(seq, action, true, extra = out)
    }

    /** Writes an #EVENT line into the active run, or the session events file. Returns false on storage error. */
    fun writeEvent(label: String, ctx: Ctx): Boolean {
        val s = session
        val line = EventLineFormatter.format(ctx.arcoreNs, ctx.elapsedNs, tOrin(ctx.elapsedNs), label)
        return try {
            val r = run
            if (r != null) {
                r.sink.writeLine(line)
            } else if (s != null) {
                val ev = s.events ?: sinks.open(RunFileNamer.eventsName(s.id, ctx.utcMs)).also { s.events = it }
                ev.writeLine(line)
                ev.flush()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun mark(c: Command.Mark, ctx: Ctx): Ack {
        val s = session ?: return Ack.err(c.seq, c.action, "no_session")
        val line = EventLineFormatter.format(ctx.arcoreNs, ctx.elapsedNs, tOrin(ctx.elapsedNs), c.label)
        try {
            val r = run
            if (r != null) {
                r.sink.writeLine(line)
            } else {
                val ev = s.events ?: sinks.open(RunFileNamer.eventsName(s.id, ctx.utcMs)).also { s.events = it }
                ev.writeLine(line)
                ev.flush()
            }
        } catch (e: Exception) {
            return Ack.err(c.seq, c.action, "storage_error")
        }
        return Ack(
            c.seq, c.action, true, extra = mapOf(
                "label" to c.label, "t_arcore_ns" to ctx.arcoreNs, "t_elapsed_ns" to ctx.elapsedNs,
                "t_orin_ns" to tOrin(ctx.elapsedNs)
            )
        )
    }

    private fun end(c: Command.EndSession): Ack {
        val s = session ?: return Ack.err(c.seq, c.action, "no_session")
        if (c.sessionId != null && c.sessionId != s.id) return Ack.err(c.seq, c.action, "session_mismatch")
        val r = run
        if (r != null) return Ack.err(c.seq, c.action, "run_active", mapOf("active_run_id" to r.id))
        val ack = Ack(
            c.seq, c.action, true, extra = mapOf(
                "session_id" to s.id, "runs" to s.runs.toList(), "rows" to s.runs.sumOf { it["rows"] as Long }
            )
        )
        closeSession()
        return ack
    }

    private fun closeSession() {
        session?.events?.let { try { it.close() } catch (_: Exception) {} }
        session = null
    }

    /** Feed every NEW ARCore frame, including tracking-lost ones. Never throws. */
    fun onFrame(f: FrameSample) {
        lastFrameTracking = f.tracking && f.world != null
        lastFrameUid = f.arcoreSessionUid
        if (lastFrameTracking) lastValidWorld = f.world
        val s = session
        if (s != null) {
            if (s.uid.isEmpty()) s.uid = f.arcoreSessionUid // begin_session arrived before ARCore ran
            else if (f.arcoreSessionUid != s.uid) s.broken = true
        }
        val r = run ?: return
        try {
            if (s != null && s.broken && !r.brokenMarked) {
                r.brokenMarked = true
                r.sink.writeLine(EventLineFormatter.format(f.tArcoreNs, f.tElapsedNs, tOrin(f.tElapsedNs), "session_broken"))
            }
            if (r.lastUid != null && r.lastUid != f.arcoreSessionUid) r.lastTArcore = Long.MIN_VALUE // new timebase
            r.lastUid = f.arcoreSessionUid
            if (f.tArcoreNs <= r.lastTArcore) return // duplicate or out-of-order frame: not a drop
            r.lastTArcore = f.tArcoreNs
            val world = if (f.tracking && f.world != null) f.world else lastWorldForRows
            if (f.tracking && f.world != null) lastWorldForRows = f.world
            val mm = r.jump.onSample(f.tracking, f.world)
            val o = s?.origin
            val rel = if (o == null) null else world?.relativeTo(o) ?: Pose7(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN)
            r.sink.writeLine(
                CsvRowFormatter.format(
                    f.tArcoreNs, f.tElapsedNs, tOrin(f.tElapsedNs), f.tracking, f.failure,
                    world, rel, mm, r.jump.isJump(mm)
                )
            )
            r.rows++
            r.rowsSinceFlush++
            if (r.lastFlushNs == Long.MIN_VALUE) r.lastFlushNs = f.tElapsedNs
            if (r.rowsSinceFlush >= flushEveryRows || f.tElapsedNs - r.lastFlushNs >= flushEveryNs) flush(f.tElapsedNs)
        } catch (e: Exception) {
            r.writeErrors++ // disk full / revoked file: visible as "dropped", never crashes the recorder
        }
    }

    private fun flush(nowNs: Long) {
        val r = run ?: return
        try { r.sink.flush() } catch (_: Exception) {}
        r.rowsSinceFlush = 0
        r.lastFlushNs = nowNs
    }

    /** App is going away: close the active run and events file cleanly (no ack; the link is gone anyway). */
    fun closeAll(tArcoreNs: Long, tElapsedNs: Long) {
        val r = run
        if (r != null) {
            try {
                r.sink.writeLine(EventLineFormatter.format(tArcoreNs, tElapsedNs, tOrin(tElapsedNs), "app_closed"))
                r.sink.close()
            } catch (_: Exception) {}
            session?.runs?.add(mapOf("run_id" to r.id, "file" to r.sink.fileName, "rows" to r.rows))
            run = null
        }
        closeSession()
    }

    /** Flush on pause/stop; recording continues. */
    fun flushNow(nowNs: Long) = flush(nowNs)
}
