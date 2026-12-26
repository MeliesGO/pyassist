package com.pyassist.trigger.notify

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * 通知内联回复/动作操作面（路线：notify_list/notify_reply/notify_action/notify_dismiss 四工具的 Kotlin 端）：
 * 读当前活动通知的动作按钮（reply=带 RemoteInput 的内联回复型 / button=普通按钮型），
 * 并完成内联回复（RemoteInput.addResultsToIntent 填充 → actionIntent.send）。
 *
 * 进程注意：跑在通知监听服务所在的主进程（NotifyOpsService 里调用）；本类的纯逻辑
 * （序列化/动作分类/选择校验）与 Android 类型解耦，JVM 单测直测。
 */
object NotifyActions {

    /** 动作类型词（协议字段，改需双端同步）：reply=内联回复型（remoteInputs 非空）/ button=按钮型。 */
    const val KIND_REPLY = "reply"
    const val KIND_BUTTON = "button"

    /** wearable 扩展的 Bundle 键（NotificationCompat/WearableExtender 语义；框架类常量不存在故自定义）：
     *  微信/QQ 给手表/耳机场景的回复入口挂在 extras["android.wearable.EXTENSIONS"]["actions"]，
     *  主 actions 数组为空——2026-09 真机实测。 */
    private const val WEARABLE_EXTENSIONS = "android.wearable.EXTENSIONS"
    private const val WEARABLE_ACTIONS = "actions"

    /** 列表输出的字段限长（防爆 LLM 上下文）。 */
    internal const val MAX_TITLE_CHARS = 80
    internal const val MAX_TEXT_CHARS = 160

    /** 动作摘要（可序列化纯模型）。wearable=true 表示来自 wearable 扩展数组（索引与主动作连续）。 */
    internal data class ActionInfo(val index: Int, val label: String, val kind: String, val wearable: Boolean = false)

    /** 活动通知摘要（可序列化纯模型；actions 按原始顺序，index 即 StatusBarNotification actions 下标）。 */
    internal data class ActiveNotif(
        val key: String,
        val pkg: String,
        val title: String,
        val text: String,
        val postTime: Long,
        val ongoing: Boolean,
        val clearable: Boolean,
        val actions: List<ActionInfo>
    )

    /** 动作分类（纯函数）：带 RemoteInput = 内联回复型，否则按钮型。 */
    internal fun actionKind(hasRemoteInputs: Boolean): String =
        if (hasRemoteInputs) KIND_REPLY else KIND_BUTTON

    /**
     * 第一个 reply 型动作索引（纯函数；主动作数组 + wearable 扩展数组，连续索引：主在前续后）。
     * 无则 -1。通知触发载荷 replyIndex 与列表 UI 共用本判定（双端契约向量 notify_event.json 驱动）。
     */
    internal fun firstReplyIndex(main: List<Boolean>, wearable: List<Boolean>): Int =
        (main + wearable).indexOfFirst { it }

    /** 通知的第一个 reply 型动作索引（Android 面薄封装；喂给通知触发 extras 的 replyIndex）。 */
    internal fun firstReplyIndexOf(sbn: StatusBarNotification): Int {
        val all = allActionsOf(sbn.notification)
        return firstReplyIndex(
            all.filter { !it.second }.map { !it.first.remoteInputs.isNullOrEmpty() },
            all.filter { it.second }.map { !it.first.remoteInputs.isNullOrEmpty() }
        )
    }

    /**
     * 动作选择校验（纯函数）：越界/类型不符 → 中文错误文案；合法 → null。
     * expect = KIND_REPLY（replyJson 用）或 KIND_BUTTON（actionJson 用）。
     */
    internal fun pickActionError(actions: List<ActionInfo>, index: Int, expect: String): String? {
        if (index < 0 || index >= actions.size) {
            return "动作索引越界：index=$index（共 ${actions.size} 个动作，先 notify_list 核对）"
        }
        val a = actions[index]
        if (a.kind != expect) {
            return if (expect == KIND_REPLY) {
                "动作#$index「${a.label}」不是内联回复型（按钮型请用 notify_action）"
            } else {
                "动作#$index「${a.label}」是内联回复型（回复请用 notify_reply 带文本）"
            }
        }
        return null
    }

    /** 活动通知列表 → JSON（纯函数；title/text 截断防爆）。 */
    internal fun listToJson(items: List<ActiveNotif>): String {
        val arr = JSONArray()
        items.forEach { n ->
            val actions = JSONArray()
            n.actions.forEach { a ->
                actions.put(JSONObject()
                    .put("index", a.index)
                    .put("label", a.label.take(40))
                    .put("kind", a.kind)
                    .put("wearable", a.wearable))
            }
            arr.put(JSONObject()
                .put("key", n.key)
                .put("pkg", n.pkg)
                .put("title", n.title.take(MAX_TITLE_CHARS))
                .put("text", n.text.take(MAX_TEXT_CHARS))
                .put("postTime", n.postTime)
                .put("ongoing", n.ongoing)
                .put("clearable", n.clearable)
                .put("actions", actions))
        }
        return JSONObject().put("ok", true).put("count", items.size).put("items", arr).toString()
    }

    // ─── Android 依赖面（主进程 NotifyOpsService 调用；逻辑薄，逻辑核在上面纯函数） ───

    /** 监听服务实例（连接中才有；由 NotifyListenerService.onListenerConnected/Destroy 维护）。 */
    private fun listener(): NotifyListenerService? = NotifyListenerService.activeInstance

