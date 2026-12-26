package com.pyassist.trigger.manual

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.pyassist.MainActivity
import com.pyassist.trigger.TriggerManager

/** 桌面快捷方式助手：用 ShortcutManagerCompat 动态 shortcut 承载"一键运行脚本"。 */
object ShortcutHelper {

    /** MainActivity 识别"直接运行脚本"的自定义 action。 */
    const val ACTION_RUN_SCRIPT = "com.pyassist.ACTION_RUN_SCRIPT"
    const val EXTRA_SCRIPT_ID = "script_id"
    const val EXTRA_TRIGGER = "trigger"

    /** 每个脚本固定一个 shortcut id，重复创建等于更新。 */
    fun shortcutId(scriptId: Long): String = "script_$scriptId"

    /** 构造"点击即运行"的 Intent（MainActivity 收到后 fire 并 finish，不进 UI）。 */
    fun runScriptIntent(ctx: Context, scriptId: Long, trigger: String): Intent =
        Intent(ctx, MainActivity::class.java).apply {
            action = ACTION_RUN_SCRIPT
            putExtra(EXTRA_SCRIPT_ID, scriptId)
            putExtra(EXTRA_TRIGGER, trigger)
            IntentAuth.attach(ctx, this)
        }

    /**
     * 创建/更新脚本快捷方式：先 pushDynamicShortcut 立即可见（长按图标/桌面长按可拖出），
     * 再 requestPinShortcut 请求固定到桌面（系统弹确认框，launcher 不支持时静默跳过）。
     */
    fun createOrUpdate(ctx: Context, scriptId: Long, scriptName: String) {
        val shortcut = ShortcutInfoCompat.Builder(ctx, shortcutId(scriptId))
            .setShortLabel(scriptName)
            .setLongLabel("运行「$scriptName」")
            .setIcon(IconCompat.createWithResource(ctx, android.R.drawable.ic_media_play))
            .setIntent(runScriptIntent(ctx, scriptId, TriggerManager.TRIGGER_SHORTCUT))
            .build()
        ShortcutManagerCompat.pushDynamicShortcut(ctx, shortcut)
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            runCatching { ShortcutManagerCompat.requestPinShortcut(ctx, shortcut, null) }
        }
    }

    /** 删除脚本对应快捷方式：removeDynamic 清动态项，disable 让已固定的置灰失效。 */
    fun remove(ctx: Context, scriptId: Long) {
        val id = shortcutId(scriptId)
        ShortcutManagerCompat.removeDynamicShortcuts(ctx, listOf(id))
        runCatching { ShortcutManagerCompat.disableShortcuts(ctx, listOf(id), "脚本已删除该快捷方式") }
    }

    // ─── WebApp 容器快捷方式（pyassist://webapp/<appId> 深链直达容器页） ───

    /** 每个容器固定一个 shortcut id，重复创建等于更新。 */
    fun shortcutIdForWebapp(appId: String): String = "webapp_$appId"

    /** 容器深链 URI（纯函数，单测直调）：pyassist://webapp/<url编码的appId>，MainActivity 路由到容器页。
     *  用 java.net.URLEncoder（与 WebAppLoader.pageUrl 同先例；'+' 修正为 %20——path 段里 '+' 不会被解码成空格）。 */
    fun webappDeepLink(appId: String): String =
        "pyassist://webapp/" + java.net.URLEncoder.encode(appId, "UTF-8").replace("+", "%20")

    /**
     * 创建/更新容器快捷方式：图标用 manifest.icon emoji 渲成位图（AdaptiveIcon 108dp 规范）。
     * @return true=系统弹窗已请求（部分桌面直接落）；false=桌面不支持 requestPinShortcut——
     *   动态快捷方式已 push（launcher 长按 PyAssist 图标可拖出），调用方应 toast 引导手动加。
     */
    fun createOrUpdateWebapp(ctx: Context, appId: String, name: String, iconEmoji: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(webappDeepLink(appId)), ctx, MainActivity::class.java)
        val shortcut = ShortcutInfoCompat.Builder(ctx, shortcutIdForWebapp(appId))
            .setShortLabel(name)
            .setLongLabel("打开应用「$name」")
            .setIcon(IconCompat.createWithBitmap(emojiIcon(iconEmoji)))
            .setIntent(intent)
            .build()
        ShortcutManagerCompat.pushDynamicShortcut(ctx, shortcut)
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            runCatching { ShortcutManagerCompat.requestPinShortcut(ctx, shortcut, null) }
            return true
        }
        return false
    }

    /** 删除容器快捷方式（容器删除时级联）。 */
    fun removeWebapp(ctx: Context, appId: String) {
        val id = shortcutIdForWebapp(appId)
        ShortcutManagerCompat.removeDynamicShortcuts(ctx, listOf(id))
        runCatching { ShortcutManagerCompat.disableShortcuts(ctx, listOf(id), "应用已删除该快捷方式") }
    }

    /**
     * emoji → 快捷方式图标位图（AdaptiveIcon 108dp 规范：满幅圆角底 + emoji 收窄至中央 66dp 安全圆内，
     * 防圆形/圆角蒙版裁切）。画布 432px（108dp×4），emoji 字号 40%（直径 ≈62dp < 66dp 安全区）。
     * 注：android.graphics 依赖真机渲染，JVM 单测覆盖不了（纯函数侧见 webappDeepLink）。
     */
    private fun emojiIcon(emoji: String): android.graphics.Bitmap {
        val size = 432
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        bg.color = 0xFF1F2430.toInt()
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), size * 0.18f, size * 0.18f, bg)
        val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        tp.textSize = size * 0.40f
        tp.textAlign = android.graphics.Paint.Align.CENTER
        val y = size / 2f - (tp.descent() + tp.ascent()) / 2
        canvas.drawText(emoji.ifBlank { "🌐" }, size / 2f, y, tp)
        return bmp
    }
}
