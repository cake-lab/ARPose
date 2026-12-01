package com.harsh.arpose

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MotionLogger(private val context: Context) {

    // VULNERABILITY FIX 5: Replaced unbounded Executor with bounded Channel.
    private val logChannel = Channel<String>(
        capacity = 60,
        onBufferOverflow = BufferOverflow.DROP_LATEST
    )

    // Scope for disk I/O operations
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Separate scope for UI operations (Toasts)
    private val uiScope = CoroutineScope(Dispatchers.Main)

    // PHASE 3 FIX: Mutex for Session Serialization
    private val sessionMutex = Mutex()

    private var writer: BufferedWriter? = null
    private val isRecording = AtomicBoolean(false)
    private var currentUri: Uri? = null

    // FIX: Capture the consumer job so we can join it during shutdown
    private val consumerJob = ioScope.launch {
        for (line in logChannel) {
            writeLineInternal(line)
        }
    }

    fun startSession() {
        if (isRecording.getAndSet(true)) {
            Log.w("MotionLogger", "Session start requested but already recording. Ignoring.")
            return
        }

        ioScope.launch {
            sessionMutex.withLock {
                try {
                    val filename = createFile()
                    writeLineInternal("timestamp_ns,pos_x,pos_y,pos_z,quat_x,quat_y,quat_z,quat_w\n")
                    Log.d("MotionLogger", "Recording started")
                    showToast("Recording: $filename")
                } catch (e: Exception) {
                    Log.e("MotionLogger", "Failed to start recording: ${e.message}")
                    isRecording.set(false)
                    showToast("Error starting log: ${e.message}")
                }
            }
        }
    }

    fun stopSession() {
        ioScope.launch {
            sessionMutex.withLock {
                if (!isRecording.get()) return@withLock

                var ok = true
                try {
                    writer?.flush()
                    writer?.close()
                } catch (e: IOException) {
                    ok = false
                    Log.e("MotionLogger", "Error closing file: ${e.message}")
                } finally {
                    writer = null
                    // Always mark the file "Ready" in MediaStore (removes IS_PENDING), even if the close failed
                    try { finalizeFile() } catch (e: Exception) { Log.e("MotionLogger", "finalizeFile failed: ${e.message}") }
                    isRecording.set(false)
                }
                if (ok) {
                    Log.d("MotionLogger", "Recording stopped and file closed.")
                    showToast("Trajectory Saved CSV")
                }
            }
        }
    }

    // Called when the app is destroyed
    fun close() {
        Log.i("MotionLogger", "Close called: Initiating blocking teardown.")

        // 1. Immediately stop accepting new frames
        isRecording.set(false)

        // 2. Close the channel to signal the consumer loop to drain and exit
        logChannel.close()

        // 3. BLOCKING WAIT: Ensure all pending data is written to disk
        runBlocking {
            try {
                if (consumerJob.isActive) {
                    consumerJob.join() // Wait for the channel to empty
                }
            } catch (e: Exception) {
                Log.e("MotionLogger", "Error waiting for consumer drain: ${e.message}")
            }

            // 4. Safe blocking close of the file writer
            sessionMutex.withLock {
                try {
                    writer?.flush()
                    writer?.close()
                    writer = null

                    // CRITICAL FIX: Ensure file is visible even on crash/kill
                    finalizeFile()

                    Log.i("MotionLogger", "Teardown complete. File closed.")
                } catch (e: IOException) {
                    Log.e("MotionLogger", "Error closing file during teardown: ${e.message}")
                }
            }
        }

        try {
            ioScope.cancel()
        } catch (e: Exception) {
            Log.e("MotionLogger", "Error cancelling scope: ${e.message}")
        }
    }

    fun logFrame(timestampNs: Long, pose: Pose) {
        if (!isRecording.get()) return

        val t = pose.translation
        val q = pose.rotationQuaternion

        val line = String.format(Locale.US, "%d,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
            timestampNs,
            t[0], t[1], t[2],
            q[0], q[1], q[2], q[3]
        )

        logChannel.trySend(line)
    }

    private fun createFile(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "trajectory_$timestamp.csv"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/AR Trajectories")
                put(MediaStore.MediaColumns.IS_PENDING, 1) // File is invisible to others while writing
            }

            currentUri = resolver.insert(MediaStore.Files.getContentUri("external"), contentValues)
            currentUri?.let { uri ->
                val outputStream = resolver.openOutputStream(uri)
                writer = BufferedWriter(OutputStreamWriter(outputStream))
            }
        } else {
            val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val myDir = File(docsDir, "AR Trajectories")
            if (!myDir.exists()) myDir.mkdirs()

            val file = File(myDir, fileName)
            writer = BufferedWriter(FileWriter(file))
        }
        return fileName
    }

    /**
     * CRITICAL FIX FOR ANDROID 10+ (Q):
     * We must explicitly set IS_PENDING to 0. Until we do this, the file
     * is considered "incomplete" and will be hidden from the File Manager and Gallery.
     */
    private fun finalizeFile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && currentUri != null) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(currentUri!!, values, null, null)
                currentUri = null // Reset for next session
            } catch (e: Exception) {
                Log.e("MotionLogger", "Failed to finalize file state: ${e.message}")
            }
        }
    }

    private fun writeLineInternal(line: String) {
        try {
            writer?.write(line)
        } catch (e: IOException) {
            Log.e("MotionLogger", "Write error: ${e.message}")
        }
    }

    // Helper to ensure Toasts run on the Main Thread
    private fun showToast(message: String) {
        uiScope.launch {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}