package com.pyassist

import com.pyassist.data.Persona
import com.pyassist.data.PersonaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PersonaStore（data/PersonaStore.kt）纯逻辑单测：播种幂等（seedPlan）/ 内置拒删（deletable）/
 * 当前与会话人格的失效回落（resolveCurrent/resolveSession）。
 * SharedPreferences 与 Room 本体依赖 Android 运行时（无 Robolectric），判定逻辑全部落在
 * 纯函数上直测（形态照 NetTokenStoreTest/TimeMachineStoreTest）。
 */
class PersonaStoreTest {

    private val edith = PersonaStore.PRESETS[0]
    private val toolMan = PersonaStore.PRESETS[1]
    private val userCard = Persona(9L, "自建卡", "🐱", "一句话", "人设", "你好", "", false)
    private val all = PersonaStore.PRESETS + userCard

    // ─── 预置卡形态 ───

    @Test
    fun `预置卡三张全内置 伊迪丝 id 钉死 1`() {
        assertEquals(3, PersonaStore.PRESETS.size)
        assertTrue(PersonaStore.PRESETS.all { it.builtin })
        assertEquals(listOf(1L, 2L, 3L), PersonaStore.PRESETS.map { it.id })
        assertEquals(PersonaStore.PRESET_EDITH_ID, PersonaStore.PRESETS[0].id)
        // 契约：伊迪丝带现有音色描述，另两张 ttsVoice 留空
        assertTrue(edith.ttsVoice.isNotEmpty())
        assertTrue(PersonaStore.PRESETS[1].ttsVoice.isEmpty())
        assertTrue(PersonaStore.PRESETS[2].ttsVoice.isEmpty())
    }

    // ─── seedPlan：播种幂等 ───

    @Test
    fun `空库播种计划返回全部预置卡`() {
        assertEquals(PersonaStore.PRESETS, PersonaStore.seedPlan(emptySet()))
    }

    @Test
    fun `播种幂等 二次播种为空不覆盖已改内容`() {
        val afterFirst = PersonaStore.seedPlan(emptySet()).map { it.id }.toSet()
        assertTrue(PersonaStore.seedPlan(afterFirst).isEmpty())
    }

    @Test
    fun `播种计划只补缺位的预置卡`() {
        assertEquals(listOf(2L), PersonaStore.seedPlan(setOf(1L, 3L)).map { it.id })
    }

    // ─── deletable：内置拒删 ───

    @Test
    fun `内置卡一律拒删`() {
        PersonaStore.PRESETS.forEach { assertFalse(PersonaStore.deletable(it)) }
    }

    @Test
    fun `用户卡可删 不存在的卡安全拒删`() {
        assertTrue(PersonaStore.deletable(userCard))
        assertFalse(PersonaStore.deletable(null))
    }

    // ─── resolveCurrent：无/失效回落内置伊迪丝 ───

    @Test
    fun `当前人格命中有效 id`() {
        assertEquals(userCard, PersonaStore.resolveCurrent(9L, all))
        assertEquals(toolMan, PersonaStore.resolveCurrent(2L, all))
    }

    @Test
    fun `当前人格 id 为零或失效回落伊迪丝`() {
        assertEquals(edith, PersonaStore.resolveCurrent(0L, all))
        assertEquals(edith, PersonaStore.resolveCurrent(999L, all))
    }

    @Test
    fun `库异常空兜底预置常量伊迪丝`() {
        assertEquals(edith, PersonaStore.resolveCurrent(0L, emptyList()))
    }

    @Test
    fun `伊迪丝行缺失时回落其他内置卡而非用户卡`() {
        val noEdith = listOf(toolMan, userCard)
        assertEquals(toolMan, PersonaStore.resolveCurrent(999L, noEdith))
    }

    // ─── resolveSession：会话锁定优先，未绑定/失效回落全局当前 ───

    @Test
    fun `会话绑定人格优先于全局当前`() {
        assertEquals(toolMan, PersonaStore.resolveSession(2L, 9L, all))
    }

    @Test
    fun `会话未绑定或绑定失效回落全局当前`() {
        assertEquals(userCard, PersonaStore.resolveSession(0L, 9L, all))
        // 会话绑定的卡已被删（id 不在库）→ 回落全局当前
        assertEquals(userCard, PersonaStore.resolveSession(42L, 9L, all))
    }

    @Test
    fun `会话与全局都失效一路回落到伊迪丝`() {
        assertEquals(edith, PersonaStore.resolveSession(42L, 999L, all))
        assertEquals(edith, PersonaStore.resolveSession(0L, 0L, emptyList()))
    }
}
