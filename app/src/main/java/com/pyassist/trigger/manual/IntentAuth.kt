package com.pyassist.trigger.manual

import android.content.Context
import android.content.Intent
import java.security.MessageDigest
import java.util.UUID

/**
 * 应用内触发 Intent 的安装级凭证：快捷方式/小爱/桌面小组件产出的 Intent 携带随机 token，
 * 接收端（MainActivity 无头执行、各 widget Provider 广播）先验再执行，阻止外部 App 伪造显式 Intent/广播唤起脚本。
 */
object IntentAuth {

    const val EXTRA_AUTH = "pyassist_intent_auth"
    private const val PREFS = "intent_auth"
    private const val KEY_TOKEN = "token"

    /** 安装级随机 token（首次生成后持久化；不清除则固定）。 */
    @Synchronized
    fun token(ctx: Context): String {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = p.getString(KEY_TOKEN, null).orEmpty()
        if (existing.isNotEmpty()) return existing
        val fresh = UUID.randomUUID().toString().replace("-", "")
        p.edit().putString(KEY_TOKEN, fresh).apply()
        return fresh
    }

    /** 给本应用产出的 Intent 附加凭证（ShortcutHelper / 小组件 PendingIntent 用）。 */
    fun attach(ctx: Context, intent: Intent): Intent =
        intent.putExtra(EXTRA_AUTH, token(ctx))

    /** 校验 Intent 是否带本安装凭证。 */
    fun verify(ctx: Context, intent: Intent?): Boolean =
        tokenMatches(token(ctx), intent?.getStringExtra(EXTRA_AUTH))

    /** 常量时间比较（纯函数，JVM 单测直调）；任一方为空一律拒绝。 */
    internal fun tokenMatches(expected: String?, provided: String?): Boolean {
        if (expected.isNullOrEmpty() || provided.isNullOrEmpty()) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.toByteArray(Charsets.UTF_8))
    }
}
