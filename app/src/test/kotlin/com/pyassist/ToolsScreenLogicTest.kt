package com.pyassist

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Phone
import com.pyassist.ui.tools.ToolItem
import com.pyassist.ui.tools.filterTools
import com.pyassist.ui.tools.recentsPush
import org.junit.Assert.assertEquals
import org.junit.Test

/** 工具页改造单测（方案 A）：搜索过滤 + 最近使用压栈（均纯函数）。 */
class ToolsScreenLogicTest {

    private val items = listOf(
        ToolItem("a", "设备管理", "添加/配对/管理已绑定设备", "g", Icons.Default.Phone),
        ToolItem("b", "向量记忆库", "Agent 长期记忆：查看 / 检索 / 清理", "g", Icons.Default.Info),
        ToolItem("c", "运行日志", "脚本/工作流/AI 任务的执行记录与输出", "g", Icons.Default.List)
    )

    @Test
    fun `搜索过滤（标题命中 副标题命中 忽略大小写 空词全量 无结果）`() {
        assertEquals(3, filterTools(items, "").size)                       // 空词全量
        assertEquals(3, filterTools(items, "  ").size)
        assertEquals(listOf("a"), filterTools(items, "设备").map { it.id })   // 标题命中
        assertEquals(listOf("b"), filterTools(items, "检索").map { it.id })   // 副标题命中
        assertEquals(listOf("b"), filterTools(items, "agent").map { it.id })  // 忽略大小写
        assertEquals(listOf("b"), filterTools(items, "AGENT").map { it.id })
        assertEquals(listOf("c"), filterTools(items, "ai 任务").map { it.id }) // 跨大小写中文混排
        assertEquals(emptyList<ToolItem>(), filterTools(items, "不存在的词").map { it.id })
    }

    @Test
    fun `最近使用压栈（去重 最新在前 截断 空表）`() {
        assertEquals(listOf("a"), recentsPush(emptyList(), "a"))
        assertEquals(listOf("b", "a"), recentsPush(listOf("a"), "b"))                    // 最新在前
        assertEquals(listOf("a", "b"), recentsPush(listOf("b", "a"), "a"))               // 去重提前
        assertEquals(
            listOf("e", "d", "c", "b"),
            recentsPush(listOf("d", "c", "b", "a"), "e")                                 // 截断到 4
        )
        assertEquals(listOf("x", "y"), recentsPush(listOf("y", "x"), "x", cap = 2))      // 自定义 cap
    }
}
