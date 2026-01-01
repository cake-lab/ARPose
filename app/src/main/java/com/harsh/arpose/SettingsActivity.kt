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

        val etScale = findViewById<EditText>(R.id.et_scale)
        val spinMapX = findViewById<Spinner>(R.id.spin_map_x)
        val spinMapY = findViewById<Spinner>(R.id.spin_map_y)
        val spinMapZ = findViewById<Spinner>(R.id.spin_map_z)
        val cbInvX = findViewById<CheckBox>(R.id.cb_inv_x)
        val cbInvY = findViewById<CheckBox>(R.id.cb_inv_y)
        val cbInvZ = findViewById<CheckBox>(R.id.cb_inv_z)
        val btnSave = findViewById<Button>(R.id.btn_save)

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

        // Load Values
        etIp.setText(prefs.getString(AppConfig.KEY_ROBOT_IP, "192.168.1.55"))
        etPort.setText(prefs.getString(AppConfig.KEY_ROBOT_PORT, "8765"))

        val savedModeName = prefs.getString(AppConfig.KEY_ROBOT_MODE, RobotMode.OMX.name)
        val modeIndex = RobotMode.values().indexOfFirst { it.name == savedModeName }
        spinRobot.setSelection(if (modeIndex != -1) modeIndex else 0)

        // Fix: Use Locale.US for formatting to ensure dots are used
        fun setFloatText(et: EditText, value: Float) {
            et.setText(String.format(Locale.US, "%.2f", value))
        }

        setFloatText(etMinX, safeGetFloat(AppConfig.KEY_LIM_X_MIN, AppConfig.DEFAULT_OMX.minX))
        setFloatText(etMaxX, safeGetFloat(AppConfig.KEY_LIM_X_MAX, AppConfig.DEFAULT_OMX.maxX))
        setFloatText(etMinY, safeGetFloat(AppConfig.KEY_LIM_Y_MIN, AppConfig.DEFAULT_OMX.minY))
        setFloatText(etMaxY, safeGetFloat(AppConfig.KEY_LIM_Y_MAX, AppConfig.DEFAULT_OMX.maxY))
        setFloatText(etMinZ, safeGetFloat(AppConfig.KEY_LIM_Z_MIN, AppConfig.DEFAULT_OMX.minZ))
        setFloatText(etMaxZ, safeGetFloat(AppConfig.KEY_LIM_Z_MAX, AppConfig.DEFAULT_OMX.maxZ))

        // NEW: Load Home Pose
        setFloatText(etHomeX, safeGetFloat(AppConfig.KEY_HOME_X, 0.0f))
        setFloatText(etHomeY, safeGetFloat(AppConfig.KEY_HOME_Y, 0.0f))
        setFloatText(etHomeZ, safeGetFloat(AppConfig.KEY_HOME_Z, 0.0f))

        setFloatText(etScale, safeGetFloat(AppConfig.KEY_SCALE, 1.0f))

        spinMapX.setSelection(safeGetInt(AppConfig.KEY_MAP_X, 0))
        spinMapY.setSelection(safeGetInt(AppConfig.KEY_MAP_Y, 1))
        spinMapZ.setSelection(safeGetInt(AppConfig.KEY_MAP_Z, 2))

        cbInvX.isChecked = prefs.getBoolean(AppConfig.KEY_INV_X, false)
        cbInvY.isChecked = prefs.getBoolean(AppConfig.KEY_INV_Y, false)
        cbInvZ.isChecked = prefs.getBoolean(AppConfig.KEY_INV_Z, false)

        spinRobot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (view != null && parent?.tag == "initialized") {
                    val mode = RobotMode.values()[position]
                    val config = AppConfig.getSavedRobotConfig(this@SettingsActivity, mode)

                    setFloatText(etMinX, config.minX)
                    setFloatText(etMaxX, config.maxX)
                    setFloatText(etMinY, config.minY)
                    setFloatText(etMaxY, config.maxY)
                    setFloatText(etMinZ, config.minZ)
                    setFloatText(etMaxZ, config.maxZ)
                }
                parent?.tag = "initialized"
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnSave.setOnClickListener {
            try {
                // VULNERABILITY FIX 9: Input Validation
                // 1. IP Validation
                val ip = etIp.text.toString().trim()
                // Patterns.IP_ADDRESS matches IPv4 and IPv6
                if (ip.isEmpty() || !Patterns.IP_ADDRESS.matcher(ip).matches()) {
                    etIp.error = "Invalid IP Address"
                    etIp.requestFocus()
                    return@setOnClickListener
                }

                // 2. Port Validation (Range 1-65535)
                val portStr = etPort.text.toString().trim()
                val port = portStr.toIntOrNull()
                if (port == null || port < 1 || port > 65535) {
                    etPort.error = "Invalid Port (1-65535)"
                    etPort.requestFocus()
                    return@setOnClickListener
                }

                // 3. Helper for Float Validation
                // FIX: Added default value for 'name' parameter to fix compilation error
                fun getValidFloat(et: EditText, min: Float = -100f, max: Float = 100f, name: String = "Value"): Float? {
                    val raw = et.text.toString().toFloatOrNull()
                    if (raw == null) {
                        et.error = "$name: Invalid Number"
                        return null
                    }
                    if (raw < min || raw > max) {
                        et.error = "$name Range: $min to $max"
                        return null
                    }
                    return raw
                }

                // 4. Scale Safety (Prevent 0 or excessive values)
                val scale = getValidFloat(etScale, 0.01f, 10.0f, "Scale")
                if (scale == null) return@setOnClickListener

                // 5. Limits Integrity (Min < Max)
                val xMin = getValidFloat(etMinX) ?: return@setOnClickListener
                val xMax = getValidFloat(etMaxX) ?: return@setOnClickListener
                if (xMin >= xMax) {
                    etMinX.error = "Min must be < Max"
                    return@setOnClickListener
                }

                val yMin = getValidFloat(etMinY) ?: return@setOnClickListener
                val yMax = getValidFloat(etMaxY) ?: return@setOnClickListener
                if (yMin >= yMax) {
                    etMinY.error = "Min must be < Max"
                    return@setOnClickListener
                }

                val zMin = getValidFloat(etMinZ) ?: return@setOnClickListener
                val zMax = getValidFloat(etMaxZ) ?: return@setOnClickListener
                if (zMin >= zMax) {
                    etMinZ.error = "Min must be < Max"
                    return@setOnClickListener
                }

                // 6. Home Pose (Just basic number check)
                val hX = getValidFloat(etHomeX) ?: return@setOnClickListener
                val hY = getValidFloat(etHomeY) ?: return@setOnClickListener
                val hZ = getValidFloat(etHomeZ) ?: return@setOnClickListener

                // --- SAVING ---
                val editor = prefs.edit()
                editor.putString(AppConfig.KEY_ROBOT_IP, ip)
                editor.putString(AppConfig.KEY_ROBOT_PORT, portStr)

                val selectedMode = RobotMode.values().getOrElse(spinRobot.selectedItemPosition) { RobotMode.OMX }
                editor.putString(AppConfig.KEY_ROBOT_MODE, selectedMode.name)

                editor.putFloat(AppConfig.KEY_LIM_X_MIN, xMin)
                editor.putFloat(AppConfig.KEY_LIM_X_MAX, xMax)
                editor.putFloat(AppConfig.KEY_LIM_Y_MIN, yMin)
                editor.putFloat(AppConfig.KEY_LIM_Y_MAX, yMax)
                editor.putFloat(AppConfig.KEY_LIM_Z_MIN, zMin)
                editor.putFloat(AppConfig.KEY_LIM_Z_MAX, zMax)

                // Save to Mode Specific config as well
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_X_MIN, selectedMode), xMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_X_MAX, selectedMode), xMax)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Y_MIN, selectedMode), yMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Y_MAX, selectedMode), yMax)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Z_MIN, selectedMode), zMin)
                editor.putFloat(AppConfig.getModeKey(AppConfig.KEY_LIM_Z_MAX, selectedMode), zMax)

                // NEW: Save Home Pose
                editor.putFloat(AppConfig.KEY_HOME_X, hX)
                editor.putFloat(AppConfig.KEY_HOME_Y, hY)
                editor.putFloat(AppConfig.KEY_HOME_Z, hZ)

                editor.putFloat(AppConfig.KEY_SCALE, scale)
                editor.putInt(AppConfig.KEY_MAP_X, spinMapX.selectedItemPosition)
                editor.putInt(AppConfig.KEY_MAP_Y, spinMapY.selectedItemPosition)
                editor.putInt(AppConfig.KEY_MAP_Z, spinMapZ.selectedItemPosition)
                editor.putBoolean(AppConfig.KEY_INV_X, cbInvX.isChecked)
                editor.putBoolean(AppConfig.KEY_INV_Y, cbInvY.isChecked)
                editor.putBoolean(AppConfig.KEY_INV_Z, cbInvZ.isChecked)

                if (editor.commit()) {
                    Toast.makeText(this, "Settings Saved", Toast.LENGTH_SHORT).show()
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