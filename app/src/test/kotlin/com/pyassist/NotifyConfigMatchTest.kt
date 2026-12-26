package com.pyassist

import com.pyassist.trigger.notify.NotifyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1+C2 通知触发：NotifyConfig 匹配契约——旧配置兼容（keyword 语义不变）、
 * 标题/正文分开 AND 匹配、正则模式（非法 fail-closed）、removed 标志序列化。
 */
class NotifyConfigMatchTest {

    @Test
    fun `旧配置JSON解析——新字段取默认值不破坏`() {
        val cfg = NotifyConfig.parse("""{"packages":["com.tencent.mm"],"keyword":"取件","minIntervalSec":30}""")
        assertEquals(listOf("com.tencent.mm"), cfg?.packages)
        assertEquals("取件", cfg?.keyword)
        assertEquals(30, cfg?.minIntervalSec)
        assertEquals("", cfg?.title)
        assertEquals("", cfg?.text)
        assertEquals(false, cfg?.regex)
        assertEquals(false, cfg?.removed)
    }

    @Test
    fun `keyword 旧语义——标题或正文包含即中`() {
        val cfg = NotifyConfig(keyword = "取件")
        assertTrue(cfg.matches("com.a", "您的取件码", "无"))
        assertTrue(cfg.matches("com.a", "无", "取件码 1234"))
        assertFalse(cfg.matches("com.a", "无", "无关内容"))
    }

    @Test
    fun `包名白名单过滤不变`() {
        val cfg = NotifyConfig(packages = listOf("com.a"), keyword = "x")
        assertFalse(cfg.matches("com.b", "x", ""))
        assertTrue(cfg.matches("com.a", "x", ""))
    }

    @Test
    fun `标题正文分开匹配——非空条件 AND`() {
        val cfg = NotifyConfig(title = "微信", text = "红包")
        assertFalse(cfg.matches("com.a", "微信", "普通消息")) // 标题中、正文不中
        assertFalse(cfg.matches("com.a", "其他", "红包"))     // 正文不中
        assertTrue(cfg.matches("com.a", "微信", "收到红包"))  // 全中
    }

    @Test
    fun `正则模式——合法表达式与多关键词OR`() {
        val cfg = NotifyConfig(title = "验证码|校验码", regex = true)
        assertTrue(cfg.matches("com.a", "您的验证码", ""))
        assertTrue(cfg.matches("com.a", "校验码提醒", ""))
        assertFalse(cfg.matches("com.a", "验证 码", ""))
    }

    @Test
    fun `正则模式——非法表达式 fail-closed 不匹配`() {
        val cfg = NotifyConfig(title = "[非法", regex = true)
        assertFalse(cfg.matches("com.a", "任意标题", ""))
    }

    @Test
    fun `regex=true 时 keyword 仍为普通包含`() {
        val cfg = NotifyConfig(keyword = "a.b", regex = true)
        // "a.b" 作为包含匹配按字面点号处理，"axb" 不中；"a.b" 字面才中
        assertFalse(cfg.matches("com.a", "axb", ""))
        assertTrue(cfg.matches("com.a", "a.b 文件", ""))
    }

    @Test
    fun `removed 标志序列化往返`() {
        val json = NotifyConfig(packages = listOf("com.x"), removed = true, minIntervalSec = 5).toJson()
        val parsed = NotifyConfig.parse(json)
        assertEquals(true, parsed?.removed)
        assertEquals(listOf("com.x"), parsed?.packages)
        assertEquals(5, parsed?.minIntervalSec)
    }

    @Test
    fun `空串与非法JSON返回null`() {
        assertNull(NotifyConfig.parse(""))
        assertNull(NotifyConfig.parse("not-json"))
    }
}
