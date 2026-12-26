package com.pyassist

import com.pyassist.engine.ExecutionCancelPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 任务级取消契约（Phase 1）Kotlin 侧消费：向量驱动终态归一 + 双端源码接线守卫。
 *  Python 侧 test_cancel_token.py 同文件校验协议常量与运行行为。 */
class CancelContractTest {

    private val vectorFile get() = File("../tools/tests/vectors/task_cancel.json")

    private fun vector(): JSONObject {
        assertTrue("契约向量文件不存在：${vectorFile.absolutePath}", vectorFile.isFile)
        return JSONObject(vectorFile.readText())
    }

    @Test
    fun `status normalization matches contract vector`() {
        val cases = vector().getJSONArray("status_normalization")
        assertTrue(cases.length() >= 4)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(
                c.getString("name"),
                c.getString("expect"),
                ExecutionCancelPolicy.normalizeTerminalStatus(
                    c.getString("raw"),
                    c.getBoolean("manualStop"),
                    c.getBoolean("timedOut")
                )
            )
        }
    }

    @Test
    fun `protocol constants match contract vector`() {
        val p = vector().getJSONObject("protocol")
        assertEquals(p.getInt("grace_ms").toLong(), ExecutionCancelPolicy.GRACE_MS)
        assertEquals(p.getString("cancelled_error"), ExecutionCancelPolicy.CANCELLED_ERROR)
        assertEquals(p.getJSONObject("reasons").getString("user"), ExecutionCancelPolicy.REASON_USER)
        assertEquals(p.getJSONObject("reasons").getString("timeout"), ExecutionCancelPolicy.REASON_TIMEOUT)
        assertEquals(p.getJSONObject("reasons").getString("stop_all"), ExecutionCancelPolicy.REASON_STOP_ALL)
    }

    @Test
    fun `normal path never force kills py and forced stop is single explicit fallback`() {
        val bus = File("../app/src/main/java/com/pyassist/engine/ExecutionBus.kt").readText()
        val svc = File("../app/src/main/java/com/pyassist/engine/PythonService.kt").readText()
        val executor = File("../app/src/main/java/com/pyassist/engine/PythonExecutor.kt").readText()
        val ops = File("../app/src/main/java/com/pyassist/engine/ExecutionOpsService.kt").readText()
        // 任务级取消消息接线
        assertTrue(bus.contains("MSG_CANCEL_EXECUTION = 15"))
        assertTrue(bus.contains("requestTaskCancel(logId, ExecutionCancelPolicy.REASON_TIMEOUT)"))
        assertTrue(bus.contains("requestTaskCancel(logId, ExecutionCancelPolicy.REASON_USER)"))
        assertTrue(bus.contains("requestTaskCancel(it, ExecutionCancelPolicy.REASON_STOP_ALL)"))
        assertTrue(bus.contains("normalizeTerminalStatus(rawStatus, manual, timedOut)"))
        assertTrue(svc.contains("MSG_CANCEL_EXECUTION ->"))
        assertTrue(svc.contains("cancelAllActive(ExecutionCancelPolicy.REASON_STOP_ALL)"))
        // MSG_STOP 强杀仅在宽限期兜底（sendStop 唯一调用点）
        val beforeRequest = bus.substringBefore("private fun requestTaskCancel")
        assertTrue("正常路径不得 sendStop()", !beforeRequest.contains("sendStop()"))
        assertEquals("sendStop 单点兜底调用", 1, Regex("sendStop\\(\\)").findAll(bus).count() - 1)
        // PythonService 唯一 kill 出口
        assertEquals(1, Regex("Process\\.killProcess\\(").findAll(svc).count())
        // PythonExecutor 独立控制通道调 taskctx.cancel
        assertTrue(executor.contains("pyext.taskctx"))
        assertTrue(executor.contains("callAttr(\"cancel\", logId)"))
        assertTrue(executor.contains("STATUS_CANCELED"))
        // stopExecution 幂等（:py 侧 stop_execution 工具/延迟到达不报错）
        assertTrue(ops.contains("alreadyStopped"))
    }
}
