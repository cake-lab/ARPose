package com.harsh.arpose

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.google.ar.core.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    // Capacity 60 @ 30fps = ~2 seconds of buffer.
    // If disk I/O stalls longer than 2s, we drop frames instead of crashing (OOM).
    private val logChannel = Channel<String>(
        capacity = 60,
        onBufferOverflow = BufferOverflow.DROP_LATEST
    )

    // Scope for disk I/O operations
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // PHASE 3 FIX: Mutex for Session Serialization
    // Prevents "Zombie Recording" where Stop is called before Start finishes initializing.
    private val sessionMutex = Mutex()

    private var writer: BufferedWriter? = null
    private val isRecording = AtomicBoolean(false)
    private var currentUri: Uri? = null

    init {
        // Start the dedicated consumer loop immediately
        ioScope.launch {
            for (line in logChannel) {
                writeLineInternal(line)
            }
        }
    }

    fun startSession() {
        // VULN 3 FIX: Zombie Recording Race Condition
        // Set the flag IMMEDIATELY on the calling thread.
        // This ensures that if stopSession() is called milliseconds later (before the
        // coroutine below actually runs), it sees 'true' and queues the stop logic correctly.
        if (isRecording.getAndSet(true)) {
            Log.w("MotionLogger", "Session start requested but already recording. Ignoring.")
            return
        }

        ioScope.launch {
            // Acquire lock to ensure we don't interleave with a stop operation
            sessionMutex.withLock {
                try {
                    createFile()
                    // Write CSV Header
                    writeLineInternal("timestamp_ns,pos_x,pos_y,pos_z,quat_x,quat_y,quat_z,quat_w\n")
                    Log.d("MotionLogger", "Recording started")
                } catch (e: Exception) {
                    Log.e("MotionLogger", "Failed to start recording: ${e.message}")
                    // CRITICAL: Revert flag if file creation failed, otherwise we are stuck in "recording" state
                    isRecording.set(false)
                }
            }
        }
    }

    fun stopSession() {
        ioScope.launch {
            // PHASE 3 FIX: Wait for Start to release the lock.
            sessionMutex.withLock {
                // Now that we have the lock, the state is guaranteed to be consistent.
                if (!isRecording.get()) {
                    Log.w("MotionLogger", "Session stop requested but not recording. Ignoring.")
                    return@withLock
                }

                try {
                    writer?.flush()
                    writer?.close()
                    writer = null
                    // Set flag to false only after cleanup is done
                    isRecording.set(false)
                    Log.d("MotionLogger", "Recording stopped and file closed.")
                } catch (e: IOException) {
                    Log.e("MotionLogger", "Error closing file: ${e.message}")
                    // Ensure flag is reset even on error to allow retry
                    isRecording.set(false)
                }
            }
        }
    }

    // Called when the app is destroyed
    fun close() {
        // We trigger stopSession, but since we are closing, we also cancel the scope.
        stopSession()

        // VULNERABILITY FIX: Memory Leak / Zombie Coroutine
        // Explicitly cancel the scope to release the thread and resources.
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

        // Format string on the calling thread (cheap) to offload the IO thread
        val line = String.format(Locale.US, "%d,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
            timestampNs,
            t[0], t[1], t[2],
            q[0], q[1], q[2], q[3]
        )

        // Non-blocking send. If buffer is full, it drops the latest frame silently (Safety).
        logChannel.trySend(line)
    }

    private fun createFile() {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "trajectory_$timestamp.csv"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/AR Trajectories")
                put(MediaStore.MediaColumns.IS_PENDING, 1) // Mark as pending while writing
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
    }

    private fun writeLineInternal(line: String) {
        try {
            writer?.write(line)
            // We don't flush every line anymore to improve performance,
            // relying on BufferedWriter buffer.
        } catch (e: IOException) {
            Log.e("MotionLogger", "Write error: ${e.message}")
        }
    }
}