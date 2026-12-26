package com.pyassist

import com.pyassist.scene.SceneAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 场景模式纯逻辑用例：动作 JSON 契约（解析/序列化往返、坏条目容错、类型校验）。 */
class SceneTest {

    @Test
    fun `四种动作序列化后解析往返一致`() {
        val actions = listOf(
            SceneAction(SceneAction.TYPE_SCRIPT, scriptId = 42, params = """{"city":"北京","days":3}"""),
            SceneAction(SceneAction.TYPE_PANEL_CARD, panel = "客厅面板", card = "light_main"),
            SceneAction(SceneAction.TYPE_NOTIFY, title = "回家", text = "已开启客厅灯"),
            SceneAction(SceneAction.TYPE_EVENT, topic = "home.arrived", data = "door")
        )
        val json = SceneAction.toJsonArray(actions)
        assertEquals(actions, SceneAction.parseList(json))
    }

    @Test
    fun `可空字段缺省与空串等价 不落盘`() {
        // params/data 空串不写字段（紧凑契约），解析回来仍等价
        val a = SceneAction(SceneAction.TYPE_SCRIPT, scriptId = 1)
        val json = a.toJson().toString()
        assertFalse(json.contains("params"))
        assertEquals(a, SceneAction.parseList("[$json]").single())
        val e = SceneAction(SceneAction.TYPE_EVENT, topic = "t")
        assertFalse(e.toJson().toString().contains("data"))
        assertEquals(e, SceneAction.parseList("[${e.toJson()}]").single())
    }

    @Test
    fun `坏 JSON 与未知类型与缺关键字段的条目被丢弃不炸场景`() {
        assertTrue(SceneAction.parseList("").isEmpty())
        assertTrue(SceneAction.parseList("不是json").isEmpty())
        assertTrue(SceneAction.parseList("{}").isEmpty())   // 非数组
        val mixed = """[
            |{"type":"script","scriptId":7},
            |{"type":"launch_rocket"},
            |{"type":"script"},
            |{"type":"panel_card","panel":"p"},
            |{"type":"notify"},
            |{"type":"event","topic":""},
            |{"type":"notify","text":"hi"},
            |[1,2]
            |]""".trimMargin()
        val parsed = SceneAction.parseList(mixed)
        // 只留下：合法 script + 合法 notify（text 非空即有效）；未知类型/scriptId=0/缺 card/全空 notify/空 topic/非对象全丢
        assertEquals(
            listOf(
                SceneAction(SceneAction.TYPE_SCRIPT, scriptId = 7),
                SceneAction(SceneAction.TYPE_NOTIFY, text = "hi")
            ),
            parsed
        )
    }

    @Test
    fun `动作可执行校验 isValid`() {
        assertTrue(SceneAction(SceneAction.TYPE_SCRIPT, scriptId = 1).isValid())
        assertFalse(SceneAction(SceneAction.TYPE_SCRIPT).isValid())                       // 未选脚本
        assertTrue(SceneAction(SceneAction.TYPE_PANEL_CARD, panel = "p", card = "c").isValid())
        assertFalse(SceneAction(SceneAction.TYPE_PANEL_CARD, panel = "p").isValid())      // 缺 card
        assertTrue(SceneAction(SceneAction.TYPE_NOTIFY, title = "t").isValid())           // 标题或内容任一非空
        assertFalse(SceneAction(SceneAction.TYPE_NOTIFY).isValid())
        assertTrue(SceneAction(SceneAction.TYPE_EVENT, topic = "topic").isValid())
        assertFalse(SceneAction(SceneAction.TYPE_EVENT).isValid())
        assertTrue(
            SceneAction(SceneAction.TYPE_WEBHOOK, url = "http://127.0.0.1:5678/webhook/x").isValid()
        )
        assertFalse(SceneAction(SceneAction.TYPE_WEBHOOK, url = "ftp://x").isValid())
        assertFalse(SceneAction("未知类型").isValid())
    }

    @Test
    fun `类型中文标签与全类型表契约稳定`() {
        // HTTP/MCP/编辑页共用同一张类型表，改名即破对外契约
        assertEquals(
            listOf("script", "panel_card", "notify", "event", "webhook"),
            SceneAction.ALL_TYPES
        )
        assertEquals("脚本", SceneAction.labelOf(SceneAction.TYPE_SCRIPT))
        assertEquals("面板卡", SceneAction.labelOf(SceneAction.TYPE_PANEL_CARD))
        assertEquals("通知", SceneAction.labelOf(SceneAction.TYPE_NOTIFY))
        assertEquals("事件", SceneAction.labelOf(SceneAction.TYPE_EVENT))
        assertEquals("Webhook", SceneAction.labelOf(SceneAction.TYPE_WEBHOOK))
    }
}
