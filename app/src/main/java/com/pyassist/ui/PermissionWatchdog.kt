package com.pyassist.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.pyassist.api.accessibility.PyAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 权限巡检：检查"在用功能"依赖的各项授权（通知监听/无障碍/悬浮窗/蓝牙/定位/短信/WRITE_SETTINGS），
 * 供启动时弹一次缺失提醒；每天最多提醒一次（SharedPreferences 记日期）。
 */
object PermissionWatchdog {

    private const val PREFS_NAME = "permission_watchdog"
    private const val KEY_LAST_PROMPT_DATE = "last_prompt_date"

    /** 缺失项清单（中文标签）；全部齐全返回空列表。蓝牙在 API 31 以下无运行时权限，视为已授权。 */
    fun missing(context: Context): List<String> {
        val missing = mutableListOf<String>()
        if (!isNotifyListenerEnabled(context)) missing.add("通知监听（通知触发器不工作）")
        if (!isAccessibilityEnabled(context)) missing.add("无障碍服务（屏幕文字/模拟点击不可用）")
        if (!Settings.canDrawOverlays(context)) missing.add("悬浮窗（悬浮球/全局弹窗不可用）")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btGranted = isGranted(context, Manifest.permission.BLUETOOTH_CONNECT) &&
                isGranted(context, Manifest.permission.BLUETOOTH_SCAN)
            if (!btGranted) missing.add("蓝牙权限（蓝牙相关脚本/触发器不可用）")
        }
        if (!isGranted(context, Manifest.permission.ACCESS_FINE_LOCATION) ||
            !isGranted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        ) {
            missing.add("定位权限（定位相关脚本不可用）")
        }
        if (!isGranted(context, Manifest.permission.SEND_SMS)) missing.add("短信权限（发短信脚本不可用）")
        if (!Settings.System.canWrite(context)) missing.add("写入系统设置（device.set_brightness 不可用）")
        return missing
    }

    /** 今天是否还没提醒过。 */
    fun shouldPromptToday(context: Context): Boolean =
        prefs(context).getString(KEY_LAST_PROMPT_DATE, null) != today()

    /** 记录今天已提醒。 */
    fun markPromptedToday(context: Context) {
        prefs(context).edit().putString(KEY_LAST_PROMPT_DATE, today()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun isNotifyListenerEnabled(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    private fun isAccessibilityEnabled(context: Context): Boolean {
        val component = ComponentName(context, PyAccessibilityService::class.java)
        val full = component.flattenToString()
        val short = component.flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true) }
    }
}
