package com.pyassist

import com.pyassist.trigger.watch.WatchHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WatchHttp 纯逻辑（JSON 顶层标量展平）用例；网络 fetch 不做单测（真机连网面）。 */
class WatchHttpTest {

    @Test
    fun `flatten JSON 顶层标量进谓词面`() {
        val m = WatchHttp.flatten("""{"price":499,"in_stock":true,"tags":[1,2],"meta":{"deep":1}}""")
        assertEquals("499", m["price"])
        assertEquals("true", m["in_stock"])
        // 嵌套结构不进谓词面
        assertTrue(!m.containsKey("tags") && !m.containsKey("meta"))
    }

    @Test
    fun `flatten 非 JSON 返回空 Map（body_head_body_sha 兜底）`() {
        assertTrue(WatchHttp.flatten("纯文本响应").isEmpty())
        assertTrue(WatchHttp.flatten("<html><body>x</body></html>").isEmpty())
        assertTrue(WatchHttp.flatten("{坏json").isEmpty())
        // 数组根包装后取不到顶层标量 → 空（不炸）
        assertTrue(WatchHttp.flatten("""[{"a":1}]""").isEmpty())
    }
}
