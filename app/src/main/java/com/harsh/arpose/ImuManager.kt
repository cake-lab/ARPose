package com.harsh.arpose

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

class ImuManager(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Threshold: 0.3f allows strictly steady hands but filters breathing/micro-tremors
    private val MOVEMENT_THRESHOLD = 0.3f

    private var lastX = 0f
    private var lastY = 0f
    private var lastZ = 0f
    private var isInitialized = false

    private var currentAcceleration = 0f

    fun start() {
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        isInitialized = false // Reset state on stop
    }

    fun isSteady(): Boolean {
        // Must be initialized AND low movement
        return isInitialized && currentAcceleration < MOVEMENT_THRESHOLD
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event?.let {
            val x = it.values[0]
            val y = it.values[1]
            val z = it.values[2]

            if (!isInitialized) {
                lastX = x
                lastY = y
                lastZ = z
                isInitialized = true
                return
            }

            val deltaX = abs(lastX - x)
            val deltaY = abs(lastY - y)
            val deltaZ = abs(lastZ - z)

            val delta = sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ)

            // Low-pass filter (0.8 new, 0.2 old) for responsiveness
            currentAcceleration = (currentAcceleration * 0.2f) + (delta * 0.8f)

            lastX = x
            lastY = y
            lastZ = z
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not needed
    }
}