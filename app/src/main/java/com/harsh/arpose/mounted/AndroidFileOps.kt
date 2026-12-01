package com.harsh.arpose.mounted

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** list_files / upload_file on top of the MediaStore sink factory. */
class AndroidFileOps(
    private val store: MediaStoreSinkFactory,
    private val serverWsUrl: String
) : FileOps {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mounted-upload").apply { isDaemon = true } }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    private fun summarize(e: MediaStoreSinkFactory.Entry): Map<String, Any?> {
        val stream: InputStream = store.openEntry(e) ?: return mapOf("name" to e.name, "size" to e.size)
        val md = MessageDigest.getInstance("SHA-256")
        var rows = 0L
        stream.use { s ->
            val buf = ByteArray(8192)
            var lineStart = true
            var isData = false
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                for (i in 0 until n) {
                    val b = buf[i].toInt()
                    if (lineStart) { isData = b != '#'.code; lineStart = false }
                    if (b == 10) { if (isData) rows++; lineStart = true }
                }
            }
        }
        if (e.name.endsWith(".csv") && rows > 0) rows-- // the column header line is not a data row
        return mapOf("name" to e.name, "size" to e.size, "rows" to rows, "sha256" to md.digest().joinToString("") { "%02x".format(it) })
    }

    override fun list(done: (List<Map<String, Any?>>?, String?) -> Unit) {
        worker.execute {
            try { done(store.listEntries().map { summarize(it) }, null) } catch (e: Exception) { done(null, e.message) }
        }
    }

    fun shutdown() {
        worker.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun defaultUrl(): String {
        val u = java.net.URI(serverWsUrl.replace("ws://", "http://").replace("wss://", "https://"))
        val port = if (u.port >= 0) ":${u.port}" else "" // no explicit port: the scheme default
        return "${u.scheme}://${u.host}$port/arpose_upload"
    }

    override fun upload(file: String, url: String?, runId: String?, done: (Boolean, String?) -> Unit) {
        val serverHost = try { java.net.URI(serverWsUrl.replace("ws://", "http://").replace("wss://", "https://")).host } catch (e: Exception) { null }
        val targetHost = try { url?.let { java.net.URI(it).host } } catch (e: Exception) { null }
        if (url != null && (serverHost == null || targetHost != serverHost)) {
            done(false, "upload host must equal the server host") // the recorder only talks to its own Orin
            return
        }
        worker.execute {
            try {
                val e = store.listEntries().firstOrNull { it.name == file } ?: run { done(false, "file not found"); return@execute }
                val sum = summarize(e)
                val bytes = store.openEntry(e)!!.use { it.readBytes() }
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("run_id", runId ?: "")
                    .addFormDataPart("sha256", sum["sha256"] as? String ?: "")
                    .addFormDataPart("file", e.name, bytes.toRequestBody("text/csv".toMediaType()))
                    .build()
                http.newCall(Request.Builder().url(url ?: defaultUrl()).post(body).build()).execute().use { r ->
                    done(r.isSuccessful, "HTTP ${r.code}")
                }
            } catch (ex: Exception) {
                done(false, ex.message)
            }
        }
    }
}
