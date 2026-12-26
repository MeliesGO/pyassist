package com.pyassist.engine.pybus

import android.util.Log
import com.chaquo.python.PyObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PyBus 发布/订阅注册表（:py 进程内单例）：ConcurrentHashMap<String, MutableList<订阅者>> 存订阅者。
 *
 * emit 在发布方脚本线程同步遍历回调（Kotlin→Python 调用；Chaquopy 16 每次 callAttr 自动获取/释放
 * GIL，发布方线程本已持有 GIL 时可重入）。单回调异常隔离（记 logcat 后继续），不中断其他订阅者。
 * ⚠️ 文档外决策：规格中 emit 的 qos 参数仅接收不启用语义（无持久化/重投），0/1 行为一致。
 */
object PyBusManager {

    /** 订阅者：callback 为 Python 可调用对象；token 供 off 精确移除；ownerLogId 为注册时脚本的日志 id（输出归属用）。 */
    data class Subscriber(val token: String, val callback: PyObject, val ownerLogId: Long)

    /** topic → 订阅者列表；CopyOnWriteArrayList 保证 emit 遍历与 on/off 并发安全。 */
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<Subscriber>>()

    /** Python→Kotlin（经 PyBusBridge）：订阅 topic。 */
    fun on(topic: String, token: String, callback: PyObject, ownerLogId: Long) {
        subscribers.getOrPut(topic) { CopyOnWriteArrayList() }
            .add(Subscriber(token, callback, ownerLogId))
    }

    /** Python→Kotlin（经 PyBusBridge）：退订；token 为 null 时移除该 topic 的全部订阅。 */
    fun off(topic: String, token: String?) {
        if (token == null) {
            subscribers.remove(topic)
            return
        }
        subscribers[topic]?.removeAll { it.token == token }
    }

    /** Python→Kotlin（经 PyBusBridge）：发布消息；dataJson 为 JSON 字符串，回调收到解包后的 dict。 */
    fun emit(topic: String, dataJson: String, qos: Int) {
        val list = subscribers[topic] ?: return
        list.forEach { sub ->
            try {
                PyBusRuntime.withAttribution(sub.ownerLogId) {
                    PyBusRuntime.pybus().callAttr("invoke_callback", sub.callback, dataJson)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Bus 订阅回调异常已隔离 topic=$topic token=${sub.token}", t)
            }
        }
    }

    private const val TAG = "PyBusManager"
}
