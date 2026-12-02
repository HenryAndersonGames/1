package com.rawcam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/** По гироскопу определяет, лежит ли телефон неподвижно (штатив, опора). */
class MotionDetector(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager?
    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accel: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /**
     * Ориентация телефона для поворота снимка: 0, 90, 180, 270 (как у OrientationEventListener).
     * Меняется только при уверенном повороте (гистерезис), телефон «плашмя» её не сбивает.
     */
    @Volatile var orientation = 0
        private set

    private val times = LongArray(64)
    private val rates = FloatArray(64)
    private var idx = 0
    @Volatile private var lastEvent = 0L

    fun start() {
        gyro?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        accel?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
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
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            updateOrientation(e.values[0], e.values[1])
            return
        }
        val r = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
        val t = SystemClock.elapsedRealtime()
        synchronized(this) {
            times[idx] = t
            rates[idx] = r
            idx = (idx + 1) % 64
        }
        lastEvent = t
    }

    private fun updateOrientation(ax: Float, ay: Float) {
        val x = -ax
        val y = -ay
        // Проекция силы тяжести на экран слишком мала - телефон почти горизонтален, не меняем.
        if (x * x + y * y < 2.5f * 2.5f) return
        var a = 90 - Math.toDegrees(Math.atan2(-y.toDouble(), x.toDouble())).toInt()
        while (a < 0) a += 360
        a %= 360
        // Расстояние до центра текущего положения; переключаемся, только если ушли дальше 60°.
        var d = abs(a - orientation)
        if (d > 180) d = 360 - d
        if (d > 60) orientation = ((a + 45) / 90 * 90) % 360
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
