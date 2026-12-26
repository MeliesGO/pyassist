package com.pyassist.trigger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.schedule.ScheduleCoordinator
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 开机重排：设备重启会清空 AlarmManager 闹钟，遍历 enabled 的 SCHEDULE 触发器重新排程。
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val calc = entryPoint.nextRunCalculator()
                entryPoint.triggerDao().getEnabled()
                    .filter { it.type == TriggerManager.TYPE_SCHEDULE }
                    .forEach { ScheduleCoordinator.apply(appCtx, it, calc) }
                // Step 15：语音唤醒不在此恢复——microphone 类型前台服务在开机广播态拉起，
                // startForeground 会异步抛 SecurityException 砸进程（真机验证）；
                // 统一恢复点 = MainActivity.onResume（前台可感状态）。
                // 软兜底：语音助手处于开启态时发一条通知，机主点一下进 App 即恢复监听
                if (com.pyassist.trigger.voice.VoiceWakeService.isEnabled(appCtx)) {
                    postVoiceRestoreReminder(appCtx)
                }
                // A 组：开机完成也作为系统事件分发（重启后自动跑初始化/状态同步类脚本）
                com.pyassist.trigger.event.EventTriggerDispatcher
                    .dispatch(appCtx, com.pyassist.trigger.event.EventConfig.BOOT_COMPLETED)
            } finally {
                pendingResult.finish()
            }
        }
    }

    /** 开机后语音助手恢复提醒：点开 App 即触发 MainActivity.onResume 的恢复逻辑。 */
    private fun postVoiceRestoreReminder(ctx: Context) {
        try {
            val tap = android.app.PendingIntent.getActivity(
                ctx, 1,
                Intent(ctx, com.pyassist.MainActivity::class.java),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val n = androidx.core.app.NotificationCompat.Builder(ctx, com.pyassist.PyAssistApp.CHANNEL_RESULT)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle("PyAssist 语音助手待恢复")
                .setContentText("手机重启后系统限制后台拉麦克风，点这里打开 App 即恢复「伊迪丝」监听")
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            androidx.core.app.NotificationManagerCompat.from(ctx).notify(1004, n)
        } catch (t: Throwable) {
            android.util.Log.w("BootReceiver", "语音恢复提醒发送失败: $t")
        }
    }
}
