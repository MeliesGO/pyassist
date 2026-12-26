package com.pyassist.engine.pybus

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * PyBus 命名管道（:py 进程内单例）：每个名字一条 ArrayBlockingQueue，容量 100 条。
 *
 * 背压策略：写满时 offer 带超时等待空位（Python 包装层以"短等待 + sleep 让出 GIL"轮询，
 * 总上限 5s，见 pybus.Pipe.write），超时仍满则返回失败（False），不无限阻塞、不丢已入队消息。
 * poll 同理：timeoutMs 内无数据返回 null，由包装层决定继续等（block=True）或直接返回 None。
 */
object PipeManager {

    private val pipes = ConcurrentHashMap<String, ArrayBlockingQueue<String>>()

    private fun queue(name: String): ArrayBlockingQueue<String> =
        pipes.getOrPut(name) { ArrayBlockingQueue(CAPACITY) }

    /** Python→Kotlin（经 PyBusBridge）：写入一条消息（payload 为 JSON 信封），等待空位至多 timeoutMs。 */
    fun offer(name: String, payload: String, timeoutMs: Long): Boolean = try {
        queue(name).offer(payload, timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    /** Python→Kotlin（经 PyBusBridge）：读取一条消息，等待至多 timeoutMs；超时/空队列返回 null。 */
    fun poll(name: String, timeoutMs: Long): String? = try {
        queue(name).poll(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    private const val CAPACITY = 100
}
