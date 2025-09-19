package com.harsh.arpose // Make sure this matches your package name

import android.Manifest
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import java.util.Locale

/**
 * This is the main entry point for the app. It handles the Android Activity lifecycle,
 * user permissions, and orchestrates the ARCore session and rendering.
 */
class MainActivity : AppCompatActivity() {

    // UI elements that will display the pose data
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var tvPosition: TextView
    private lateinit var tvOrientation: TextView

    // The main ARCore session object
    private var arSession: Session? = null
    private var installRequested = false // Flag to prevent multiple install requests

    /**
     * Called when the activity is first created.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Find the views we defined in our XML layout
        glSurfaceView = findViewById(R.id.gl_surface_view)
        tvPosition = findViewById(R.id.tv_position)
        tvOrientation = findViewById(R.id.tv_orientation)

        // Configure the GLSurfaceView for ARCore's renderer
        glSurfaceView.preserveEGLContextOnPause = true
        glSurfaceView.setEGLContextClientVersion(3)
        glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0) // ARCore requires a specific EGL configuration
    }

    /**
     * Called when the activity will start interacting with the user.
     * This is where we start the camera and ARCore tracking.
     */
    override fun onResume() {
        super.onResume()

        // First, check if we have camera permission. If not, request it.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_CODE)
            return // Exit the function until permission is granted
        }

        // --- ARCore Session Management ---
        if (arSession == null) {
            try {
                // Check if ARCore is installed. If not, request installation.
                val installStatus = ArCoreApk.getInstance().requestInstall(this, !installRequested)
                if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return // Exit and wait for the user to install ARCore
                }

                // If ARCore is installed, create the session.
                arSession = Session(this)
            } catch (e: UnavailableUserDeclinedInstallationException) {
                Toast.makeText(this, "Please install ARCore to use this app", Toast.LENGTH_LONG).show()
                finish()
                return
            } catch (e: Exception) {
                Toast.makeText(this, "Failed to create AR session: $e", Toast.LENGTH_LONG).show()
                finish()
                return
            }
        }

        // Resume the ARCore session and our GLSurfaceView.
        try {
            arSession?.resume()
            // Now that the session is ready, set up our custom renderer
            setupRenderer()
        } catch (e: CameraNotAvailableException) {
            Toast.makeText(this, "Camera not available. Try restarting the app.", Toast.LENGTH_LONG).show()
            arSession = null
            return
        }
        glSurfaceView.onResume()
    }

    /**
     * Called when the activity is no longer in the foreground.
     * We must pause the session to save battery and release the camera.
     */
    override fun onPause() {
        super.onPause()
        // Ensure the session is not null before pausing
        if (arSession != null) {
            glSurfaceView.onPause()
            arSession?.pause()
        }
    }

    /**
     * Connects our ARCoreRenderer to the GLSurfaceView.
     */
    private fun setupRenderer() {
        val session = arSession ?: return // Do nothing if the session is somehow null

        // This is the callback function that our ARCoreRenderer will call on every frame.
        // It receives the translation (position) and rotation arrays.
        val onPoseUpdate: (FloatArray, FloatArray) -> Unit = { translation, rotation ->
            // We must update UI elements on the main UI thread.
            runOnUiThread {
                updatePoseUi(translation, rotation)
            }
        }

        // Create an instance of our renderer and pass it the session and our callback.
        val renderer = ARCoreRenderer(session, onPoseUpdate)
        glSurfaceView.setRenderer(renderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY // Render constantly
    }

    /**
     * Updates the TextViews with the latest pose data.
     */
    private fun updatePoseUi(translation: FloatArray, rotation: FloatArray) {
        val positionText = String.format(Locale.US, "Position (X, Y, Z): %.2f, %.2f, %.2f",
            translation[0], translation[1], translation[2])

        val orientationText = String.format(Locale.US, "Orientation (X, Y, Z, W): %.2f, %.2f, %.2f, %.2f",
            rotation[0], rotation[1], rotation[2], rotation[3])

        // Set the text on our UI elements.
        tvPosition.text = positionText
        tvOrientation.text = orientationText
    }

    /**
     * Called after the user responds to the permission request dialog.
     */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == CAMERA_PERMISSION_CODE) {
            if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) {
                // Permission was granted. onResume() will be called next, which will then start the AR session.
            } else {
                // Permission was denied. Show a message and close the app.
                Toast.makeText(this, "Camera permission is required to run this app", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    companion object {
        private const val CAMERA_PERMISSION_CODE = 0
    }
}
