package com.harsh.arpose

import android.os.Bundle
import android.util.Patterns
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.Toast
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        try {
            initUi()
        } catch (e: Exception) {
            Toast.makeText(this, "Error initializing settings: ${e.message}", Toast.LENGTH_LONG).show()
            e.printStackTrace()
            finish()
        }
    }

    private fun initUi() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)

        val etIp = findViewById<EditText>(R.id.et_ip)
        val etPort = findViewById<EditText>(R.id.et_port)
        val spinRobot = findViewById<Spinner>(R.id.spinner_robot_mode)

        val etMinX = findViewById<EditText>(R.id.et_min_x)
        val etMaxX = findViewById<EditText>(R.id.et_max_x)
        val etMinY = findViewById<EditText>(R.id.et_min_y)
        val etMaxY = findViewById<EditText>(R.id.et_max_y)
        val etMinZ = findViewById<EditText>(R.id.et_min_z)
        val etMaxZ = findViewById<EditText>(R.id.et_max_z)

        // NEW: Home Pose Inputs
        val etHomeX = findViewById<EditText>(R.id.et_home_x)
        val etHomeY = findViewById<EditText>(R.id.et_home_y)
        val etHomeZ = findViewById<EditText>(R.id.et_home_z)

        // NEW: Home Orientation Inputs
        val etHomeQx = findViewById<EditText>(R.id.et_home_qx)
        val etHomeQy = findViewById<EditText>(R.id.et_home_qy)
        val etHomeQz = findViewById<EditText>(R.id.et_home_qz)
        val etHomeQw = findViewById<EditText>(R.id.et_home_qw)

        val etScale = findViewById<EditText>(R.id.et_scale)
        val spinMapX = findViewById<Spinner>(R.id.spin_map_x)
        val spinMapY = findViewById<Spinner>(R.id.spin_map_y)
        val spinMapZ = findViewById<Spinner>(R.id.spin_map_z)
        val cbInvX = findViewById<CheckBox>(R.id.cb_inv_x)
        val cbInvY = findViewById<CheckBox>(R.id.cb_inv_y)
        val cbInvZ = findViewById<CheckBox>(R.id.cb_inv_z)
        val btnSave = findViewById<Button>(R.id.btn_save)
        val cbMounted = findViewById<CheckBox>(R.id.cb_mounted)
        val etMountedServer = findViewById<EditText>(R.id.et_mounted_server)
        cbMounted.isChecked = prefs.getBoolean(com.harsh.arpose.mounted.MountedActivity.PREF_MODE, false)
        etMountedServer.setText(prefs.getString(com.harsh.arpose.mounted.MountedActivity.PREF_SERVER, com.harsh.arpose.mounted.LaunchConfig.DEFAULT_SERVER))

        val robotModes = RobotMode.values().map { it.label }
        val modeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, robotModes)
        spinRobot.adapter = modeAdapter

        val axes = arrayOf("Input X", "Input Y", "Input Z")
        val axisAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, axes)
        spinMapX.adapter = axisAdapter
        spinMapY.adapter = axisAdapter
        spinMapZ.adapter = axisAdapter

        // Robust Helpers
        fun safeGetFloat(key: String, def: Float): Float {
            return try {
                prefs.getFloat(key, def)
            } catch (e: Exception) {
                prefs.getString(key, null)?.toFloatOrNull() ?: def
            }
        }

        fun safeGetInt(key: String, def: Int): Int {
            return try {
                prefs.getInt(key, def)
            } catch (e: Exception) {
                prefs.getString(key, null)?.toIntOrNull() ?: def
            }
        }

        fun setFloatText(et: EditText, value: Float) {
            et.setText(String.format(Locale.US, "%.3f", value))
        }

        // Global Settings
        etIp.setText(prefs.getString(AppConfig.KEY_ROBOT_IP, "192.168.1.55"))
        etPort.setText(prefs.getString(AppConfig.KEY_ROBOT_PORT, "8765"))
        setFloatText(etScale, safeGetFloat(AppConfig.KEY_SCALE, 1.0f))

        spinMapX.setSelection(safeGetInt(AppConfig.KEY_MAP_X, 0))
        spinMapY.setSelection(safeGetInt(AppConfig.KEY_MAP_Y, 1))
        spinMapZ.setSelection(safeGetInt(AppConfig.KEY_MAP_Z, 2))

        cbInvX.isChecked = prefs.getBoolean(AppConfig.KEY_INV_X, false)
        cbInvY.isChecked = prefs.getBoolean(AppConfig.KEY_INV_Y, false)
        cbInvZ.isChecked = prefs.getBoolean(AppConfig.KEY_INV_Z, false)

        val savedModeName = prefs.getString(AppConfig.KEY_ROBOT_MODE, RobotMode.OMX.name)
        val modeIndex = RobotMode.values().indexOfFirst { it.name == savedModeName }
        spinRobot.setSelection(if (modeIndex != -1) modeIndex else 0)

        // Function to populate Robot-Specific Fields
        fun populateRobotFields(mode: RobotMode) {
            val config = AppConfig.getSavedRobotConfig(this@SettingsActivity, mode)

            setFloatText(etMinX, config.minX)
            setFloatText(etMaxX, config.maxX)
            setFloatText(etMinY, config.minY)
            setFloatText(etMaxY, config.maxY)
            setFloatText(etMinZ, config.minZ)
            setFloatText(etMaxZ, config.maxZ)

            setFloatText(etHomeX, config.homeX)
            setFloatText(etHomeY, config.homeY)
            setFloatText(etHomeZ, config.homeZ)

            setFloatText(etHomeQx, config.homeQx)
            setFloatText(etHomeQy, config.homeQy)
            setFloatText(etHomeQz, config.homeQz)
            setFloatText(etHomeQw, config.homeQw)
        }

        // Initial Population
        populateRobotFields(RobotMode.values().getOrElse(modeIndex) { RobotMode.OMX })

        spinRobot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (parent?.tag == "initialized") {
                    val mode = RobotMode.values()[position]
                    populateRobotFields(mode)
                }
                parent?.tag = "initialized"
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnSave.setOnClickListener {
            try {
                // Input Validation
                val ip = etIp.text.toString().trim()
                if (ip.isEmpty() || !Patterns.IP_ADDRESS.matcher(ip).matches()) {
                    etIp.error = "Invalid IP"
                    return@setOnClickListener
                }

                val portStr = etPort.text.toString().trim()
                if (portStr.toIntOrNull() == null) {
                    etPort.error = "Invalid Port"
                    return@setOnClickListener
                }

                fun getValidFloat(et: EditText): Float? {
                    val raw = et.text.toString().toFloatOrNull()
                    if (raw == null) et.error = "Invalid"
                    return raw
                }

                fun getQuaternion(et: EditText, def: Float): Float {
                    return et.text.toString().toFloatOrNull() ?: def
                }

                val scale = getValidFloat(etScale) ?: return@setOnClickListener
                val xMin = getValidFloat(etMinX) ?: return@setOnClickListener
                val xMax = getValidFloat(etMaxX) ?: return@setOnClickListener
                val yMin = getValidFloat(etMinY) ?: return@setOnClickListener
                val yMax = getValidFloat(etMaxY) ?: return@setOnClickListener
                val zMin = getValidFloat(etMinZ) ?: return@setOnClickListener
                val zMax = getValidFloat(etMaxZ) ?: return@setOnClickListener

                val hX = getValidFloat(etHomeX) ?: return@setOnClickListener
                val hY = getValidFloat(etHomeY) ?: return@setOnClickListener
                val hZ = getValidFloat(etHomeZ) ?: return@setOnClickListener

                val hQx = getQuaternion(etHomeQx, 0f)
                val hQy = getQuaternion(etHomeQy, 0f)
                val hQz = getQuaternion(etHomeQz, 0f)
                val hQw = getQuaternion(etHomeQw, 1f)

                val mountedServer = etMountedServer.text.toString().trim()
                if (mountedServer.isNotEmpty() && !mountedServer.startsWith("ws://") && !mountedServer.startsWith("wss://")) {
                    etMountedServer.error = "Must start with ws:// or wss://"
                    return@setOnClickListener
                }

                // --- SAVING ---
                val editor = prefs.edit()
                editor.putBoolean(com.harsh.arpose.mounted.MountedActivity.PREF_MODE, cbMounted.isChecked)
                if (mountedServer.isNotEmpty()) editor.putString(com.harsh.arpose.mounted.MountedActivity.PREF_SERVER, mountedServer)
                editor.putString(AppConfig.KEY_ROBOT_IP, ip)
                editor.putString(AppConfig.KEY_ROBOT_PORT, portStr)

                val selectedMode = RobotMode.values().getOrElse(spinRobot.selectedItemPosition) { RobotMode.OMX }
                editor.putString(AppConfig.KEY_ROBOT_MODE, selectedMode.name)

                // Save Limits using Robot-Specific Keys
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_X_MIN, selectedMode), xMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_X_MAX, selectedMode), xMax)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Y_MIN, selectedMode), yMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Y_MAX, selectedMode), yMax)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Z_MIN, selectedMode), zMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Z_MAX, selectedMode), zMax)

                // Save Home Pose using Robot-Specific Keys
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_X, selectedMode), hX)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_Y, selectedMode), hY)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_Z, selectedMode), hZ)

                // Save Home Orientation using Robot-Specific Keys
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_QX, selectedMode), hQx)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_QY, selectedMode), hQy)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_QZ, selectedMode), hQz)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_HOME_QW, selectedMode), hQw)

                // Save Global settings
                editor.putFloat(AppConfig.KEY_SCALE, scale)
                editor.putInt(AppConfig.KEY_MAP_X, spinMapX.selectedItemPosition)
                editor.putInt(AppConfig.KEY_MAP_Y, spinMapY.selectedItemPosition)
                editor.putInt(AppConfig.KEY_MAP_Z, spinMapZ.selectedItemPosition)
                editor.putBoolean(AppConfig.KEY_INV_X, cbInvX.isChecked)
                editor.putBoolean(AppConfig.KEY_INV_Y, cbInvY.isChecked)
                editor.putBoolean(AppConfig.KEY_INV_Z, cbInvZ.isChecked)

                if (editor.commit()) {
                    Toast.makeText(this, "Profile Saved for ${selectedMode.label}", Toast.LENGTH_SHORT).show()
                    if (cbMounted.isChecked) {
                        // MainActivity forwards to the Mounted Recorder in onCreate; CLEAR_TOP recreates it.
                        startActivity(android.content.Intent(this, MainActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    }
                    finish()
                } else {
                    Toast.makeText(this, "Failed to write settings", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Error saving: ${e.message}", Toast.LENGTH_LONG).show()
                e.printStackTrace()
            }
        }
    }
}