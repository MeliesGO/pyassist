package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * 短信接收器（Step 27）：SMS_RECEIVED 广播 → sms_received 事件，extras 带 sender/text，
 * 触发器可按关键词过滤（取件码/验证码场景）。
 *
 * 仅 Manifest 静态注册（SMS_RECEIVED 是少数后台也允许静态接收的广播），无需动态兜底；
 * 需 RECEIVE_SMS 运行时权限（设置页「权限与授权 → 扩展权限」里申请）。
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "短信解析失败", t)
            return
        }
        if (msgs.isNullOrEmpty()) return
        // 长短信会被拆成多条 PDU，拼接还原
        val sender = msgs[0].displayOriginatingAddress ?: ""
        val body = msgs.joinToString("") { it.displayMessageBody ?: "" }
        if (body.isBlank()) return
        Log.i(TAG, "收到短信：from=$sender len=${body.length}")
        EventTriggerDispatcher.dispatch(
            context, EventConfig.SMS_RECEIVED,
            mapOf("sender" to sender, "text" to body)
        )
    }

    private companion object {
        const val TAG = "SmsReceiver"
    }
}
