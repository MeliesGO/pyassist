package com.pyassist.trigger

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * 触发器级防抖/限频（D2）：同一触发器两次 fire 之间的最小间隔。
 * 语义 = 限频（记录"放行"时刻，被拦的尝试不刷新窗口），与通知触发的 minIntervalSec 一致；
 * 与 EventTriggerDispatcher 的 3 秒事件级防抖叠加（事件级按事件名、本类按触发器行）。
 *
 * 跨进程：事件动态源在 :py 进程、静态 Receiver 在主进程，同触发器两边都可能评估——
 * 沿用事件防抖的 filesDir properties + FileChannel 文件锁方案；读写失败退化为进程内 Map。
 * 被拦不落 D1 评估日志（screen_on 类高频事件会灌爆 trigger_logs，预期行为不排障）。
 */
object TriggerDebounce {

    private const val TAG = "TriggerDebounce"
    private const val TS_FILE = "trigger_debounce.properties"
    private const val LOCK_FILE = "trigger_debounce.lock"

    /** 进程内互斥（FileChannel 文件锁对同进程线程不失效，需叠加）。 */
    private val localLock = Any()

    /** 文件方案不可用时的退化：key → 上次放行时间。 */
    private val lastFiredFallback = ConcurrentHashMap<String, Long>()

    /**
     * 是否放行本次触发。windowMs <= 0 恒放行；放行时记录时刻（限频语义，非拖尾防抖）。
     * @param key 触发器维度的唯一键（调用方用 "t{triggerId}"）
     */
    fun shouldFire(context: Context, key: String, windowMs: Long): Boolean {
        if (windowMs <= 0) return true
        val now = System.currentTimeMillis()
        synchronized(localLock) {
            return try {
                RandomAccessFile(File(context.filesDir, LOCK_FILE), "rw").channel.use { ch ->
                    ch.lock().use {
                        val tsFile = File(context.filesDir, TS_FILE)
                        val props = Properties()
                        if (tsFile.exists()) tsFile.inputStream().use { props.load(it) }
                        val last = props.getProperty(key)?.toLongOrNull() ?: 0L
                        if (now - last < windowMs) return false
                        props.setProperty(key, now.toString())
                        tsFile.outputStream().use { props.store(it, null) }
                        true
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "触发器防抖文件读写失败，退化为进程内防抖", t)
                val last = lastFiredFallback[key] ?: 0L
                if (now - last < windowMs) return false
                lastFiredFallback[key] = now
                true
            }
        }
    }
}
