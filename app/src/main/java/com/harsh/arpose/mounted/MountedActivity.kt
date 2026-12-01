package com.harsh.arpose.mounted

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.SessionPausedException
import com.harsh.arpose.BackgroundRenderer
import com.harsh.arpose.MainActivity
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Mounted Recorder mode. Records raw ARCore camera poses under WebSocket command control and never sends pose
 * targets. It does not use MainViewModel, the clutch, haptics or WebSocketManager, so teleop mode is untouched.
 * Nobody touches the phone: back is ignored, touches do nothing except a 3 s long-press on the banner, which
 * switches back to teleop mode.
 */
class MountedActivity : AppCompatActivity() {

    private lateinit var gl: GLSurfaceView
    private lateinit var banner: TextView
    private var recorder: MountedRecorder? = null
    @Volatile private var session: Session? = null
    private var installRequested = false
    private var rendererSet = false
    private var resumed = false
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var cameraProblem: String? = null
    private var permissionAsked = false
    private var serverUrl = DEFAULT_SERVER
    private var activeServerUrl = "" // what the live recorder was built with
    private var stallRetries = 0
    @Volatile private var lastFrameWallMs = 0L
    @Volatile private var lastTimestamp = Long.MIN_VALUE
    @Volatile private var surfaceW = 0
    @Volatile private var surfaceH = 0

    private val bannerTick = object : Runnable {
        override fun run() {
            val b = recorder?.lastBanner
            val problem = cameraProblem
            maybeApplyServer()
            banner.text = problem ?: b?.text ?: "IDLE"
            banner.setBackgroundColor(if (problem != null || b?.alarm == true) Color.rgb(170, 0, 0) else Color.rgb(0, 90, 40))
            ui.postDelayed(this, 500)
        }
    }

