package com.pyassist.trigger.manual

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 小爱语音调用注册中心（Step 36，⚠️ 文档外新触发源）：
 * 独立于 Step 34「对外暴露」的 per-script 开关——开启即动态注册带中文口令的 Shortcut
 * （超级小爱按 label 匹配触发，自述"注册了 Intent 接口即可直接触发"），
 * 同时该脚本可被 pyassist://run/<id|uuid> 深链调起（训练计划/录屏教学/NFC 的公共落点）。
 *
 * 口令词存 SharedPreferences（scriptId → phrase，有记录 = 开启），无 DB 迁移；
 * 注册表经 StateFlow 暴露给 UI 做徽章/弹窗初值。
 */
object VoiceIntentHelper {

    private const val PREFS_NAME = "voice_intents"

    /** 注册表（scriptId → 口令词），UI 观察用；首次读取时从 prefs 加载。 */
    private val _registrations = MutableStateFlow<Map<Long, String>?>(null)

    /** UI 观察入口：scriptId → 口令词（永不为 null，未加载时先同步 prefs）。 */
    fun registrations(context: Context): StateFlow<Map<Long, String>> {
        if (_registrations.value == null) {
            _registrations.value = prefs(context).all
                .mapNotNull { (k, v) -> k.toLongOrNull()?.let { it to (v as? String ?: "") } }
                .toMap()
        }
        @Suppress("UNCHECKED_CAST")
        return _registrations.asStateFlow() as StateFlow<Map<Long, String>>
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 该脚本是否已开启小爱语音调用。 */
    fun isEnabled(context: Context, scriptId: Long): Boolean =
        prefs(context).contains(scriptId.toString())

    /** 当前口令词（未开启返回 null）。 */
    fun phrase(context: Context, scriptId: Long): String? =
        prefs(context).getString(scriptId.toString(), null)

    /** shortcut id 前缀（voice_ 与 Step 8 的 script_ 区分，互不影响）。 */
    private fun shortcutId(scriptId: Long): String = "voice_$scriptId"

    /**
     * 开启/更新语音调用：写 prefs + pushDynamicShortcut（label=口令词，重复 push 同 id 即更新）。
     * intent 复用 ShortcutHelper.runScriptIntent 无头跳板，trigger=xiaoai。
     */
    fun register(context: Context, scriptId: Long, phrase: String) {
        val ctx = context.applicationContext
        prefs(ctx).edit().putString(scriptId.toString(), phrase).apply()
        _registrations.value = _registrations.value.orEmpty() + (scriptId to phrase)
        val shortcut = ShortcutInfoCompat.Builder(ctx, shortcutId(scriptId))
            .setShortLabel(phrase)
            .setLongLabel("运行「$phrase」")
            .setIcon(IconCompat.createWithResource(ctx, android.R.drawable.ic_btn_speak_now))
            .setIntent(ShortcutHelper.runScriptIntent(ctx, scriptId, TRIGGER_XIAOAI))
            .build()
        ShortcutManagerCompat.pushDynamicShortcut(ctx, shortcut)
    }

    /** 关闭语音调用：清 prefs + 移除动态 shortcut + 让已固定的置灰失效。 */
    fun unregister(context: Context, scriptId: Long) {
        val ctx = context.applicationContext
        prefs(ctx).edit().remove(scriptId.toString()).apply()
        _registrations.value = _registrations.value.orEmpty() - scriptId
        val id = shortcutId(scriptId)
        ShortcutManagerCompat.removeDynamicShortcuts(ctx, listOf(id))
        runCatching { ShortcutManagerCompat.disableShortcuts(ctx, listOf(id), "已关闭小爱语音调用") }
    }

    /** extras["trigger"] 取值：shortcut 由小爱/桌面点触发。 */
    const val TRIGGER_XIAOAI = "xiaoai"
}
