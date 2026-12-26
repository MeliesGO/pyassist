package com.pyassist.engine.pybus

import android.util.Log
import com.chaquo.python.PyObject
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * PyBus RPC 注册表（:py 进程内单例）：服务名 → Python 可调用对象。
 *
 * 调用模型（submit/await 两段式，规避"Python 线程在 Kotlin 里长阻塞持有 GIL"的死锁）：
 * 1. 调用方 submit：登记 requestId → 结果队列，派发到独立 RPC 线程池执行目标函数；
 * 2. 调用方 await 轮询取结果（Python 包装层在轮询间隙 sleep 让出 GIL，见 pybus.RPC.call）。
 * 目标函数在 RPC 派发线程执行（Kotlin→Python，GIL 自动获取），输出归属服务注册方脚本日志。
 * 超时由调用方包装层兜底（超时后结果迟到即丢弃）；派发线程池为 cached（支持嵌套调用，
 * 但嵌套成环仍会超时——已知限制）。
 */
object RPCRegistry {

    private data class Service(val func: PyObject, val ownerLogId: Long)

    private val services = ConcurrentHashMap<String, Service>()
    private val pending = ConcurrentHashMap<String, ArrayBlockingQueue<String>>()

    private val dispatcher = Executors.newCachedThreadPool { r ->
        Thread(r, "pybus-rpc").apply { isDaemon = true }
    }

    /** Python→Kotlin（经 PyBusBridge）：注册服务（同名覆盖）。 */
    fun register(name: String, func: PyObject, ownerLogId: Long) {
        services[name] = Service(func, ownerLogId)
    }

    /** Python→Kotlin（经 PyBusBridge）：发起一次调用，返回 requestId；结果（JSON 信封）经 await 取。 */
    fun submit(name: String, argsJson: String, kwargsJson: String): String {
        val requestId = UUID.randomUUID().toString()
        val resultQueue = ArrayBlockingQueue<String>(1)
        pending[requestId] = resultQueue
        val svc = services[name]
        if (svc == null) {
            resultQueue.offer(errorEnvelope("RPC 服务未注册: $name"))
            return requestId
        }
        dispatcher.execute {
            val result = try {
                PyBusRuntime.withAttribution(svc.ownerLogId) {
                    PyBusRuntime.pybus()
                        .callAttr("invoke_rpc", svc.func, argsJson, kwargsJson)
                        .toString()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "RPC 派发异常 name=$name", t)
                errorEnvelope("RPC 引擎异常: $t")
            }
            // 容量 1 必然成功；调用方已超时放弃时结果滞留队列直至被覆盖/进程结束（可忽略）
            resultQueue.offer(result)
        }
        return requestId
    }

    /** Python→Kotlin（经 PyBusBridge）：取结果，等待至多 timeoutMs；拿到结果后注销 requestId。 */
    fun await(requestId: String, timeoutMs: Long): String? {
        val queue = pending[requestId] ?: return null
        val result = try {
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
        if (result != null) pending.remove(requestId)
        return result
    }

    private fun errorEnvelope(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    private const val TAG = "RPCRegistry"
}
