package com.harsh.arpose.mounted

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Writes run files to Documents/AR Trajectories (MediaStore on API 29+, plain files below, falling back to
 * the app-specific external dir when public Documents is not writable). Files are hidden (IS_PENDING=1)
 * while open; [finalizePendingFromCrash] un-hides files a killed process left behind.
 */
class MediaStoreSinkFactory(private val context: Context) : SinkFactory {

    override fun open(fileName: String): RunSink {
        val mime = if (fileName.endsWith(".csv")) "text/csv" else "text/plain"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) // keep MediaProvider from deleting an unfinished file after ~7 days
                    put(MediaStore.MediaColumns.DATE_EXPIRES, System.currentTimeMillis() / 1000 + 10L * 365 * 24 * 3600)
            }
            val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
                ?: throw java.io.IOException("MediaStore insert returned null")
            val pfd = resolver.openFileDescriptor(uri, "w") ?: throw java.io.IOException("openFileDescriptor returned null")
            val out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd)
            return FinalizingSink(StreamRunSink(fileName, out) { pfd.fileDescriptor.sync() }) {
                try {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) {
                    Log.e(TAG, "finalize failed: ${e.message}")
                }
            }
        }
        val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        var dir = File(docs, "AR Trajectories")
        if (!(dir.exists() || dir.mkdirs()) || !dir.canWrite()) {
            dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "AR Trajectories").also { it.mkdirs() }
        }
        val fos = FileOutputStream(File(dir, fileName))
        return StreamRunSink(fileName, fos) { fos.fd.sync() }
    }

    /** Call once at start: makes files from a crashed run visible again. */
    fun finalizePendingFromCrash(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return try {
            val resolver = context.contentResolver
            val base = MediaStore.Files.getContentUri("external")
            var n = 0
            val sel = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING}=1 AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("arpose_%", "$RELATIVE_PATH%")
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                resolver.query(base, arrayOf(MediaStore.MediaColumns._ID), android.os.Bundle().apply {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, sel)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }, null)
            } else {
                @Suppress("DEPRECATION")
                resolver.query(MediaStore.setIncludePending(base), arrayOf(MediaStore.MediaColumns._ID), sel, args, null)
            }
            cursor?.use { c ->
                while (c.moveToNext()) {
                    val uri: Uri = ContentUris.withAppendedId(base, c.getLong(0))
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    n++
                }
            }
            n
        } catch (e: Exception) {
            Log.e(TAG, "finalizePendingFromCrash failed: ${e.message}")
            0
        }
    }

    /** Recorded files (non-pending), newest first. */
    fun listEntries(): List<Entry> {
        val out = ArrayList<Entry>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val base = MediaStore.Files.getContentUri("external")
            context.contentResolver.query(
                base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("arpose_%", "$RELATIVE_PATH%"), "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 500) out.add(Entry(c.getString(1), c.getLong(2), ContentUris.withAppendedId(base, c.getLong(0)), null))
            }
        } else {
            val dirs = listOf(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "AR Trajectories"),
                File(context.getExternalFilesDir(null) ?: context.filesDir, "AR Trajectories")
            )
            for (d in dirs) d.listFiles()?.filter { it.name.startsWith("arpose_") }?.sortedByDescending { it.lastModified() }
                ?.forEach { out.add(Entry(it.name, it.length(), null, it)) }
        }
        return out
    }

    class Entry(val name: String, val size: Long, val uri: Uri?, val file: File?)

    fun openEntry(e: Entry): java.io.InputStream? = if (e.uri != null) context.contentResolver.openInputStream(e.uri) else e.file?.inputStream()

    companion object {
        const val RELATIVE_PATH = "Documents/AR Trajectories"
        private const val TAG = "MediaStoreSinkFactory"
    }
}

/** Runs [after] once the inner sink is closed (un-hides the MediaStore entry). */
private class FinalizingSink(private val inner: StreamRunSink, private val after: () -> Unit) : RunSink {
    override val fileName get() = inner.fileName
    override val dropped get() = inner.dropped
    override fun writeLine(line: String) = inner.writeLine(line)
    override fun flush() = inner.flush()
    override fun close(): String = try { inner.close() } finally { after() }
}
