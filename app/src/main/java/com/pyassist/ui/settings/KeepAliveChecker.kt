package com.pyassist.ui.settings

import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import androidx.core.app.NotificationManagerCompat

/** 保活状态检测：通知权限（13+）、电池优化白名单、通知监听连接状态、自启动。 */
object KeepAliveChecker {

    /** 通知权限是否可用（13+ 为运行时权限，低版本看通知总开关）。 */
    fun isNotificationGranted(ctx: Context): Boolean =
        NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    /** 是否已加入电池优化白名单。 */
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** 通知监听服务是否已启用（系统设置层面）。 */
    fun isNotificationListenerEnabled(ctx: Context): Boolean {
        val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
        if (flat.isNullOrEmpty()) return false
        val myComponent = ComponentName(ctx, "com.pyassist.trigger.notify.NotifyListenerService").flattenToString()
        return flat.split(":").any { it == myComponent }
    }

    /**
     * 通知监听服务是否真正连接（onListenerConnected 已回调）。
     * 通过读取系统 dumpsys 判断：Live notification listeners 列表包含本服务。
     * 耗时操作，不要在主线程调用。
     */
    fun isNotificationListenerLive(ctx: Context): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys notification | grep 'Live notification listeners' -A 50 | grep com.pyassist"))
            val result = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            result.contains("com.pyassist")
        } catch (_: Exception) {
            // 无法判断时假定已连接（避免误报）
            true
        }
    }

    /** 自启动权限由各厂商 ROM 管理，系统无检测 API，恒为 false（UI 显示"请手动确认"）。 */
    fun isAutoStartGranted(): Boolean = false
}
