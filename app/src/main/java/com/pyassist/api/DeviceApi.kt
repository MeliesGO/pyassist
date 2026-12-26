package com.pyassist.api

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Python→Kotlin：设备能力（震动/电量/屏幕/WiFi/铃声/亮度/定位）。 */
class DeviceApi(private val ctx: Context) {

    /** Python→Kotlin：震动 ms 毫秒。异常时写日志，不抛给脚本。 */
    fun vibrate(ms: Int) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.w(TAG, "震动失败", t)
        }
    }

    /** Python→Kotlin：电量信息。level 用 BatteryManager 读，charging 用 ACTION_BATTERY_CHANGED sticky intent 读。 */
    fun battery(): Map<String, Any> {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val statusIntent: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = statusIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return mapOf("level" to level, "charging" to charging)
    }

    /** Python→Kotlin：屏幕宽（像素）。 */
    fun screenWidth(): Int = ctx.resources.displayMetrics.widthPixels

    /** Python→Kotlin：屏幕高（像素）。 */
    fun screenHeight(): Int = ctx.resources.displayMetrics.heightPixels

    /** Python→Kotlin：已连接 WiFi 的 SSID（去引号）；无定位权限/未连接/读取失败返回 ""。 */
    fun wifiSsid(): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return ""
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.connectionInfo?.ssid?.removeSurrounding("\"") ?: ""
        } catch (t: Throwable) {
            Log.w(TAG, "wifiSsid 失败", t)
            ""
        }
    }

    /** Python→Kotlin：铃声模式（AudioManager.RINGER_MODE_*：0 静音 / 1 震动 / 2 响铃）。 */
    fun ringerMode(): Int =
        (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode

    /** Python→Kotlin：设置铃声模式；DND 限制等导致设置失败返回 false。 */
    fun setRingerMode(mode: Int): Boolean = try {
        (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode = mode
        true
    } catch (t: Throwable) {
        Log.w(TAG, "setRingerMode 失败（可能 DND 限制）", t)
        false
    }

    /** Python→Kotlin：系统亮度 0-255；读不到返回 -1。 */
    fun brightness(): Int = try {
        Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    } catch (t: Throwable) {
        -1
    }

    /** Python→Kotlin：设置系统亮度（截断到 0-255）；未授予 WRITE_SETTINGS 返回 false。 */
    fun setBrightness(v: Int): Boolean {
        if (!Settings.System.canWrite(ctx)) return false
        return try {
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, v.coerceIn(0, 255))
            true
        } catch (t: Throwable) {
            Log.w(TAG, "setBrightness 失败", t)
            false
        }
    }

    /**
     * Python→Kotlin：最近一次已知定位 JSON {"lat":..,"lng":..,"provider":..}（遍历已启用 provider 取最新）；
     * 无定位运行时权限/无任何缓存定位/异常返回 ""。
     */
    fun locationJson(): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return ""
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (provider in lm.getProviders(true)) {
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best!!.time) best = loc
            }
            val found = best ?: return ""
            JSONObject()
                .put("lat", found.latitude)
                .put("lng", found.longitude)
                .put("provider", found.provider ?: "")
                .toString()
        } catch (t: Throwable) {
            Log.w(TAG, "locationJson 失败", t)
            ""
        }
    }

    /**
     * Python→Kotlin：等待一次「新鲜」定位（gps/network 已启用 provider 注册监听，首个回调或超时返回），
     * 返回 {"lat","lng","accuracy","speed","bearing","time","provider"}；
     * 无权限/无可用 provider/超时无回调 → 回退 lastKnown（locationJson）。
     * 调用方在 :py 线程池线程（阻塞等待最多 timeoutMs，占用一个池线程，文档已注明）。
     */
    fun locationFreshJson(timeoutMs: Long = 20000): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return ""
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf("gps", "network").filter { lm.isProviderEnabled(it) }
            if (providers.isEmpty()) return locationJson()
            val latch = CountDownLatch(1)
            var best: Location? = null
            val listener = LocationListener { loc ->
                // 首个回调即收口（单次定位语义）；精度可后续再筛（Python 侧 min_accuracy）
                if (best == null) {
                    best = loc
                    latch.countDown()
                }
            }
            providers.forEach { lm.requestLocationUpdates(it, 0L, 0f, listener, ctx.mainLooper) }
            latch.await(timeoutMs.coerceIn(1000, 60000), TimeUnit.MILLISECONDS)
            providers.forEach { lm.removeUpdates(listener) }
            val found = best ?: return locationJson()
            JSONObject()
                .put("lat", found.latitude)
                .put("lng", found.longitude)
                .put("accuracy", found.accuracy.toDouble())
                .put("speed", found.speed.toDouble())
                .put("bearing", found.bearing.toDouble())
                .put("time", found.time)
                .put("provider", found.provider ?: "")
                .toString()
        } catch (t: Throwable) {
            Log.w(TAG, "locationFreshJson 失败", t)
            ""
        }
    }

    companion object {
        private const val TAG = "DeviceApi"
    }
}
