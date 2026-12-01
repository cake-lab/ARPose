package com.harsh.arpose.mounted

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class RecordingCoreTest {
    class MemSink(override val fileName: String) : RunSink {
        val lines = ArrayList<String>()
        var closed = false
        override val dropped = 0L
        override fun writeLine(line: String) { lines.add(line) }
        override fun flush() {}
        override fun close(): String { closed = true; return "x" }
    }

    class Factory : SinkFactory {
        val sinks = ArrayList<MemSink>()
        override fun open(fileName: String) = MemSink(fileName).also { sinks.add(it) }
    }

    private val ctx = Ctx(elapsedNs = 2000, arcoreNs = 1000, utcMs = 1_795_000_000_123L, arcoreUid = "uid1")
    private fun newCtl(f: Factory = Factory(), offset: Long = 0L) = RecordingController(f, { offset })
    private fun cmd(json: String) = (CommandParser.parse(json) as Parsed.Cmd).command
    private fun frame(t: Long, tracking: Boolean = true, x: Double = 0.0, uid: String = "uid1") =
        FrameSample(t, t * 10, tracking, if (tracking) "NONE" else "INSUFFICIENT_LIGHT",
            if (tracking) Pose7(x, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0) else null, uid)

    private fun RecordingController.openSession(id: String = "U4_s01") {
        onFrame(frame(1)) // gives a valid world pose for reset_origin
        assertTrue(handle(Command.BeginSession(1, id), ctx).ok)
    }
    private fun start(seq: Long, run: String, sid: String? = "U4_s01") =
        Command.Start(seq, run, sid)

    // 1
    @Test fun parseStart() {
        val c = cmd("""{"type":"command","v":1,"seq":7,"action":"start_recording","run_id":"U4_s01_r03","session_id":"U4_s01"}""")
        assertEquals(Command.Start(7, "U4_s01_r03", "U4_s01"), c)
    }

    private fun err(json: String): JSONObject = (CommandParser.parse(json) as Parsed.Err).ack.toJson()

    // 2-5
    @Test fun unknownAction() {
        val a = err("""{"type":"command","v":1,"seq":7,"action":"fly"}""")
        assertEquals("unknown_action", a.getString("error")); assertFalse(a.getBoolean("ok")); assertEquals(7, a.getInt("seq"))
    }
    @Test fun badRunId() = assertEquals("invalid_run_id",
        err("""{"type":"command","v":1,"seq":7,"action":"start_recording","run_id":"U4/../x"}""").getString("error"))
    @Test fun missingRunId() = assertEquals("missing_run_id",
        err("""{"type":"command","v":1,"seq":7,"action":"start_recording"}""").getString("error"))
    @Test fun badVersion() = assertEquals("bad_version",
        err("""{"type":"command","v":2,"seq":7,"action":"status"}""").getString("error"))

    // 6
    @Test fun idempotentStart() {
        val f = Factory(); val c = newCtl(f); c.openSession()
        val a = c.handle(start(1, "U4_s01_r03"), ctx); val b = c.handle(start(2, "U4_s01_r03"), ctx)
        assertTrue(a.ok); assertTrue(b.ok); assertEquals(a.extra["file"], b.extra["file"]); assertEquals(1, f.sinks.size)
    }
    // 7
    @Test fun busy() {
        val c = newCtl(); c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        val b = c.handle(start(2, "U4_s01_r04"), ctx)
        assertEquals("busy", b.error); assertEquals("U4_s01_r03", b.extra["active_run_id"])
    }
    // 8, 9
    @Test fun stopMismatchAndIdle() {
        val c = newCtl(); c.openSession()
        assertEquals("not_recording", c.handle(Command.Stop(1, null), ctx).error)
        c.handle(start(2, "U4_s01_r03"), ctx)
        assertEquals("run_id_mismatch", c.handle(Command.Stop(3, "U4_s01_r04"), ctx).error)
        assertTrue(c.isRecording)
    }
    // 10
    @Test fun trackingLossDoesNotStop() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        for (t in 10L..14) c.onFrame(frame(t))
        for (t in 15L..17) c.onFrame(frame(t, tracking = false))
        for (t in 18L..22) c.onFrame(frame(t))
        assertEquals(1, f.sinks.size); assertEquals(13L, c.rows)
        val rows = f.sinks[0].lines.filter { !it.startsWith("#") && !it.startsWith("t_arcore") }
        assertEquals(13, rows.size)
        assertTrue(rows.slice(5..7).all { it.split(",")[3] == "0" })
        assertTrue(rows[0].split(",")[3] == "1")
    }
    // 11, 12 (the controller is independent of sockets and lifecycle by construction)
    @Test fun lifecycleDoesNotAffectRun() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        c.onFrame(frame(10)); c.flushNow(0); c.onFrame(frame(11))
        assertEquals(2L, c.rows); assertEquals(1, f.sinks.size); assertFalse(f.sinks[0].closed)
    }
    // 13
    @Test fun duplicateFrames() {
        val c = newCtl(); c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        c.onFrame(frame(10)); c.onFrame(frame(10)); c.onFrame(frame(10)); c.onFrame(frame(11))
        assertEquals(2L, c.rows); assertEquals(0L, c.dropped)
    }
    // 14
    @Test fun rowFormat() {
        val p = Pose7(0.1, 0.2, 0.3, 0.0, 0.0, 0.0, 1.0)
        assertEquals(
            "1000,2000,3000,1,NONE,0.100000,0.200000,0.300000,0.000000,0.000000,0.000000,1.000000," +
                "0.100000,0.200000,0.300000,0.000000,0.000000,0.000000,1.000000,,0",
            CsvRowFormatter.format(1000, 2000, 3000, true, "NONE", p, p.relativeTo(Pose7.IDENTITY), null, false)
        )
    }
    // 15
    @Test fun relativePose() {
        val o = Pose7(1.0, 0.0, 0.0, 0.0, 0.0, 0.707107, 0.707107)
        val w = Pose7(1.0, 1.0, 0.0, 0.0, 0.0, 0.707107, 0.707107)
        val r = w.relativeTo(o)
        assertEquals(1.0, r.px, 1e-6); assertEquals(0.0, r.py, 1e-6); assertEquals(0.0, r.pz, 1e-6)
        assertEquals(0.0, r.qx, 1e-6); assertEquals(0.0, r.qy, 1e-6); assertEquals(0.0, r.qz, 1e-6); assertEquals(1.0, r.qw, 1e-6)
    }
    // 16
    @Test fun quaternionNormalized() {
        val s = CsvRowFormatter.format(1, 2, 3, true, "NONE", Pose7(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 2.0), null, null, false)
        assertTrue(s, s.contains("0.000000,0.000000,0.000000,1.000000"))
    }
    // 17, 18
    @Test fun timeSync() {
        val t = TimeSyncEstimator()
        t.addSample(12_000_000, 105_000_000); t.addSample(4_000_000, 100_000_000); t.addSample(30_000_000, 140_000_000)
        assertEquals(100_000_000L, t.offsetNs); assertEquals(2_000_000L, t.uncertaintyNs)
    }
    @Test fun tOrin() {
        val f = Factory(); val c = newCtl(f, offset = 100_000_000L); c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        c.onFrame(FrameSample(1, 5_000_000_000L, true, "NONE", Pose7.IDENTITY, "uid1"))
        assertEquals("5100000000", f.sinks[0].lines.last().split(",")[2])
    }
    // 19
    @Test fun fileName() = assertEquals("arpose_U4_s01_r03_20261201T162000123Z.csv",
        RunFileNamer.name("U4_s01_r03", java.time.LocalDateTime.of(2026, 12, 1, 16, 20, 0, 123_000_000)
            .toInstant(java.time.ZoneOffset.UTC).toEpochMilli()))
    // 20
    @Test fun backoff() {
        val b = Backoff()
        assertEquals(listOf(1L, 2, 4, 8, 16, 30, 30, 30), List(8) { b.nextSeconds() })
        b.reset(); assertEquals(1L, b.nextSeconds())
    }
    // 21, 22
    @Test fun flushAndSha() {
        val file = File.createTempFile("arpose", ".csv")
        val factory = SinkFactory { StreamRunSink(it, java.io.FileOutputStream(file)) }
        val c = RecordingController(factory, flushEveryRows = 100)
        c.openSession(); c.handle(start(1, "U4_s01_r03"), ctx)
        for (t in 1L..250) c.onFrame(frame(t + 100))
        val before = file.readLines().filter { !it.startsWith("#") && !it.startsWith("t_arcore") }.size
        assertTrue("rows on disk before stop: $before", before >= 200)
        val ack = c.handle(Command.Stop(2, "U4_s01_r03"), ctx)
        assertEquals(250L, ack.extra["rows"])
        assertEquals(250, file.readLines().filter { !it.startsWith("#") && !it.startsWith("t_arcore") }.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(sha, ack.extra["sha256"]); file.delete()
    }

    // 25-32 session rules (step 3 wiring comes later; the controller already enforces them)
    @Test fun sessionRules() {
        val c = newCtl()
        assertEquals("no_session", c.handle(start(1, "U4_s01_h1_p1_r1"), ctx).error)
        c.openSession()
        assertEquals("session_mismatch", c.handle(start(2, "U5_s01_h1_p1_r1", null), ctx).error)
        assertTrue(c.handle(Command.ResetOrigin(3), ctx).ok)
        assertTrue(c.handle(start(4, "U4_s01_h1_p1_r1"), ctx).ok)
        assertEquals("run_active", c.handle(Command.ResetOrigin(5), ctx).error)
        assertEquals("run_active", c.handle(Command.EndSession(6, "U4_s01"), ctx).error)
        c.handle(Command.Stop(7, null), ctx)
        assertEquals("origin_locked", c.handle(Command.ResetOrigin(8), ctx).error)
        val forced = c.handle(Command.ResetOrigin(9, force = true), ctx)
        assertTrue(forced.ok); assertEquals(1, forced.extra["origin_epoch"])
    }
    @Test fun sessionBroken() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(start(1, "U4_s01_r1"), ctx)
        c.onFrame(frame(10)); c.onFrame(frame(11, uid = "uid2")); c.onFrame(frame(12, uid = "uid2"))
        assertTrue(c.sessionBroken)
        assertEquals(1, f.sinks[0].lines.count { it.startsWith("#EVENT") && it.endsWith("session_broken") })
        c.handle(Command.Stop(2, null), ctx)
        assertEquals("session_lost", c.handle(start(3, "U4_s01_r2"), ctx).error)
    }
    // 33, 34
    @Test fun mark() {
        val f = Factory(); val c = newCtl(f, offset = 100_000_000L); c.openSession(); c.handle(start(1, "U4_s01_r1"), ctx)
        val a = c.handle(Command.Mark(2, "trace_start"), ctx)
        assertEquals("#EVENT,1000,2000,100002000,trace_start", f.sinks[0].lines.last())
        assertEquals(100002000L, a.extra["t_orin_ns"])
        assertEquals("invalid_label", err("""{"type":"command","v":1,"seq":1,"action":"mark","label":"a b"}""").getString("error"))
    }
    // 35 jump flag
    @Test fun jumpFlag() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(start(1, "U4_s01_r1"), ctx)
        c.onFrame(frame(10, x = 0.0)); c.onFrame(frame(11, x = 0.005)); c.onFrame(frame(12, x = 0.040))
        val rows = f.sinks[0].lines.filter { !it.startsWith("#") && !it.startsWith("t_arcore") }.map { it.split(",") }
        assertEquals(listOf("", "5.0", "35.0"), rows.map { it[19] }); assertEquals(listOf("0", "0", "1"), rows.map { it[20] })
        val ack = c.handle(Command.Stop(2, null), ctx)
        assertEquals(1, ack.extra["jumps"]); assertEquals(35.0, ack.extra["max_jump_mm"] as Double, 0.05)
    }

    // 25
    @Test fun beginSessionAck() {
        val c = newCtl(); c.onFrame(frame(1))
        val a = c.handle(Command.BeginSession(1, "U4_s01"), ctx)
        assertTrue(a.ok); assertEquals(false, a.extra["origin_set"]); assertEquals("U4_s01", c.sessionId)
    }
    // 30
    @Test fun sameWorldAcrossRuns() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(Command.ResetOrigin(2), ctx)
        for (r in 1..2) {
            c.handle(start(10L + r, "U4_s01_r$r"), ctx)
            for (t in 1L..10) c.onFrame(frame(100L * r + t))
            c.handle(Command.Stop(20L + r, null), ctx)
        }
        fun hdr(i: Int) = JSONObject(f.sinks[i].lines[0].removePrefix("# "))
        val a = hdr(0); val b = hdr(1)
        for (k in listOf("session_id", "arcore_session_uid", "origin_epoch")) assertEquals(a.get(k), b.get(k))
        assertEquals(a.get("origin").toString(), b.get("origin").toString()); assertEquals(0, a.getInt("origin_epoch"))
        assertEquals(10L, c.handle(Command.EndSession(30, "U4_s01"), ctx).extra["rows"].let { (it as Long) / 2 })
    }
    // empty uid at begin_session adopts the first ARCore uid instead of breaking the session
    @Test fun emptyUidAdoptsFirstFrame() {
        val c = newCtl(); c.onFrame(frame(1))
        c.handle(Command.BeginSession(1, "U4_s01"), Ctx(2000, 1000, 1_795_000_000_123L, ""))
        c.onFrame(frame(2, uid = "uidX"))
        assertFalse(c.sessionBroken)
    }
    @Test fun closeAllFinalizesRun() {
        val f = Factory(); val c = newCtl(f); c.openSession(); c.handle(start(1, "U4_s01_r1"), ctx)
        c.onFrame(frame(10)); c.closeAll(0, 5)
        assertTrue(f.sinks[0].closed); assertTrue(f.sinks[0].lines.last().endsWith("app_closed")); assertFalse(c.isRecording)
    }
}
