package com.pyassist

import com.pyassist.ui.panel.PanelStateMerge
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** PanelStateMerge 合并写回归：在「已含 JSON 串值」的状态文件上再合并新键（3D 天气 weather_days 静默丢失案）。 */
class PanelStateMergeCaseTest {

    @Test
    fun `已含 JSON 串值的文件可再合并新键且不丢旧键`() {
        val dir = createTempDir()
        val f = File(dir, "webapp_t.json")
        f.writeText("""{"values":{"weather_raw":"{\"days\": [1]}"},"log":[],"data":{}}""".trimIndent())

        PanelStateMerge.mergeValues(dir, "webapp_t", mapOf("weather_days" to "[{\"date\":\"x\"}]"))

        val values = com.pyassist.webapp.WebAppStore.readStateValues(f)
        assertEquals("[{\"date\":\"x\"}]", values["weather_days"])   // 新键在
        assertEquals("{\"days\": [1]}", values["weather_raw"])        // 旧键不丢、不烂
    }

    @Test
    fun `文件不存在时合并即创建`() {
        val dir = createTempDir()
        PanelStateMerge.mergeValues(dir, "webapp_new", mapOf("k" to "v"))
        assertEquals("v", com.pyassist.webapp.WebAppStore.readStateValues(File(dir, "webapp_new.json"))["k"])
    }
}
