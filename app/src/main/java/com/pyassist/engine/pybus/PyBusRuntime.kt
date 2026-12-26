package com.pyassist.engine.pybus

import com.chaquo.python.Python
import com.chaquo.python.PyObject
import com.pyassist.engine.PythonExecutor

/**
 * PyBus 运行时共享件：输出归属 ThreadLocal（PythonExecutor.init 注入一次）与 pybus Python 模块访问。
 *
 * 归属模型：print 与 OutputCallback 在同一 OS 线程，PythonExecutor.currentLogId 记录执行线程的 logId；
 * Bus/State 的订阅回调在发布方线程同步执行、RPC 函数在派发线程执行，这些跨线程触发点用
 * [withAttribution] 临时切换归属，使回调里的 print 记入订阅方/服务方脚本的日志。
 */
object PyBusRuntime {

    @Volatile
    private var attribution: ThreadLocal<Long>? = null

    /** 由 PyBusBridge 构造时调用一次（引擎 init 阶段）。 */
    fun init(attr: ThreadLocal<Long>) {
        attribution = attr
    }

    /** 当前线程归属的 logId；非执行线程（如脚本自建 threading.Thread）返回 NO_LOG。 */
    fun currentLogId(): Long = attribution?.get() ?: PythonExecutor.NO_LOG

    /** 以 [logId] 为输出归属执行 [block]，结束后恢复原值（无原值则 remove）。 */
    fun <T> withAttribution(logId: Long, block: () -> T): T {
        val tl = attribution ?: return block()
        val prev = tl.get()
        tl.set(logId)
        try {
            return block()
        } finally {
            if (prev == null) tl.remove() else tl.set(prev)
        }
    }

    /** Kotlin→Python：取 pybus 模块（模块内 invoke_* 帮助函数完成 JSON 解包 → 调用 → 结果打包）。 */
    fun pybus(): PyObject = Python.getInstance().getModule("pybus")
}
