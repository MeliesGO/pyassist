package com.pyassist

import com.pyassist.engine.PythonExecutor
import com.pyassist.engine.TaskAttribution
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** internal: 通道输出归属（评审 A1：单槽 → 按任务上下文）纯逻辑单测。
 *  契约向量 tools/tests/vectors/output_attribution.json 驱动 resolve/event_guard 断言；
 *  Python 侧 test_output_attribution.py 同文件校验传播/发射形状——改动归属协议必须同步
 *  向量文件与双端用例（docs/核心链路加固方案.md；加载路径先例 LineProtocolVectorTest）。 */
class OutputAttributionTest {

    private val vectorFile get() = java.io.File("../tools/tests/vectors/output_attribution.json")

    // ─── resolveLogId 归属路由（向量驱动） ───

    @Test
    fun resolveMatchesContractVector() {
        assertTrue("契约向量文件不存在：${vectorFile.absolutePath}", vectorFile.isFile)
        val vec = org.json.JSONObject(vectorFile.readText())
        val cases = vec.getJSONArray("resolve")
        assertTrue("resolve 用例不能为空", cases.length() >= 3)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val executorLogId = if (c.isNull("executor_log_id")) null else c.getLong("executor_log_id")
            val taskThreadLogId = if (c.isNull("task_thread_log_id")) null else c.getLong("task_thread_log_id")
            assertEquals(
                c.getString("name"), c.getLong("expect"),
                TaskAttribution.resolveLogId(executorLogId, taskThreadLogId)
            )
        }
    }

    @Test
    fun resolvePrecedenceAndDrop() {
        // 执行线程 ThreadLocal 权威（print 与脚本同线程的既有语义）
        assertEquals(101L, TaskAttribution.resolveLogId(101L, 202L))
        assertEquals(101L, TaskAttribution.resolveLogId(101L, null))
        // 守护线程走注册表（agent-task/agent-delegate 透传）
        assertEquals(202L, TaskAttribution.resolveLogId(null, 202L))
        // 都无归属 → NO_LOG 丢弃（旧路径行为不变）
        assertEquals(PythonExecutor.NO_LOG, TaskAttribution.resolveLogId(null, null))
        // 非法值（0/负）不当有效归属
        assertEquals(PythonExecutor.NO_LOG, TaskAttribution.resolveLogId(0L, 0L))
        assertEquals(PythonExecutor.NO_LOG, TaskAttribution.resolveLogId(null, -1L))
    }

    // ─── eventMatchesLog 消费端守卫（向量驱动） ───

    @Test
    fun eventGuardMatchesContractVector() {
        val vec = org.json.JSONObject(vectorFile.readText())
        val cases = vec.getJSONArray("event_guard")
        assertTrue("event_guard 用例不能为空", cases.length() >= 4)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(
                c.getString("name"), c.getBoolean("expect_accept"),
                TaskAttribution.eventMatchesLog(c.getJSONObject("event"), c.getLong("expected_log_id"))
            )
        }
    }

    @Test
    fun eventGuardSemantics() {
        // 本任务事件放行
        assertTrue(TaskAttribution.eventMatchesLog(JSONObject("""{"type":"say","log":7}"""), 7L))
        // 别的任务事件拒收（并发 internal: 分流）
        assertFalse(TaskAttribution.eventMatchesLog(JSONObject("""{"type":"stream","log":8}"""), 7L))
        // 无 log 字段（旧发射端/本地动作行）放行
        assertTrue(TaskAttribution.eventMatchesLog(JSONObject("""{"type":"say"}"""), 7L))
        // expectedLogId<=0 = 不做归属检查
        assertTrue(TaskAttribution.eventMatchesLog(JSONObject("""{"type":"say","log":8}"""), 0L))
    }

    // ─── TaskAttribution 线程注册表 ───

    @Test
    fun registryBindResolveUnbind() {
        val attr = TaskAttribution()
        assertNull(attr.currentThreadLogId())
        attr.bindThread(42L)
        assertEquals(42L, attr.currentThreadLogId())
        attr.unbindThread()
        assertNull(attr.currentThreadLogId())
        // 非正 logId 不注册（防御）
        attr.bindThread(0L)
        assertNull(attr.currentThreadLogId())
    }

    @Test
    fun registryIsolatesConcurrentTaskThreads() {
        // A1 核心场景复刻：两路 internal: 任务的守护线程各自注册，互不击穿
        val attr = TaskAttribution()
        val ready = CountDownLatch(2)
        val done = CountDownLatch(2)
        val observed = arrayOfNulls<Long>(2)
        fun worker(idx: Int, logId: Long) = Thread {
            attr.bindThread(logId)
            ready.countDown()
            assertTrue(ready.await(2, TimeUnit.SECONDS))  // 两线程都注册完再读
            observed[idx] = attr.currentThreadLogId()
            attr.unbindThread()
            done.countDown()
        }
        val t1 = worker(0, 101L)
        val t2 = worker(1, 202L)
        t1.start(); t2.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(101L, observed[0])
        assertEquals(202L, observed[1])
        // 双方都注销后表干净（不泄漏）
        assertNull(attr.currentThreadLogId())
    }

    @Test
    fun vectorWellFormed() {
        val vec = org.json.JSONObject(vectorFile.readText())
        assertTrue(vec.getJSONArray("propagation_rules").length() >= 4)
        val cases = vec.getJSONArray("resolve")
        for (i in 0 until cases.length()) {
            assertTrue(cases.getJSONObject(i).has("name"))
            assertTrue(cases.getJSONObject(i).has("expect"))
        }
    }
}
