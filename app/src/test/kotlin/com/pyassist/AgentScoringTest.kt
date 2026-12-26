package com.pyassist

import com.pyassist.data.AgentScoring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AgentScoring 生命周期过滤与反馈权重口径（与 pyext/memdb._meta_state 同构）。 */
class AgentScoringTest {

    @Test
    fun isActive_default_and_active() {
        assertTrue(AgentScoring.isActive(null))
        assertTrue(AgentScoring.isActive(""))
        assertTrue(AgentScoring.isActive("{}"))
        assertTrue(AgentScoring.isActive("""{"status":"active"}"""))
        assertTrue(AgentScoring.isActive("""{"status":" ACTIVE "}"""))
    }

    @Test
    fun isActive_expired_and_superseded() {
        assertFalse(AgentScoring.isActive("""{"status":"expired","valid_to":1}"""))
        assertFalse(AgentScoring.isActive("""{"status":"superseded","superseded_by":2}"""))
        assertFalse(AgentScoring.isActive("""{"status":"SUPERSEDED"}"""))
    }

    @Test
    fun isActive_bad_json_counts_active() {
        assertTrue(AgentScoring.isActive("not-json"))
        assertTrue(AgentScoring.isActive("[1,2]"))
        assertTrue(AgentScoring.isActive("""{"status":123}"""))
    }

    @Test
    fun metaAdj_parity_with_python() {
        assertEquals(0.0, AgentScoring.metaAdj(null), 1e-9)
        assertEquals(0.05, AgentScoring.metaAdj("""{"completed":true}"""), 1e-9)
        assertEquals(-0.05, AgentScoring.metaAdj("""{"completed":false}"""), 1e-9)
        assertEquals(0.45, AgentScoring.metaAdj("""{"completed":true,"user_adj":0.9}"""), 1e-9)
        assertEquals(-0.45, AgentScoring.metaAdj("""{"completed":false,"user_adj":-0.9}"""), 1e-9)
        assertEquals(0.0, AgentScoring.metaAdj("bad-json"), 1e-9)
    }
}
