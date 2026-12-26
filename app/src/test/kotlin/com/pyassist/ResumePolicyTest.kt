package com.pyassist

import com.pyassist.data.LogRepository
import com.pyassist.engine.ResumePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 长任务 checkpoint/续跑协议——续跑判定纯逻辑（docs/核心链路加固方案.md，
 * 向量 tools/tests/vectors/resume_chain.json 对拍 tools/tests/test_resume_contract.py）。
 * 该不该续：超时（TIMEOUT）且 有未完成 checkpoint 且 未手动停 且 下一段未达上限。
 */
class ResumePolicyTest {

    @Test
    fun `timeout with checkpoint resumes`() {
        assertTrue(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, hasCheckpoint = true, manualStop = false, seg = 0))
        assertTrue(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, hasCheckpoint = true, manualStop = false, seg = 5))
    }

    @Test
    fun `non-timeout terminal never resumes`() {
        // 手动停止/正常失败/成功均不续跑（手动 STOP 落 KILLED）
        for (s in listOf(LogRepository.STATUS_KILLED, LogRepository.STATUS_FAILED, LogRepository.STATUS_SUCCESS, LogRepository.STATUS_RUNNING)) {
            assertFalse(s, ResumePolicy.shouldResume(s, hasCheckpoint = true, manualStop = false, seg = 0))
        }
    }

    @Test
    fun `timeout without checkpoint does not resume`() {
        // 没写过 checkpoint 或已 checkpoint_done() 清除 → 普通超时，不续跑
        assertFalse(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, hasCheckpoint = false, manualStop = false, seg = 0))
    }

    @Test
    fun `manual stop never resumes even on timeout race`() {
        // 竞态：超时已判定但用户抢先按停 → 仍不续跑
        assertFalse(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, hasCheckpoint = true, manualStop = true, seg = 0))
    }

    @Test
    fun `segment cap stops the chain`() {
        // 段序号 0 起，共 MAX_SEGMENTS 段：seg=MAX-2 → 续第 MAX 段（允许）；seg=MAX-1 → 不续（置 FAILED）
        assertTrue(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, true, false, ResumePolicy.MAX_SEGMENTS - 2))
        assertFalse(ResumePolicy.shouldResume(LogRepository.STATUS_TIMEOUT, true, false, ResumePolicy.MAX_SEGMENTS - 1))
        assertEquals(20, ResumePolicy.MAX_SEGMENTS)
    }

    @Test
    fun `segOf parses and defaults`() {
        assertEquals(0, ResumePolicy.segOf(emptyMap()))
        assertEquals(0, ResumePolicy.segOf(mapOf(ResumePolicy.EXTRA_RESUME_SEG to "abc")))
        assertEquals(0, ResumePolicy.segOf(mapOf(ResumePolicy.EXTRA_RESUME_SEG to "-3")))
        assertEquals(7, ResumePolicy.segOf(mapOf(ResumePolicy.EXTRA_RESUME_SEG to "7")))
    }

    @Test
    fun `resumeExtras inherits original and overrides resume keys`() {
        val original = mapOf("event" to "boot", "resume" to "0", "resume_seg" to "2", "resume_chain" to "old")
        val out = ResumePolicy.resumeExtras(original, "chain-x", seg = 2)
        // 原触发器 extras 全部继承
        assertEquals("boot", out["event"])
        // 续跑三键覆盖：下一段 seg=3、链 id 继承
        assertEquals("1", out[ResumePolicy.EXTRA_RESUME])
        assertEquals("3", out[ResumePolicy.EXTRA_RESUME_SEG])
        assertEquals("chain-x", out[ResumePolicy.EXTRA_RESUME_CHAIN])
        // 键名契约（与 pyassist 文档/向量一致，漂移即红）
        assertEquals("resume", ResumePolicy.EXTRA_RESUME)
        assertEquals("resume_seg", ResumePolicy.EXTRA_RESUME_SEG)
        assertEquals("resume_chain", ResumePolicy.EXTRA_RESUME_CHAIN)
    }
}
