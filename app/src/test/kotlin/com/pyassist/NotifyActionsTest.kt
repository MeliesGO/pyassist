package com.pyassist

import com.pyassist.trigger.notify.NotifyActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NotifyActions（通知内联回复）纯逻辑用例：动作分类/列表序列化/动作选择校验。 */
class NotifyActionsTest {

    private fun notif(
        key: String, pkg: String = "com.tencent.mm", title: String = "张三", text: String = "在吗",
        actions: List<NotifyActions.ActionInfo> = emptyList(),
        ongoing: Boolean = false, clearable: Boolean = true
    ) = NotifyActions.ActiveNotif(key, pkg, title, text, 1000L, ongoing, clearable, actions)

    @Test
    fun `动作分类 带 RemoteInput 即 reply 型`() {
        assertEquals("reply", NotifyActions.actionKind(true))
        assertEquals("button", NotifyActions.actionKind(false))
    }

    @Test
    fun `列表序列化契约 字段齐全且截断防爆`() {
        val items = listOf(
            notif(
                "k1",
                actions = listOf(
                    NotifyActions.ActionInfo(0, "回复", "reply"),
                    NotifyActions.ActionInfo(1, "标为已读", "button")
                )
            ),
            notif("k2", pkg = "com.android.shell", title = "长".repeat(200), text = "文".repeat(300))
        )
        val json = org.json.JSONObject(NotifyActions.listToJson(items))
        assertTrue(json.getBoolean("ok"))
        assertEquals(2, json.getInt("count"))
        val arr = json.getJSONArray("items")
        val first = arr.getJSONObject(0)
        assertEquals("k1", first.getString("key"))
        assertEquals("com.tencent.mm", first.getString("pkg"))
        assertEquals("张三", first.getString("title"))
        val acts = first.getJSONArray("actions")
        assertEquals("reply", acts.getJSONObject(0).getString("kind"))
        assertEquals(0, acts.getJSONObject(0).getInt("index"))
        assertEquals("button", acts.getJSONObject(1).getString("kind"))
        // 截断：title 80 / text 160
        val second = arr.getJSONObject(1)
        assertEquals(80, second.getString("title").length)
        assertEquals(160, second.getString("text").length)
        // 空列表
        val empty = org.json.JSONObject(NotifyActions.listToJson(emptyList()))
        assertEquals(0, empty.getInt("count"))
    }

    @Test
    fun `动作选择校验 越界与类型不符如实报`() {        val actions = listOf(
            NotifyActions.ActionInfo(0, "回复", "reply"),
            NotifyActions.ActionInfo(1, "标为已读", "button")
        )
        assertNull(NotifyActions.pickActionError(actions, 0, "reply"))
        assertNull(NotifyActions.pickActionError(actions, 1, "button"))
        // 越界
        assertNotNull(NotifyActions.pickActionError(actions, 2, "reply"))
        assertNotNull(NotifyActions.pickActionError(actions, -1, "reply"))
        // 类型不符：按钮型当 reply 用 / reply 型当按钮用，都拒且互相引导
        val e1 = NotifyActions.pickActionError(actions, 1, "reply")
        assertNotNull(e1)
        assertTrue(e1!!.contains("notify_action"))
        val e2 = NotifyActions.pickActionError(actions, 0, "button")
        assertNotNull(e2)
        assertTrue(e2!!.contains("notify_reply"))
        // 无动作通知
        assertNotNull(NotifyActions.pickActionError(emptyList(), 0, "reply"))
    }

    @Test
    fun `replyIndex 判定与契约向量一致（notify_event 向量驱动）`() {
        // 双端契约向量：Kotlin 产（本判定）、Python 消费（intent_extra()["replyIndex"]）——
        // 改判定语义必须同步向量文件（docs/核心链路加固方案.md）
        val f = java.io.File("../tools/tests/vectors/notify_event.json")
        assertTrue("契约向量文件不存在：${f.absolutePath}", f.isFile)
        val vec = org.json.JSONObject(f.readText())
        // 键名对拍：向量里的契约键必须与生产代码常量一致
        val keys = vec.getJSONObject("extras_keys")
        assertEquals("key", keys.getString("key"))
        assertEquals("replyIndex", keys.getString("replyIndex"))
        val cases = vec.getJSONArray("reply_index_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            // 双数组形态：主动作数组 + wearable 扩展数组（微信/QQ 回复入口在 wearable）
            val mainArr = c.getJSONArray("main")
            val wearArr = c.getJSONArray("wearable")
            val main = (0 until mainArr.length()).map { mainArr.getBoolean(it) }
            val wearable = (0 until wearArr.length()).map { wearArr.getBoolean(it) }
            assertEquals(
                "用例「${c.getString("name")}」",
                c.getInt("expect"), NotifyActions.firstReplyIndex(main, wearable)
            )
        }
    }

    @Test
    fun `列表序列化带 wearable 标记（连续索引来源可辨）`() {
        val items = listOf(
            notif(
                "k1",
                actions = listOf(
                    NotifyActions.ActionInfo(0, "标为已读", "button", wearable = false),
                    NotifyActions.ActionInfo(1, "回复", "reply", wearable = true)   // 微信形态：回复挂在扩展数组
                )
            )
        )
        val acts = org.json.JSONObject(NotifyActions.listToJson(items))
            .getJSONArray("items").getJSONObject(0).getJSONArray("actions")
        assertFalse(acts.getJSONObject(0).getBoolean("wearable"))
        assertTrue(acts.getJSONObject(1).getBoolean("wearable"))
        assertEquals(1, acts.getJSONObject(1).getInt("index"))   // 连续索引
        assertEquals("reply", acts.getJSONObject(1).getString("kind"))
    }
}
