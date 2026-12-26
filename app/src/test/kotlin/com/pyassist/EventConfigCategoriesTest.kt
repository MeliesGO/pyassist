package com.pyassist

import com.pyassist.trigger.event.EventConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 组事件扩展：分类元数据契约——每个事件必有标签、分类内无重复、
 * ALL 与 CATEGORIES 展开一致（单一来源防漂移：新增事件只在 CATEGORIES + LABELS 登记）。
 */
class EventConfigCategoriesTest {

    @Test
    fun `分类展开与ALL一致`() {
        val flat = EventConfig.CATEGORIES.flatMap { it.second }
        assertEquals(flat, EventConfig.ALL.map { it.first })
    }

    @Test
    fun `每个事件都有中文标签`() {
        EventConfig.CATEGORIES.flatMap { it.second }.forEach { event ->
            assertTrue("缺标签: $event", EventConfig.labelOf(event) != event)
        }
    }

    @Test
    fun `事件值全局无重复`() {
        val flat = EventConfig.CATEGORIES.flatMap { it.second }
        assertEquals(flat.size, flat.toSet().size)
    }

    @Test
    fun `A组新事件已登记且归类正确`() {
        val categories = EventConfig.CATEGORIES.toMap()
        assertEquals(
            listOf(
                EventConfig.BOOT_COMPLETED, EventConfig.RINGER_NORMAL, EventConfig.RINGER_SILENT,
                EventConfig.RINGER_VIBRATE, EventConfig.DND_ON, EventConfig.DND_OFF,
                EventConfig.LOW_MEMORY, EventConfig.DOWNLOAD_COMPLETE
            ),
            categories["系统状态"]
        )
        assertEquals(
            listOf(
                EventConfig.APP_FOREGROUND, EventConfig.PACKAGE_ADDED,
                EventConfig.PACKAGE_UPDATED, EventConfig.PACKAGE_REMOVED
            ),
            categories["应用"]
        )
        assertTrue(EventConfig.USER_PRESENT in categories.getValue("屏幕 / 交互"))
    }

    @Test
    fun `未知事件labelOf原样返回`() {
        assertEquals("mystery", EventConfig.labelOf("mystery"))
    }

    @Test
    fun `debounceSec 序列化往返与缺省`() {
        // 新字段缺省 0；旧 configJson（无 debounceSec）解析不破坏
        val legacy = EventConfig.parse("""{"event":"power_connected"}""")
        assertEquals("power_connected", legacy?.event)
        assertEquals(0, legacy?.debounceSec)
        // 带值往返
        val json = EventConfig(event = "screen_on", debounceSec = 300).toJson()
        val parsed = EventConfig.parse(json)
        assertEquals("screen_on", parsed?.event)
        assertEquals(300, parsed?.debounceSec)
    }

    @Test
    fun `nfc_tag 事件已登记且过滤字段序列化往返`() {
        val categories = EventConfig.CATEGORIES.toMap()
        assertTrue(EventConfig.NFC_TAG in categories.getValue("通信"))
        assertEquals("NFC 标签", EventConfig.labelOf(EventConfig.NFC_TAG))
        // 过滤字段（tag_id / ndef_contains）带值往返
        val json = EventConfig(
            event = EventConfig.NFC_TAG, tagId = "04A1B2C3", ndefContains = "门禁"
        ).toJson()
        val parsed = EventConfig.parse(json)
        assertEquals(EventConfig.NFC_TAG, parsed?.event)
        assertEquals("04A1B2C3", parsed?.tagId)
        assertEquals("门禁", parsed?.ndefContains)
        // 旧 configJson（无新字段）解析不破坏，缺省空串=不过滤
        val legacy = EventConfig.parse("""{"event":"nfc_tag"}""")
        assertEquals("", legacy?.tagId)
        assertEquals("", legacy?.ndefContains)
    }
}
