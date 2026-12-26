package com.pyassist

import com.pyassist.ui.panel.PanelStateMerge
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * PanelStateMerge（小组件等面板页外调用方的状态合并写）：
 * 文件不存在时创建写入；已有时合并保留旧键与 values 外根字段；产物是标准 JSON 且值正确；
 * 空参数无操作不建文件。
 * 注：验证侧用 kotlinx-serialization 解析——org.json 在本地单测是 android.jar 桩（not mocked），
 * 不加依赖的约束下无法使用；产物为标准 JSON，设备端 org.json 解析等价。
 */
class PanelStateMergeTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private fun valuesOf(f: File) =
        Json.parseToJsonElement(f.readText()).jsonObject.getValue("values").jsonObject

    @Test
    fun `mergeValues creates state file when missing`() {
        val dir = tmp.newFolder("panel_state")
        PanelStateMerge.mergeValues(dir, "p1", mapOf("light" to "true"))
        val f = File(dir, "p1.json")
        assertTrue("状态文件应被创建", f.exists())
        assertEquals("true", valuesOf(f).getValue("light").jsonPrimitive.content)
    }

    @Test
    fun `mergeValues merges into existing file and keeps old keys`() {
        val dir = tmp.newFolder("panel_state")
        File(dir, "p1.json").writeText("""{"values":{"a":"1","b":"old"},"other":"keep"}""")
        PanelStateMerge.mergeValues(dir, "p1", mapOf("b" to "new", "c" to "3"))
        val f = File(dir, "p1.json")
        val root = Json.parseToJsonElement(f.readText()).jsonObject
        val values = root.getValue("values").jsonObject
        assertEquals("旧键 a 应保留", "1", values.getValue("a").jsonPrimitive.content)
        assertEquals("同键 b 应被覆盖", "new", values.getValue("b").jsonPrimitive.content)
        assertEquals("新键 c 应并入", "3", values.getValue("c").jsonPrimitive.content)
        assertEquals("values 之外的根字段应原样保留", "keep", root.getValue("other").jsonPrimitive.content)
        // 原子写完成后 tmp 不残留（已 rename）
        assertFalse(File(dir, "p1.json.tmp").exists())
    }

    @Test
    fun `mergeValues blank panelId or empty values does nothing`() {
        val dir = tmp.newFolder("panel_state")
        PanelStateMerge.mergeValues(dir, "", mapOf("a" to "1"))
        PanelStateMerge.mergeValues(dir, "p1", emptyMap())
        assertTrue("空参数不应创建任何文件（含 .lock）", dir.list().isNullOrEmpty())
    }
}
