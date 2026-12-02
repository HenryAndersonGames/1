package com.rawcam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/** По гироскопу определяет, лежит ли телефон неподвижно (штатив, опора). */
class MotionDetector(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager?
    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val times = LongArray(64)
    private val rates = FloatArray(64)
    private var idx = 0
    @Volatile private var lastEvent = 0L

    fun start() {
        gyro?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sm?.unregisterListener(this)
    }

    /** Неподвижен ли телефон последние ~0.8 с. */
    fun isSteady(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gyro == null || now - lastEvent > 500) return false
        synchronized(this) {
            var maxRate = 0f
            var count = 0
            for (i in 0 until 64) {
                if (now - times[i] <= 800) {
                    if (rates[i] > maxRate) maxRate = rates[i]
                    count++
                }
            }
            return count >= 10 && maxRate < 0.04f
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val r = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
        val t = SystemClock.elapsedRealtime()
        synchronized(this) {
            times[idx] = t
            rates[idx] = r
            idx = (idx + 1) % 64
        }
        lastEvent = t
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
