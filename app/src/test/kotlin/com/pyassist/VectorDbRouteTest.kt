package com.pyassist

import com.pyassist.api.SpaceBinding
import com.pyassist.api.VectorDbApi
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VectorDbApi.parseBindings 绑定文件解析纯函数用例（SQLite 单库化后双库路由 routeTargets 已移除，仅保留绑定解析契约）。
 * 空间族规则必须与 VectorDbApi.isSemSpace、pyext/embedder.is_sem_space 严格一致（同一契约两端执行）。
 */
class VectorDbRouteTest {

    @Test
    fun parseBindings_tolerantRoundtrip() {
        val raw = """
            {"version":1,"libs":{"zvec_vdb_sem":1024},
             "spaces":{"shared:exam":{"backend":"cloud","model":"m","dims":1024,"lib":"zvec_vdb_sem"},
                       "webapp:x":{"backend":"local","model":"bge-small-zh-v1.5","dims":512,"lib":"zvec_vdb_sem_d512"},
                       "bad":{"backend":"cloud"},"junk":42}}
        """.trimIndent()
        val (libs, spaces) = VectorDbApi.parseBindings(raw)
        assertEquals(mapOf("zvec_vdb_sem" to 1024), libs)
        assertEquals(setOf("shared:exam", "webapp:x"), spaces.keys)  // 非法条目宽容跳过
        assertEquals(
            SpaceBinding("local", "bge-small-zh-v1.5", 512, "zvec_vdb_sem_d512"),
            spaces["webapp:x"]
        )
        assertEquals(
            SpaceBinding("cloud", "m", 1024, "zvec_vdb_sem"),
            spaces["shared:exam"]
        )
    }

    @Test
    fun parseBindings_emptyAndBroken() {
        val empty: Pair<Map<String, Int>, Map<String, SpaceBinding>> =
            emptyMap<String, Int>() to emptyMap()
        assertEquals(empty, VectorDbApi.parseBindings(null))
        assertEquals(empty, VectorDbApi.parseBindings(""))
        assertEquals(empty, VectorDbApi.parseBindings("{broken"))
    }
}
