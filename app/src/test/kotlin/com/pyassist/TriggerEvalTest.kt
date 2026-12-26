package com.pyassist

import com.pyassist.trigger.condition.TriggerCondition
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D1 触发器排障可见性：未触发原因的文本契约。
 * evaluateDetailed 的 AND 短路/原因回传逻辑依赖 Android Context（bt_mac 之外的类型都要读系统服务），
 * host 无法构造 Context，埋点接线由真机验证；这里锁定可纯 JVM 测的摘要文本契约。
 */
class TriggerEvalTest {

    @Test
    fun `条件摘要文本契约——未满足原因直接可读`() {
        assertEquals(
            "22:00-07:00",
            TriggerCondition(type = TriggerCondition.TYPE_TIME_RANGE, from = "22:00", to = "07:00").summary()
        )
        assertEquals(
            "电量≥80",
            TriggerCondition(type = TriggerCondition.TYPE_BATTERY_LEVEL, op = ">=", value = JsonPrimitive(80)).summary()
        )
        assertEquals(
            "电量≤20",
            TriggerCondition(type = TriggerCondition.TYPE_BATTERY_LEVEL, op = "<=", value = JsonPrimitive(20)).summary()
        )
        assertEquals(
            "Wi-Fi",
            TriggerCondition(type = TriggerCondition.TYPE_NETWORK, value = JsonPrimitive("wifi")).summary()
        )
        assertEquals(
            "蜂窝网络",
            TriggerCondition(type = TriggerCondition.TYPE_NETWORK, value = JsonPrimitive("cellular")).summary()
        )
        assertEquals(
            "充电中",
            TriggerCondition(type = TriggerCondition.TYPE_CHARGING, value = JsonPrimitive(true)).summary()
        )
        assertEquals(
            "屏幕亮",
            TriggerCondition(type = TriggerCondition.TYPE_SCREEN, value = JsonPrimitive("on")).summary()
        )
        assertEquals(
            "耳机已连接:..E8:63",
            TriggerCondition(
                type = TriggerCondition.TYPE_BT_CONNECTED,
                value = JsonPrimitive(true),
                mac = "40:72:18:D1:E8:63"
            ).summary()
        )
        assertEquals(
            "「这是重要的工作通知吗」答是才执行",
            TriggerCondition(type = TriggerCondition.TYPE_LLM, prompt = "这是重要的工作通知吗").summary()
        )
    }

    @Test
    fun `条件列表序列化往返不丢参数`() {
        val conditions = listOf(
            TriggerCondition(type = TriggerCondition.TYPE_TIME_RANGE, from = "22:00", to = "07:00"),
            TriggerCondition(
                type = TriggerCondition.TYPE_BT_CONNECTED,
                value = JsonPrimitive(false),
                mac = "AA:BB:CC:DD:EE:FF"
            )
        )
        val json = TriggerCondition.listToJson(conditions)
        assertEquals(conditions, TriggerCondition.parseList(json))
    }

    @Test
    fun `空串与非法JSON解析为空列表即无条件放行`() {
        assertEquals(emptyList<TriggerCondition>(), TriggerCondition.parseList(""))
        assertEquals(emptyList<TriggerCondition>(), TriggerCondition.parseList("not-json"))
    }
}