    /**
     * wearable 扩展动作数组（微信/QQ 的回复入口挂这里——手表/耳机场景）。
     * 兼容写法：API 33+ 用 getParcelableArrayList(String, Class) 泛型签名，旧版用弃用签名；
     * Notification.Action 是框架类（引导类加载器），无需显式 classloader。
     */
    private fun wearableActionsOf(n: Notification?): List<Notification.Action> {
        val ext = n?.extras?.getBundle(WEARABLE_EXTENSIONS) ?: return emptyList()
        val list = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            ext.getParcelableArrayList(WEARABLE_ACTIONS, Notification.Action::class.java)
        } else {
            @Suppress("DEPRECATION") ext.getParcelableArrayList(WEARABLE_ACTIONS)
        } ?: return emptyList()
        return list.filterNotNull()
    }

    /** 动作全集（组合顺序即协议索引）：主动作数组在前（标记 false）、wearable 扩展续后（标记 true）。 */
    private fun allActionsOf(n: Notification?): List<Pair<Notification.Action, Boolean>> =
        (n?.actions?.map { it to false }.orEmpty()) + wearableActionsOf(n).map { it to true }

    /** StatusBarNotification → 纯模型（本应用自己的通知排除——防把自己当目标操作）。 */
    private fun toModel(sbn: StatusBarNotification): ActiveNotif {
        val extras = sbn.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val actions = allActionsOf(sbn.notification).mapIndexed { i, (a, wearable) ->
            ActionInfo(
                index = i,
                label = a.title?.toString().orEmpty(),
                kind = actionKind(!a.remoteInputs.isNullOrEmpty()),
                wearable = wearable
            )
        }
        return ActiveNotif(
            key = sbn.key.orEmpty(), pkg = sbn.packageName.orEmpty(),
            title = title, text = text, postTime = sbn.postTime,
            ongoing = sbn.isOngoing, clearable = sbn.isClearable, actions = actions
        )
    }

    /** 列活动通知（新→旧）。监听未连接/异常返回结构化错误。 */
    fun listActive(): String {
        val l = listener()
            ?: return errJson("通知监听未连接（去 设置 → 权限与授权 授权通知监听）")
        return try {
            val items = l.activeNotifications
                ?.filter { it.packageName != NotifyListenerService.OWN_PACKAGE }
                ?.sortedByDescending { it.postTime }
                ?.map { toModel(it) }
                .orEmpty()
            listToJson(items)
        } catch (t: Throwable) {
            errJson("读取通知栏失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 按 key 找回通知（不存在返回 null）。 */
    private fun findByKey(key: String): StatusBarNotification? =
        listener()?.activeNotifications?.firstOrNull { it.key == key }

    /** 目标通知的 actions 模型表（供 pickActionError 校验）。 */
    private fun actionsOf(sbn: StatusBarNotification): List<ActionInfo> = toModel(sbn).actions

    /**
     * 内联回复：按 key 找回通知 → 取 reply 型动作（连续索引：主数组 + wearable 扩展）→
     * RemoteInput.addResultsToIntent 填充 → send（wearable 动作同一套填充/发送逻辑）。
     * 找不到 key/索引越界/动作非 reply 型/发送失败 如实报错。
     */
    fun reply(ctx: Context, key: String, actionIndex: Int, text: String): String {
        val sbn = findByKey(key) ?: return errJson("通知不存在或已消失（key 失效，重新 notify_list）")
        val native = allActionsOf(sbn.notification).getOrNull(actionIndex)?.first
        pickActionError(actionsOf(sbn), actionIndex, KIND_REPLY)?.let { return errJson(it) }
        if (native == null) return errJson("动作索引越界：index=$actionIndex")
        val remoteInputs = native.remoteInputs ?: return errJson("动作无 RemoteInput（实现变更？）")
        return try {
            val fillIn = Intent()
            RemoteInput.addResultsToIntent(
                remoteInputs, fillIn,
                android.os.Bundle().apply { putCharSequence(remoteInputs[0].resultKey, text) }
            )
            native.actionIntent.send(ctx, 0, fillIn)
            JSONObject().put("ok", true).put("sent", true)
                .put("label", native.title?.toString().orEmpty()).toString()
        } catch (t: Throwable) {
            // PendingIntent.send 抛 CanceledException（对方已作废）；SecurityException（对方撤权）等
            errJson("回复发送失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 触发按钮型动作（归档/标已读等；连续索引含 wearable 扩展）；reply 型拒绝（引导 notify_reply）。 */
    fun triggerAction(ctx: Context, key: String, actionIndex: Int): String {
        val sbn = findByKey(key) ?: return errJson("通知不存在或已消失（key 失效，重新 notify_list）")
        val native = allActionsOf(sbn.notification).getOrNull(actionIndex)?.first
        pickActionError(actionsOf(sbn), actionIndex, KIND_BUTTON)?.let { return errJson(it) }
        if (native == null) return errJson("动作索引越界：index=$actionIndex")
        return try {
            native.actionIntent.send(ctx, 0, null)
            JSONObject().put("ok", true).put("sent", true)
                .put("label", native.title?.toString().orEmpty()).toString()
        } catch (t: Throwable) {
            errJson("动作触发失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 清除通知（ongoing 不可清除的如实报）。 */
    fun dismiss(key: String): String {
        val l = listener() ?: return errJson("通知监听未连接")
        val sbn = findByKey(key) ?: return errJson("通知不存在或已消失（key 失效，重新 notify_list）")
        if (!sbn.isClearable) return errJson("该通知是常驻/进行中（ongoing），系统不允许清除")
        return try {
            l.cancelNotification(key)
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            errJson("清除失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun errJson(msg: String): String =
        JSONObject().put("ok", false).put("error", msg).toString()
}
