package com.harsh.arpose.mounted

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MountedCoreTest {
    private class Mem(override val fileName: String) : RunSink {
        val lines = ArrayList<String>()
        override val dropped = 0L
        override fun writeLine(line: String) { lines.add(line) }
        override fun flush() {}
        override fun close() = "sha"
    }

    private val sent = ArrayList<String>()
    private var elapsed = 1_000_000_000L
    private val core = MountedCore(
        RecordingController({ Mem(it) }), { sent.add(it) }, "2.0.0", "Pixel", { 1_795_000_000_000L }, { elapsed }, { "uid1" }
    )

    private fun frame(i: Int, tracking: Boolean = true) {
        elapsed += 33_000_000L
        core.onFrame(FrameSample(1000L + i * 33_000_000L, elapsed, tracking, if (tracking) "NONE" else "EXCESSIVE_MOTION",
            Pose7(0.1 * i, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1"))
    }
    private fun cmd(seq: Int, body: String) = core.onText("""{"type":"command","v":1,"seq":$seq,$body}""")
    private fun last() = JSONObject(sent.last())

    // 23: mounted mode never produces a pose target
    @Test fun neverSendsPositionKey() {
        sent.add(core.helloJson())
        frame(0)
        cmd(1, """"action":"begin_session","session_id":"U4_s01"""")
        cmd(2, """"action":"reset_origin"""")
        cmd(3, """"action":"start_recording","run_id":"U4_s01_r1","session_id":"U4_s01"""")
        for (i in 1..100) frame(i, tracking = i % 7 != 0)
        sent.add(core.heartbeatJson())
        cmd(4, """"action":"status"""")
        cmd(5, """"action":"stop_recording","run_id":"U4_s01_r1"""")
        assertTrue(sent.size >= 7)
        assertTrue(sent.none { it.contains("\"position\"") })
        assertEquals(setOf("hello", "ack", "heartbeat"), sent.map { JSONObject(it).getString("type") }.toSet())
    }

    @Test fun everyCommandGetsExactlyOneAckWithSeq() {
        frame(0)
        cmd(10, """"action":"begin_session","session_id":"U4_s01"""")
        assertEquals(1, sent.size); assertEquals(10, last().getInt("seq")); assertTrue(last().getBoolean("ok"))
        cmd(11, """"action":"fly"""")
        assertEquals(2, sent.size); assertEquals("unknown_action", last().getString("error"))
        core.onText("not json"); core.onText("""{"type":"time_sync","v":1,"id":3}""")
        assertEquals(2, sent.size)
    }

    @Test fun startAckCarriesFile() {
        frame(0)
        cmd(1, """"action":"begin_session","session_id":"U4_s01"""")
        cmd(2, """"action":"start_recording","run_id":"U4_s01_r1","session_id":"U4_s01"""")
        assertTrue(last().getString("file").startsWith("arpose_U4_s01_r1_"))
    }

    @Test fun markAckHasThreeClocks() {
        frame(0)
        cmd(1, """"action":"begin_session","session_id":"U4_s01"""")
        cmd(2, """"action":"mark","label":"park"""")
        val a = last(); assertTrue(a.getBoolean("ok")); assertTrue(a.has("t_arcore_ns") && a.has("t_elapsed_ns") && a.has("t_orin_ns"))
    }

    @Test fun heartbeatFields() {
        for (i in 0..40) frame(i)
        val h = JSONObject(core.heartbeatJson())
        assertEquals("mounted", h.getString("mode")); assertEquals("TRACKING", h.getString("tracking"))
        assertEquals(false, h.getBoolean("recording")); assertTrue(h.getDouble("fps") in 25.0..35.0)
    }

    @Test fun nanPoseDoesNotBreakAck() {
        core.onFrame(FrameSample(5, 5, true, "NONE", Pose7(Double.NaN, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1"))
        cmd(1, """"action":"begin_session","session_id":"U4_s01"""")
        cmd(2, """"action":"reset_origin"""")
        assertEquals(2, sent.size) // an ack for each, no exception
    }

    private fun calibRun(
        frames: Int,
        tracking: (Int) -> Boolean = { true },
        dx: (Int) -> Double = { 0.0 },
        q: (Int) -> DoubleArray = { doubleArrayOf(0.0, 0.0, 0.0, 1.0) }
    ): JSONObject {
        cmd(1, """"action":"calib_sample","id":"c03","duration_ms":500""")
        assertEquals(0, sent.size) // the ack comes when the window ends
        for (i in 0 until frames) {
            elapsed += 33_000_000L
            val qq = q(i)
            core.onFrame(
                FrameSample(1000L + i * 33_000_000L, elapsed, tracking(i), "NONE", Pose7(0.1 + dx(i), 0.2, 0.3, qq[0], qq[1], qq[2], qq[3]), "uid1")
            )
        }
        return last()
    }

    // 38
    @Test fun calibAverage() {
        val a = calibRun(16, tracking = { it < 10 || it >= 12 }, dx = { if (it % 2 == 0) 0.0005 else -0.0005 })
        assertTrue(a.getBoolean("ok")); assertEquals("calib_sample", a.getString("action")); assertEquals("c03", a.getString("id"))
        assertTrue(a.getInt("n") >= 10)
        assertEquals(0.1, a.getJSONArray("p").getDouble(0), 1e-4)
        assertEquals(0.5, a.getDouble("std_mm"), 0.05)
    }

    // 39
    @Test fun calibQuaternionSign() {
        val a = calibRun(16, q = { if (it % 2 == 0) doubleArrayOf(0.0, 0.0, 0.0, 1.0) else doubleArrayOf(0.0, 0.0, 0.0, -1.0) })
        val q = a.getJSONArray("q")
        assertEquals(1.0, q.getDouble(3), 1e-6); assertEquals(0.0, a.getDouble("std_deg"), 1e-6)
    }

    // 40
    @Test fun calibTooFew() {
        val a = calibRun(16, tracking = { it < 3 })
        assertEquals(3, a.getInt("n")); assertFalse(a.getBoolean("ok"))
    }

    // 41
    @Test fun calibBadDuration() {
        val p = CommandParser.parse("""{"type":"command","v":1,"seq":1,"action":"calib_sample","duration_ms":50}""") as Parsed.Err
        assertEquals("bad_duration", p.ack.toJson().getString("error"))
    }

    @Test fun calibTickFinishesWithoutFrames() {
        frame(0); cmd(1, """"action":"calib_sample","id":"c","duration_ms":100""")
        elapsed += 2_000_000_000L; core.tick()
        assertEquals("calib_sample", last().getString("action")); assertFalse(last().getBoolean("ok"))
    }

    private fun monitorMsgs() = sent.map { JSONObject(it) }.filter { it.getString("type") == "pose_monitor" }

    // 42-44
    @Test fun monitorThrottle() {
        cmd(1, """"action":"set_monitor","hz":10""")
        for (i in 0 until 30) frame(i) // 30 fps for ~1 s
        val n = monitorMsgs().size
        assertTrue("got $n", n in 9..11)
        assertTrue(sent.none { it.contains("\"position\"") })
        assertTrue(monitorMsgs().all { it.has("p") && it.has("q") && it.getInt("tracking") == 1 })
    }
    @Test fun monitorOffAndBadRate() {
        cmd(1, """"action":"set_monitor","hz":10""")
        cmd(2, """"action":"set_monitor","hz":0""")
        sent.clear(); for (i in 0 until 30) frame(i)
        assertEquals(0, monitorMsgs().size)
        cmd(3, """"action":"set_monitor","hz":50""")
        assertEquals("bad_rate", last().getString("error"))
    }

    // 45
    private fun statusCore(battery: Int = 80): MountedCore = MountedCore(
        RecordingController({ Mem(it) }), { sent.add(it) }, "2.0.0", "Pixel", { 1L }, { elapsed }, { "uid1" },
        deviceStatus = { mapOf("battery" to battery, "charging" to false, "thermal" to "LIGHT", "free_mb" to 20000L) }
    )
    private fun feedStill(c: MountedCore, seconds: Int, amp: Double) {
        for (i in 0 until seconds * 30) {
            elapsed += 33_333_333L
            c.onFrame(FrameSample(1000L + i * 33_333_333L, elapsed, true, "NONE",
                Pose7(if (i % 2 == 0) amp else -amp, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1"))
        }
    }
    @Test fun preflight() {
        val c = statusCore()
        feedStill(c, 4, 0.0012)
        c.syncEstimator.addSample(6_000_000, 100_000_000)
        val noSession = c.preflight()
        assertEquals(false, noSession["session_ok"]); assertEquals(false, noSession["ok"])
        assertEquals(1.2, noSession["still_drift_mm"] as Double, 0.05)
        c.onText("""{"type":"command","v":1,"seq":1,"action":"begin_session","session_id":"U4_s01"}""")
        val ok = c.preflight()
        assertEquals(true, ok["session_ok"]); assertEquals(true, ok["ok"]); assertEquals(true, ok["drift_ok"])
        c.onText("""{"type":"command","v":1,"seq":2,"action":"preflight"}""")
        assertEquals("preflight", last().getString("action")); assertTrue(last().getBoolean("ok"))
    }
    @Test fun preflightFailsLowBatteryAndDrift() {
        val c = statusCore(battery = 10)
        feedStill(c, 4, 0.01)
        val r = c.preflight()
        assertEquals(false, r["battery_ok"]); assertEquals(false, r["drift_ok"])
    }

    // 46
    @Test fun launchArgs() {
        val r = LaunchConfig.resolve("mounted", "ws://h:8775/arpose", false, null)
        assertTrue(r.mounted); assertEquals("ws://h:8775/arpose", r.server)
        assertEquals(LaunchConfig.DEFAULT_SERVER, LaunchConfig.resolve(null, null, true, null).server)
        assertFalse(LaunchConfig.resolve("teleop", null, true, "ws://x").mounted)
        assertTrue(LaunchConfig.resolve(null, null, true, "ws://x").mounted)
    }

    // step 6: app-initiated time sync. Orin clock = phone clock + 100 ms; one-way delay 3 ms each way.
    @Test fun timeSyncRoundTrip() {
        val c = statusCore()
        for (k in 1..3) {
            val t0 = elapsed; c.sendPing()
            val ping = JSONObject(sent.last()); assertEquals("time_sync", ping.getString("type"))
            assertEquals(t0, ping.getLong("t_phone_send_ns"))
            val oneWay = if (k == 2) 1_000_000L else 3_000_000L // the fastest exchange is the most trustworthy
            val s1 = t0 + oneWay + 100_000_000L; val s2 = s1 + 500_000L
            elapsed = t0 + 2 * oneWay + 500_000L
            c.onText("""{"type":"time_sync","v":1,"id":${ping.getLong("id")},"t_orin_recv_ns":$s1,"t_orin_send_ns":$s2}""", elapsed)
        }
        assertEquals(100_000_000L, c.syncEstimator.offsetNs)
        assertEquals(2_000_000L, c.syncEstimator.minRttNs)
        assertEquals(1_000_000L, c.syncEstimator.uncertaintyNs)
        assertEquals(2.0, JSONObject(c.heartbeatJson()).getDouble("sync_rtt_ms"), 1e-9)
    }
    @Test fun orinPingIsAnswered() {
        val c = statusCore()
        c.onText("""{"type":"time_sync","v":1,"id":9,"t_orin_send_ns":123}""", 5_000L)
        val r = last()
        assertEquals(9, r.getInt("id")); assertEquals(123L, r.getLong("t_orin_send_ns")); assertEquals(5_000L, r.getLong("t_phone_recv_ns"))
        assertTrue(r.has("t_phone_send_ns"))
    }
    @Test fun unknownPingReplyIgnored() {
        val c = statusCore()
        c.onText("""{"type":"time_sync","v":1,"id":77,"t_orin_recv_ns":1,"t_orin_send_ns":2}""", 10L)
        assertEquals(0, c.syncEstimator.samples)
    }
    @Test fun estimatorIgnoresBogusRttAndAges() {
        val t = TimeSyncEstimator(window = 3)
        t.addSample(0, 5); t.addSample(-4, 5); assertEquals(0, t.samples)
        t.addSample(1_000, 10); for (i in 1..3) t.addSample(9_000, 20) // the good sample ages out
        assertEquals(20L, t.offsetNs)
    }

    private class Files : FileOps {
        var uploaded: Triple<String, String?, String?>? = null
        override fun list(done: (List<Map<String, Any?>>?, String?) -> Unit) =
            done(listOf(mapOf<String, Any?>("name" to "arpose_a.csv", "size" to 10L, "rows" to 3L, "sha256" to "ab")), null)
        override fun upload(file: String, url: String?, runId: String?, done: (Boolean, String?) -> Unit) {
            uploaded = Triple(file, url, runId); done(true, "HTTP 200")
        }
    }
    @Test fun listAndUploadFiles() {
        val f = Files()
        val c = MountedCore(RecordingController({ Mem(it) }), { sent.add(it) }, "2", "P", { 1L }, { elapsed }, { "u" }, files = f)
        c.onText("""{"type":"command","v":1,"seq":1,"action":"list_files"}""")
        val files = last().getJSONArray("files"); assertEquals(1, files.length())
        assertEquals("arpose_a.csv", files.getJSONObject(0).getString("name")); assertEquals(3, files.getJSONObject(0).getInt("rows"))
        c.onText("""{"type":"command","v":1,"seq":2,"action":"upload_file","file":"arpose_a.csv","run_id":"r1"}""")
        assertEquals(Triple("arpose_a.csv", null, "r1"), f.uploaded)
        assertTrue(last().getBoolean("ok")); assertEquals(2, last().getInt("seq"))
        c.onText("""{"type":"command","v":1,"seq":3,"action":"upload_file","file":"../etc/passwd"}""")
        assertEquals("invalid_file", last().getString("error"))
        c.onText("""{"type":"command","v":1,"seq":4,"action":"upload_file","file":"a.csv","url":"file:///x"}""")
        assertEquals("invalid_file", last().getString("error"))
    }

    @Test fun calibIgnoresFramesBeforeCommandAndRejectsBadId() {
        // a frame older than the command's arrival must not enter the average
        core.onFrame(FrameSample(1, 500, true, "NONE", Pose7(5.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1"))
        core.onText("""{"type":"command","v":1,"seq":1,"action":"calib_sample","id":"c1","duration_ms":100}""", 1_000L)
        core.onFrame(FrameSample(2, 900, true, "NONE", Pose7(9.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1")) // queued before the command
        for (i in 0 until 6) core.onFrame(FrameSample(10L + i, 2_000L + i * 40_000_000L, true, "NONE", Pose7(0.1, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0), "uid1"))
        val a = last()
        assertEquals(0.1, a.getJSONArray("p").getDouble(0), 1e-9)
        core.onText("""{"type":"command","v":1,"seq":2,"action":"calib_sample","id":"a,b","duration_ms":100}""")
        assertEquals("invalid_label", last().getString("error"))
    }
    @Test fun staleFramesAreNotHealthy() {
        for (i in 0..40) frame(i)
        assertEquals("TRACKING", JSONObject(core.heartbeatJson()).getString("tracking"))
        elapsed += 2_000_000_000L
        val h = JSONObject(core.heartbeatJson())
        assertEquals("NONE", h.getString("tracking")); assertEquals(0.0, h.getDouble("fps"), 0.0)
    }
    @Test fun newConnectionResetsMonitorAndSync() {
        cmd(1, """"action":"set_monitor","hz":10""")
        core.syncEstimator.addSample(5_000, 1)
        core.onNewConnection()
        sent.clear(); for (i in 0 until 30) frame(i)
        assertEquals(0, monitorMsgs().size); assertEquals(0, core.syncEstimator.samples)
    }
}
