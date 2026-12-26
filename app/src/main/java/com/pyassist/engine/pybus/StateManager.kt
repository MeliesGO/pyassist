package com.pyassist.engine.pybus

import android.content.Context
import android.util.Log
import com.chaquo.python.PyObject
import com.pyassist.data.db.PyBusStateDao
import com.pyassist.data.db.PyBusStateEntity
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * PyBus 共享状态（:py 进程内单例）：内存缓存 + Room 持久化（pybus_state 表）双缓冲。
 *
 * - persist=True 的键同时写内存与 Room；persist=False 只写内存（并删除可能的持久化旧值），进程重启即失。
 * - TTL（秒，0=不过期）：读取时惰性清理 + 每 60s 定时清理（定时任务在独立调度线程执行——
 *   Room 未开 allowMainThreadQueries，不能走主线程 Handler）。
 * - :py 进程与主进程共用同一 SQLite 文件（WAL 串行写）；持久化读写异常按尽力而为处理（记日志不抛出）。
 */
object StateManager {

    private data class Entry(val valueJson: String, val expireAt: Long)
    private data class Watcher(val callback: PyObject, val ownerLogId: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val watchers = ConcurrentHashMap<String, CopyOnWriteArrayList<Watcher>>()

    @Volatile
    private var dao: PyBusStateDao? = null

    @Volatile
    private var purgerStarted = false

    /** 由 PyBusBridge 构造时调用一次：经 EntryPoint 取 Dao（:py 进程内的 Hilt 单例，与主进程实例共享库文件）。 */
    fun init(context: Context) {
        if (dao != null) return
        synchronized(this) {
            if (dao != null) return
            dao = EntryPointAccessors.fromApplication(context, AppEntryPoint::class.java).pybusStateDao()
            startPurger()
        }
    }

    /** Python→Kotlin（经 PyBusBridge）：读 key 的 JSON 值串；不存在/已过期返回 null。 */
    fun get(key: String): String? {
        val now = System.currentTimeMillis()
        cache[key]?.let { e ->
            if (e.expireAt in 1..now) {
                cache.remove(key)
                safeDao("deleteExpiredCache") { it.delete(key) }
                return null
            }
            return e.valueJson
        }
        // 内存未命中 → 查持久层（覆盖进程重启后的恢复场景）
        val row = try {
            dao?.get(key)
        } catch (t: Throwable) {
            Log.w(TAG, "State 持久层读取失败 key=$key: $t")
            null
        } ?: return null
        if (row.expireAt in 1..now) {
            safeDao("deleteExpiredRow") { it.delete(key) }
            return null
        }
        cache[key] = Entry(row.valueJson, row.expireAt)
        return row.valueJson
    }

    /**
     * Python→Kotlin（经 PyBusBridge）：写 key（valueJson 为 JSON 字符串；ttlSec=0 不过期）。
     * 写完同步触发 on_change 监视者（异常隔离），回调输出归属注册方脚本日志。
     */
    fun set(key: String, valueJson: String, persist: Boolean, ttlSec: Double) {
        val expireAt = if (ttlSec > 0) {
            System.currentTimeMillis() + (ttlSec * 1000).toLong()
        } else 0L
        cache[key] = Entry(valueJson, expireAt)
        if (persist) {
            safeDao("upsert") { it.upsert(PyBusStateEntity(key, valueJson, expireAt)) }
        } else {
            safeDao("delete") { it.delete(key) }
        }
        notifyWatchers(key, valueJson)
    }

    /** Python→Kotlin（经 PyBusBridge）：注册 key 变更回调（callback(key, value)，见 pybus.invoke_change）。 */
    fun onChange(key: String, callback: PyObject, ownerLogId: Long) {
        watchers.getOrPut(key) { CopyOnWriteArrayList() }.add(Watcher(callback, ownerLogId))
    }

    private fun notifyWatchers(key: String, valueJson: String) {
        watchers[key]?.forEach { w ->
            try {
                PyBusRuntime.withAttribution(w.ownerLogId) {
                    PyBusRuntime.pybus().callAttr("invoke_change", w.callback, key, valueJson)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "State on_change 回调异常已隔离 key=$key", t)
            }
        }
    }

    /** 定时清理：每 60s 清一遍内存与持久层的过期条目（调度线程非主线程，满足 Room 线程约束）。 */
    private fun startPurger() {
        if (purgerStarted) return
        purgerStarted = true
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "pybus-state-purger").apply { isDaemon = true }
        }
        scheduler.scheduleWithFixedDelay({
            try {
                val now = System.currentTimeMillis()
                cache.entries.removeIf { it.value.expireAt in 1..now }
                dao?.deleteExpired(now)
            } catch (t: Throwable) {
                Log.w(TAG, "State 过期清理失败: $t")
            }
        }, PURGE_INTERVAL_SEC, PURGE_INTERVAL_SEC, TimeUnit.SECONDS)
    }

    /** 持久层尽力而为访问：异常只记日志（多进程共用库文件可能出现瞬时锁竞争）。 */
    private fun safeDao(op: String, block: (PyBusStateDao) -> Unit) {
        val d = dao ?: return
        try {
            block(d)
        } catch (t: Throwable) {
            Log.w(TAG, "State 持久层操作失败 $op: $t")
        }
    }

    private const val TAG = "StateManager"
    private const val PURGE_INTERVAL_SEC = 60L
}
