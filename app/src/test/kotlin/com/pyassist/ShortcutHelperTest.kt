package com.pyassist

import com.pyassist.trigger.manual.ShortcutHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 桌面快捷方式助手单测：深链 URI 构造（纯函数）。
 *  注：emoji 图标位图（emojiIcon）走 android.graphics Canvas/Paint，JVM 单测覆盖不了，真机自检。 */
class ShortcutHelperTest {

    @Test
    fun `webapp 深链构造（中文与特殊字符正确编码）`() {
        assertEquals("pyassist://webapp/weather", ShortcutHelper.webappDeepLink("weather"))
        assertEquals("pyassist://webapp/3D%E5%A4%A9%E6%B0%94%E7%A4%BA%E4%BE%8B",
            ShortcutHelper.webappDeepLink("3D天气示例"))
        // URLEncoder 的 form 语义会把空格编成 '+'，path 段里不解码——必须修成 %20（契约钉死）
        assertEquals("pyassist://webapp/my%20app", ShortcutHelper.webappDeepLink("my app"))
        assertTrue(ShortcutHelper.webappDeepLink("x").startsWith("pyassist://webapp/"))
    }

    @Test
    fun `webapp shortcut id 契约（删除级联靠同一 id）`() {
        assertEquals("webapp_天气", ShortcutHelper.shortcutIdForWebapp("天气"))
        assertEquals("script_7", ShortcutHelper.shortcutId(7))
    }
}
