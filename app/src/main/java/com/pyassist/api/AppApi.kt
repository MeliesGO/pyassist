package com.pyassist.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.util.Log
import com.pyassist.api.accessibility.PyAccessibilityService

/** Python→Kotlin：应用/系统跳转能力（拉起 App、打开链接、分享文本、设闹钟、查前台 App）。 */
class AppApi(private val ctx: Context) {

    /** Python→Kotlin：按包名拉起应用主界面；包不存在/无启动页/拉起异常返回 false。 */
    fun launch(pkg: String): Boolean {
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "launch 失败: $pkg", t)
            false
        }
    }

    /** Python→Kotlin：用系统浏览器/对应 App 打开 URL；无接收方返回 false。 */
    fun openUrl(url: String): Boolean = try {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (t: Throwable) {
        Log.w(TAG, "openUrl 失败: $url", t)
        false
    }

    /** Python→Kotlin：调起系统分享面板分享文本；无接收方返回 false。 */
    fun shareText(text: String): Boolean = try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        ctx.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (t: Throwable) {
        Log.w(TAG, "shareText 失败", t)
        false
    }

    /** Python→Kotlin：当前前台应用包名（经无障碍活动窗口根节点）；无障碍未授权返回 ""。 */
    fun currentApp(): String =
        PyAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString() ?: ""

    /** Python→Kotlin：经系统时钟 App 设闹钟（AlarmClock.ACTION_SET_ALARM，需 SET_ALARM 权限）；异常返回 false。 */
    fun setAlarm(hour: Int, minute: Int, label: String): Boolean = try {
        ctx.startActivity(
            Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        true
    } catch (t: Throwable) {
        Log.w(TAG, "setAlarm 失败", t)
        false
    }

    companion object {
        private const val TAG = "AppApi"
    }

    /** Python→Kotlin：当前人设卡（PersonaStore.current）的 name/ttsVoice JSON——
     *  脚本侧本地 TTS/云端 voicedesign 共用的"人设音色"来源；ttsVoice 空串=跟随 TTS 默认。 */
    fun personaJson(): String = try {
        val p = com.pyassist.data.PersonaStore.current(ctx)
        org.json.JSONObject()
            .put("name", p.name)
            .put("ttsVoice", p.ttsVoice)
            .toString()
    } catch (t: Throwable) {
        Log.w(TAG, "personaJson 失败", t)
        "{}"
    }
}
