package com.harsh.arpose.mounted

import org.json.JSONArray
import org.json.JSONObject

const val PROTOCOL_VERSION = 1

sealed class Command {
    abstract val seq: Long
    abstract val action: String

    data class Status(override val seq: Long) : Command() { override val action = "status" }
    data class BeginSession(override val seq: Long, val sessionId: String) : Command() { override val action = "begin_session" }
    data class ResetOrigin(override val seq: Long, val force: Boolean = false, val gravityAligned: Boolean = false) : Command() { override val action = "reset_origin" }
    data class CalibSample(override val seq: Long, val id: String, val durationMs: Int) : Command() { override val action = "calib_sample" }
    data class Start(override val seq: Long, val runId: String, val sessionId: String?, val tOrinNs: Long? = null) : Command() { override val action = "start_recording" }
    data class Stop(override val seq: Long, val runId: String?, val tOrinNs: Long? = null) : Command() { override val action = "stop_recording" }
    data class Mark(override val seq: Long, val label: String) : Command() { override val action = "mark" }
    data class EndSession(override val seq: Long, val sessionId: String?) : Command() { override val action = "end_session" }
    data class ListFiles(override val seq: Long) : Command() { override val action = "list_files" }
    data class UploadFile(override val seq: Long, val file: String, val url: String?, val runId: String?) : Command() { override val action = "upload_file" }
    data class Preflight(override val seq: Long) : Command() { override val action = "preflight" }
    data class SetMonitor(override val seq: Long, val hz: Int) : Command() { override val action = "set_monitor" }
}

data class Ack(
    val seq: Long?,
    val action: String?,
    val ok: Boolean,
    val error: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("type", "ack"); o.put("v", PROTOCOL_VERSION)
        if (seq != null) o.put("seq", seq)
        if (action != null) o.put("action", action)
        o.put("ok", ok)
        if (error != null) o.put("error", error)
        for ((k, v) in extra) o.put(k, toJsonValue(v))
        return o
    }

    companion object {
        fun toJsonValue(v: Any?): Any? = when (v) {
            null -> JSONObject.NULL
            is Double -> if (v.isNaN() || v.isInfinite()) JSONObject.NULL else v
            is DoubleArray -> JSONArray().also { a -> v.forEach { a.put(if (it.isNaN() || it.isInfinite()) JSONObject.NULL else it) } }
            is List<*> -> JSONArray().also { a -> v.forEach { a.put(toJsonValue(it)) } }
            is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJsonValue(x)) } }
            else -> v
        }
        fun err(seq: Long?, action: String?, error: String, extra: Map<String, Any?> = emptyMap()) =
            Ack(seq, action, false, error, extra)
    }
}

sealed class Parsed {
    data class Cmd(val command: Command) : Parsed()
    data class Err(val ack: Ack) : Parsed()
    data class TimeSync(val json: JSONObject) : Parsed()
    object Ignored : Parsed()
}

object CommandParser {
    private val RUN_ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val LABEL = Regex("[A-Za-z0-9_.:-]{1,64}")

    private val FILE = Regex("[A-Za-z0-9_.-]{1,160}")
    fun validRunId(s: String) = RUN_ID.matches(s)
    fun validLabel(s: String) = LABEL.matches(s)

    fun parse(text: String): Parsed {
        val o = try { JSONObject(text) } catch (e: Exception) { return Parsed.Ignored }
        when (o.optString("type")) {
            "time_sync" -> return Parsed.TimeSync(o)
            "command" -> {}
            else -> return Parsed.Ignored
        }
        val seq = if (o.has("seq")) o.optLong("seq") else null
        val action = o.optString("action", "")
        fun err(e: String, extra: Map<String, Any?> = emptyMap()) = Parsed.Err(Ack.err(seq, action.ifEmpty { null }, e, extra))
        if (o.optInt("v", PROTOCOL_VERSION) != PROTOCOL_VERSION) return err("bad_version")
        val s = seq ?: 0L
        fun str(k: String): String? = if (o.has(k) && !o.isNull(k)) o.optString(k) else null
        fun orin(): Long? = if (o.has("t_orin_ns") && !o.isNull("t_orin_ns")) o.optLong("t_orin_ns") else null

        return when (action) {
            "status" -> Parsed.Cmd(Command.Status(s))
            "list_files" -> Parsed.Cmd(Command.ListFiles(s))
            "preflight" -> Parsed.Cmd(Command.Preflight(s))
            "upload_file" -> {
                val f = str("file") ?: return err("invalid_file")
                val u = str("url")
                if (!FILE.matches(f) || f.contains("..") || (u != null && !u.startsWith("http://") && !u.startsWith("https://"))) err("invalid_file")
                else Parsed.Cmd(Command.UploadFile(s, f, u, str("run_id")))
            }
            "begin_session" -> {
                val id = str("session_id") ?: return err("invalid_run_id")
                if (!validRunId(id)) err("invalid_run_id") else Parsed.Cmd(Command.BeginSession(s, id))
            }
            "end_session" -> {
                val id = str("session_id")
                if (id != null && !validRunId(id)) err("invalid_run_id") else Parsed.Cmd(Command.EndSession(s, id))
            }
            "reset_origin" -> Parsed.Cmd(Command.ResetOrigin(s, o.optBoolean("force", false), o.optBoolean("gravity_aligned", false)))
            "start_recording" -> {
                val id = str("run_id") ?: return err("missing_run_id")
                val sid = str("session_id")
                if (!validRunId(id) || (sid != null && !validRunId(sid))) err("invalid_run_id")
                else Parsed.Cmd(Command.Start(s, id, sid, orin()))
            }
            "stop_recording" -> {
                val id = str("run_id")
                if (id != null && !validRunId(id)) err("invalid_run_id") else Parsed.Cmd(Command.Stop(s, id, orin()))
            }
            "mark" -> {
                val l = str("label") ?: return err("invalid_label")
                if (!validLabel(l)) err("invalid_label") else Parsed.Cmd(Command.Mark(s, l))
            }
            "calib_sample" -> {
                val d = if (o.has("duration_ms")) o.optInt("duration_ms", -1) else 500
                val cid = str("id") ?: ""
                if (d < 100 || d > 5000) err("bad_duration")
                else if (cid.isNotEmpty() && !validLabel(cid)) err("invalid_label")
                else Parsed.Cmd(Command.CalibSample(s, cid, d))
            }
            "set_monitor" -> {
                val hz = o.optInt("hz", -1)
                if (hz != 0 && hz != 10 && hz != 30) err("bad_rate") else Parsed.Cmd(Command.SetMonitor(s, hz))
            }
            else -> err("unknown_action")
        }
    }
}
