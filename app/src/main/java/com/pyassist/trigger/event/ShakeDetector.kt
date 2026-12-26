package com.pyassist.trigger.event

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlin.math.sqrt

/**
 * 摇一摇检测（⚠️ 文档外新增事件源）：加速度计模长突增判定，
 * 在 PythonService（:py 进程）内注册/注销——因此摇一摇事件依赖引擎服务存活。
 * 触发 shake 事件，extras={"trigger":"event","event":"shake"}，走 EventTriggerDispatcher（自带 3 秒防抖）。
 *
 * 省电取向：SENSOR_DELAY_NORMAL（约 200ms 一拍，摇动检测足够）；阈值 25 m/s² 偏"迟钝"，
 * 日常走路/兜里颠簸一般不会触发。注意：部分设备息屏后加速度计（非唤醒型）停止上报，
 * 此时摇一摇不触发，属硬件限制。
 */
class ShakeDetector(context: Context) {

    private val appCtx = context.applicationContext
    private val sensorManager = appCtx.getSystemService(SensorManager::class.java)
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    @Volatile
    private var registered = false

    /** 上次触发时间（毫秒），用于两次触发的最小间隔限制。 */
    @Volatile
    private var lastShakeAt = 0L

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            // 加速度模长（含重力约 9.8）：静止约 9.8，用力摇晃时瞬间冲到 25 以上
            val magnitude = sqrt(x * x + y * y + z * z)
            val now = System.currentTimeMillis()
            if (magnitude > SHAKE_THRESHOLD_MS2 && now - lastShakeAt > SHAKE_INTERVAL_MS) {
                lastShakeAt = now
                Log.i(TAG, "检测到摇一摇（加速度模长 ${magnitude.toInt()} m/s²）")
                EventTriggerDispatcher.dispatch(appCtx, EventConfig.SHAKE)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** 注册加速度计监听（幂等；设备无加速度计时放弃并打日志）。 */
    fun register() {
        if (registered) return
        val sensor = accelerometer
        if (sensor == null) {
            Log.w(TAG, "设备无加速度计，摇一摇不可用")
            return
        }
        try {
            sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            registered = true
        } catch (t: Throwable) {
            Log.e(TAG, "注册摇一摇监听失败", t)
        }
    }

    /** 注销加速度计监听（幂等）。 */
    fun unregister() {
        if (!registered) return
        try {
            sensorManager.unregisterListener(listener)
        } catch (t: Throwable) {
            Log.e(TAG, "注销摇一摇监听失败", t)
        }
        registered = false
    }

    companion object {
        private const val TAG = "ShakeDetector"

        /** 触发阈值：加速度模长（含重力），单位 m/s²。调小更灵敏（兜里易误触），调大需更用力摇。 */
        private const val SHAKE_THRESHOLD_MS2 = 25f

        /** 两次触发的最小间隔：兜住一次摇晃的连续抖动采样，防止一摇多发。 */
        private const val SHAKE_INTERVAL_MS = 1500L
    }
}
