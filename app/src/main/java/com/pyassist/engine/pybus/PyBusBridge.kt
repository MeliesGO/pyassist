package com.pyassist.engine.pybus

import android.content.Context
import com.chaquo.python.PyObject

/**
 * Python→Kotlin：PyBus 桥接对象，由 PythonExecutor.init 阶段创建并经 pybus.set_bridge 注入
 * Python（参照 api/PyAssistBridge 的注入模式），pybus.py 薄包装层调它完成 Bus/State/Pipe/RPC 操作。
 *
 * 所有方法运行在调用方脚本所在的执行池线程（Chaquopy 线程纪律：非主线程）；
 * 方法签名只用 str/int/long/bool/double/PyObject，复合数据一律 JSON 字符串过界。
 * 注册类方法在此捕获调用线程的 logId（订阅者/服务方输出归属），故禁止在非执行线程注册。
 */
class PyBusBridge(context: Context, logAttribution: ThreadLocal<Long>) {

    init {
        PyBusRuntime.init(logAttribution)
        StateManager.init(context.applicationContext)
    }

    // ---- Bus ----
    fun busOn(topic: String, token: String, callback: PyObject) =
        PyBusManager.on(topic, token, callback, PyBusRuntime.currentLogId())

    fun busOff(topic: String, token: String?) = PyBusManager.off(topic, token)

    fun busEmit(topic: String, dataJson: String, qos: Int) = PyBusManager.emit(topic, dataJson, qos)

    // ---- State ----
    fun stateGet(key: String): String? = StateManager.get(key)

    fun stateSet(key: String, valueJson: String, persist: Boolean, ttlSec: Double) =
        StateManager.set(key, valueJson, persist, ttlSec)

    fun stateOnChange(key: String, callback: PyObject) =
        StateManager.onChange(key, callback, PyBusRuntime.currentLogId())

    // ---- Pipe ----
    fun pipeOffer(name: String, payload: String, timeoutMs: Long): Boolean =
        PipeManager.offer(name, payload, timeoutMs)

    fun pipePoll(name: String, timeoutMs: Long): String? = PipeManager.poll(name, timeoutMs)

    // ---- RPC ----
    fun rpcRegister(name: String, func: PyObject) =
        RPCRegistry.register(name, func, PyBusRuntime.currentLogId())

    fun rpcSubmit(name: String, argsJson: String, kwargsJson: String): String =
        RPCRegistry.submit(name, argsJson, kwargsJson)

    fun rpcAwait(requestId: String, timeoutMs: Long): String? = RPCRegistry.await(requestId, timeoutMs)
}
