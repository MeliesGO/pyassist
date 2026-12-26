package com.pyassist.api

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat

/**
 * Python→Kotlin：通信能力（发短信、直接拨号）。
 * 返回字符串契约：成功 "ok"；无运行时权限 "no_permission"；异常返回异常信息。
 */
class CommApi(private val ctx: Context) {

    /** Python→Kotlin：发送短信。无 SEND_SMS 运行时权限返回 "no_permission"。 */
    fun sendSms(phone: String, text: String): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) return "no_permission"
        return try {
            smsManager().sendTextMessage(phone, null, text, null, null)
            "ok"
        } catch (t: Throwable) {
            t.message ?: t.javaClass.simpleName
        }
    }

    /** Python→Kotlin：直接拨打电话（ACTION_CALL，跳过拨号盘）。无 CALL_PHONE 运行时权限返回 "no_permission"。 */
    fun call(phone: String): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) return "no_permission"
        return try {
            ctx.startActivity(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:$phone")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "ok"
        } catch (t: Throwable) {
            t.message ?: t.javaClass.simpleName
        }
    }

    /** API 31+ 走 getSystemService；以下用兼容的 getDefault()。 */
    private fun smsManager(): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
}
