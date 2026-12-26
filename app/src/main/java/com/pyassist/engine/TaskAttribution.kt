package com.pyassist.engine

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * internal: 通道输出归属（评审 A1 修复：单槽 → 按任务上下文）。
 *
 * 旧实现用全局单槽 activeInternalLogId 给 agent 守护线程输出定归属：五路 internal: 并发入口
 * （聊天/反思/目标/蒸馏/MCP run_task/agenttask）互相改写槽位——聊天流式写进别人日志，
 * 先结束方 finally 清槽后另一方输出蒸发（聊天页"流式冻结/答案错乱"的总根）。
 *
 * 现模型：Python 侧 pyext.taskctx 把 runner.run_internal 的 logId 登记为任务上下文（TLS），
 * 派生守护线程（agent-task / agent-delegate）入口经 [bindThread] 注册「本线程 → logId」；
 * PythonExecutor.outputCallback 按 [resolveLogId] 优先级路由，并发任务各自归属、互不击穿。
 * 无任务上下文的传统脚本输出行为不变（执行线程 ThreadLocal 归属；未注册守护线程输出按既有语义丢弃）。
 *
 * 双端契约向量：tools/tests/vectors/output_attribution.json
 * （Python test_output_attribution.py / Kotlin OutputAttributionTest 同文件驱动）。
 */
class TaskAttribution {

    /** 任务守护线程 id → 归属 logId（线程出口 unbindThread 注销，不泄漏）。 */
    private val byThread = ConcurrentHashMap<Long, Long>()

    /** Python→Kotlin（pyext.taskctx.bind_thread）：守护线程入口注册本线程归属。 */
    fun bindThread(logId: Long) {
        if (logId > 0) byThread[Thread.currentThread().id] = logId
    }

    /** Python→Kotlin（pyext.taskctx.unbind_thread）：守护线程出口注销本线程归属。 */
    fun unbindThread() {
        byThread.remove(Thread.currentThread().id)
    }

    /** 当前线程已注册的归属 logId；未注册返回 null。 */
    fun currentThreadLogId(): Long? = byThread[Thread.currentThread().id]

    companion object {
        /**
         * 归属路由（纯函数）：执行线程 ThreadLocal 优先（print 与脚本同线程的既有语义，
         * 含 PyBus withAttribution 的临时切换），任务守护线程注册表其次，都无 → NO_LOG 丢弃。
         */
        fun resolveLogId(executorLogId: Long?, taskThreadLogId: Long?): Long =
            if (executorLogId != null && executorLogId > 0) executorLogId
            else taskThreadLogId?.takeIf { it > 0 } ?: PythonExecutor.NO_LOG

        /**
         * 事件归属守卫（纯函数，消费端二道防线）：__PA__ 事件带 log 字段时只接受本任务事件；
         * 无 log 字段（旧发射端/本地生成动作行）放行。expectedLogId ≤ 0 表示调用方不做归属检查。
         */
        fun eventMatchesLog(obj: JSONObject, expectedLogId: Long): Boolean {
            if (expectedLogId <= 0) return true
            val ev = obj.optLong("log", 0L)
            return ev <= 0L || ev == expectedLogId
        }
    }
}
