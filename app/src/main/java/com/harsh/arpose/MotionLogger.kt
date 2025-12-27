package com.harsh.arpose

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.google.ar.core.Pose
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MotionLogger(private val context: Context) {

    private var writer: BufferedWriter? = null
    private val executor = Executors.newSingleThreadExecutor()

    // FIX: Use AtomicBoolean for thread-safe state management
    private val isRecording = AtomicBoolean(false)

    private var currentUri: Uri? = null

    fun startSession() {
        executor.execute {
            try {
                // Check atomic state
                if (isRecording.get()) stopSessionInternal()

                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "trajectory_$timestamp.csv"

                // --- NEW LOGIC: Save to "Documents/AR Trajectories" ---
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // For Android 10+ (Pixel 2 and newer), use MediaStore
                    val resolver = context.contentResolver
                    val contentValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/AR Trajectories")
                    }

                    currentUri = resolver.insert(MediaStore.Files.getContentUri("external"), contentValues)
                    currentUri?.let { uri ->
                        val outputStream = resolver.openOutputStream(uri)
                        writer = BufferedWriter(OutputStreamWriter(outputStream))
                        Log.d("MotionLogger", "Created MediaStore file at: Documents/AR Trajectories/$fileName")
                    }
                } else {
                    // Fallback for older Android versions (Pre-Android 10)
                    // Saves to: /sdcard/Documents/AR Trajectories/
                    val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                    val myDir = File(docsDir, "AR Trajectories")
                    if (!myDir.exists()) myDir.mkdirs()

                    val file = File(myDir, fileName)
                    writer = BufferedWriter(FileWriter(file))
                    Log.d("MotionLogger", "Created Legacy file at: ${file.absolutePath}")
                }

                // Write CSV Header
                writer?.write("timestamp_ns,pos_x,pos_y,pos_z,quat_x,quat_y,quat_z,quat_w\n")
                // FIX: Flush header immediately to ensure file creation validity
                writer?.flush()

                isRecording.set(true)

            } catch (e: IOException) {
                Log.e("MotionLogger", "Failed to start recording: ${e.message}")
            } catch (e: Exception) {
                Log.e("MotionLogger", "General error starting recording: ${e.message}")
            }
        }
    }

    fun stopSession() {
        executor.execute {
            stopSessionInternal()
        }
    }

    private fun stopSessionInternal() {
        try {
            if (isRecording.get()) {
                writer?.flush()
                writer?.close()
                writer = null
                isRecording.set(false)
                Log.d("MotionLogger", "Stopped recording.")
            }
        } catch (e: IOException) {
            Log.e("MotionLogger", "Error closing file: ${e.message}")
        }
    }

    // Defect 3 Fix: Thread Leak
    fun close() {
        stopSession() // Use public method to queue internal stop
        executor.shutdown()
    }

    fun logFrame(timestampNs: Long, pose: Pose) {
        // Thread-safe check before queuing the task
        if (!isRecording.get()) return

        executor.execute {
            // Double check inside executor (in case stopped while in queue)
            if (!isRecording.get()) return@execute

            try {
                val t = pose.translation
                val q = pose.rotationQuaternion

                val line = String.format(Locale.US, "%d,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
                    timestampNs,
                    t[0], t[1], t[2],
                    q[0], q[1], q[2], q[3]
                )

                writer?.write(line)
                // FIX: Flush immediately to prevent data loss on crash
                writer?.flush()
            } catch (e: IOException) {
                Log.e("MotionLogger", "Error writing frame: ${e.message}")
            }
        }
    }
}