    /** Unattended recovery: a dead camera or silent frame stream restarts the ARCore session. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (resumed) {
                val stalled = session != null && lastFrameWallMs != 0L && SystemClock.elapsedRealtime() - lastFrameWallMs > 6000
                if (stalled && stallRetries == 0) {
                    // cheap first: pause/resume keeps the same ARCore world (same uid)
                    stallRetries = 1
                    Log.w(TAG, "frame stream stalled: pause/resume")
                    try { session?.pause(); session?.resume() } catch (e: Exception) { cameraProblem = "ARCORE RESUME FAILED"; }
                    lastFrameWallMs = SystemClock.elapsedRealtime()
                } else if (cameraProblem != null || session == null || stalled) {
                    restartArcore()
                }
            }
            ui.postDelayed(this, 5000)
        }
    }

    private val longPress = Runnable { switchToTeleop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { /* ignored: a bumped back button must not end a recording */ }
        })

        gl = GLSurfaceView(this).apply { preserveEGLContextOnPause = true; setEGLContextClientVersion(3) }
        banner = TextView(this).apply {
            textSize = 40f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; setPadding(24, 48, 24, 48)
            setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> ui.postDelayed(longPress, 3000)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> ui.removeCallbacks(longPress)
                }
                true
            }
        }
        val root = FrameLayout(this)
        root.addView(gl, FrameLayout.LayoutParams(-1, -1))
        root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)

        applyServer(intent)
        startRecorder()
        setupRenderer() // GLSurfaceView needs a renderer before its surface exists, even if ARCore is not ready yet
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        applyServer(intent)
        maybeApplyServer()
    }

    /** A new server takes effect only when idle (no run, no open session, no queued command); retried every tick. */
    private fun maybeApplyServer() {
        val r = recorder ?: return
        if (serverUrl != activeServerUrl && r.isIdle) {
            r.shutdown()
            startRecorder()
        }
    }

    private fun applyServer(i: Intent?) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        i?.getStringExtra("server")?.let { prefs.edit().putString(PREF_SERVER, it).apply() }
        serverUrl = LaunchConfig.resolve(null, null, true, prefs.getString(PREF_SERVER, null)).server
    }

    private fun startRecorder() {
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
        val r = MountedRecorder(this, serverUrl, version)
        if (session != null) r.newArcoreSession() // frames must carry a uid from the first one
        activeServerUrl = serverUrl
        recorder = r
        r.start()
        banner.text = "IDLE  $serverUrl"
    }

    private fun switchToTeleop() {
        PreferenceManager.getDefaultSharedPreferences(this).edit().putBoolean(PREF_MODE, false).apply()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        ui.post(bannerTick)
        ui.postDelayed(watchdog, 5000)
        // Camera always; public Documents needs WRITE_EXTERNAL_STORAGE below API 29 (denied: files go to the app dir).
        val missing = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (missing.isNotEmpty() && !permissionAsked) {
            permissionAsked = true
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 0)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraProblem = "CAMERA PERMISSION DENIED"
            return
        }
        startArcore()
    }

    /** Creates the session if needed and resumes it. Safe to call repeatedly. */
    private fun startArcore() {
        if (session == null) {
            try {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true; return
                }
                val s = Session(this)
                val c = Config(s)
                c.focusMode = Config.FocusMode.FIXED
                c.planeFindingMode = Config.PlaneFindingMode.DISABLED
                c.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                s.configure(c)
                recorder?.newArcoreSession() // a new Session object = a new ARCore world
                lastTimestamp = Long.MIN_VALUE
                session = s
                setupRenderer()
            } catch (e: Exception) {
                cameraProblem = "ARCORE ERROR: ${e.javaClass.simpleName}"
                Log.e(TAG, "session creation failed", e)
                return
            }
        }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            cameraProblem = "CAMERA NOT AVAILABLE"
            closeSession() // the watchdog creates a fresh session (new uid) and retries
            return
        } catch (e: Exception) {
            cameraProblem = "ARCORE RESUME FAILED: ${e.javaClass.simpleName}"
            closeSession()
            return
        }
        cameraProblem = null
        lastFrameWallMs = SystemClock.elapsedRealtime()
        if (rendererSet) gl.onResume()
    }

    private fun closeSession() {
        if (rendererSet) gl.onPause() // stop the GL thread before the native session goes away
        val s = session
        session = null
        try { s?.close() } catch (e: Exception) { Log.w(TAG, "close failed: ${e.message}") }
    }

    private fun restartArcore() {
        Log.w(TAG, "restarting ARCore (problem=$cameraProblem)")
        closeSession()
        startArcore()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacks(bannerTick)
        ui.removeCallbacks(watchdog)
        ui.removeCallbacks(longPress)
        if (rendererSet) gl.onPause()
        try { session?.pause() } catch (e: Exception) { Log.w(TAG, "pause failed: ${e.message}") }
        recorder?.flushNow()
    }

    override fun onStop() {
        super.onStop()
        recorder?.flushNow()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        recorder?.shutdown() // closes any active run cleanly
        if (rendererSet) gl.onPause()
        val s = session
        session = null
        try { s?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun setupRenderer() {
        if (rendererSet) return
        gl.setRenderer(object : GLSurfaceView.Renderer {
            private val background = BackgroundRenderer()
            private var boundSession: Session? = null

            override fun onSurfaceCreated(g: GL10?, config: EGLConfig?) {
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                background.createOnGlThread(this@MountedActivity)
                boundSession = null // rebind the camera texture to whatever session is current
            }

            override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
                GLES20.glViewport(0, 0, w, h)
                surfaceW = w; surfaceH = h
                boundSession = null
            }

            override fun onDrawFrame(g: GL10?) {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
                val s = session ?: return
                try {
                    if (boundSession !== s) {
                        s.setCameraTextureName(background.getTextureId())
                        if (surfaceW > 0) s.setDisplayGeometry(0, surfaceW, surfaceH)
                        boundSession = s
                    }
                    val frame = s.update()
                    report(frame)
                    background.draw(frame)
                } catch (e: NotYetAvailableException) {
                    // no new frame yet
                } catch (e: SessionPausedException) {
                    // pause/resume race: skip this frame
                } catch (e: CameraNotAvailableException) {
                    cameraProblem = "CAMERA NOT AVAILABLE" // the watchdog restarts the session
                    Log.e(TAG, "camera not available", e)
                } catch (e: Exception) {
                    Log.e(TAG, "frame failed", e)
                }
            }
        })
        gl.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        rendererSet = true
    }

    private fun report(frame: Frame) {
        lastFrameWallMs = SystemClock.elapsedRealtime()
        stallRetries = 0
        cameraProblem = null
        val ts = frame.timestamp
        if (ts == lastTimestamp) return // LATEST_CAMERA_IMAGE repeats frames: only new camera images are rows
        lastTimestamp = ts
        val cam = frame.camera
        val tracking = cam.trackingState == TrackingState.TRACKING
        val p = cam.pose
        val q = p.rotationQuaternion
        val pose = if (tracking) Pose7(p.tx().toDouble(), p.ty().toDouble(), p.tz().toDouble(),
            q[0].toDouble(), q[1].toDouble(), q[2].toDouble(), q[3].toDouble()) else null
        val failure = if (tracking) "NONE" else cam.trackingFailureReason.name.let {
            if (it == "NONE") cam.trackingState.name else it
        }
        val r = recorder ?: return
        // Prefer the camera capture time on the elapsed clock: render latency (30-60 ms) would otherwise bias t_orin_ns.
        // Only valid when ARCore's frame clock is the same boot-time clock (then now - ts is a small positive delay).
        val now = SystemClock.elapsedRealtimeNanos()
        val delay = now - ts
        val tElapsed = if (delay in 0..250_000_000L) ts else now
        r.onFrame(FrameSample(ts, tElapsed, tracking, failure, pose, r.currentUid()))
    }

    companion object {
        private const val TAG = "MountedActivity"
        const val PREF_SERVER = "pref_mounted_server"
        const val PREF_MODE = "pref_mounted_mode"
        const val DEFAULT_SERVER = LaunchConfig.DEFAULT_SERVER

        /** The running instance, so MainActivity can close it when switching to teleop. */
        @Volatile var instance: MountedActivity? = null
    }
}
