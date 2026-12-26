package com.pyassist.engine.zvec

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * zvec 句柄进程级缓存（P1 性能治理 + 2026-09-14 多进程锁修复）：open 一次，同进程爆发期复用——
 * zvec open 会把整个 collection 的索引（HNSW + ngram FTS + invert）全量加载进内存，
 * 按操作 open→close 的重开成本在库大时达几十秒/次（实测 agent 单请求 257s 中 233s 耗在
 * D4 召回/D5 沉淀的反复重开）。
 *
 * ⚠️ 多进程真相（血泪修正，原 KDoc 写错了）：zvec 底层 RocksDB 风 LOCK 文件，同一时刻只允许
 * **一个进程**以读写方式打开 collection——"句柄允许多进程同时持有"是错的。App 的主进程
 * （UI/MCP/HTTP 服务）与 :py（脚本/agent）都会访问向量库，句柄若永久持有，另一进程将
 * **永远** open 失败。因此本缓存引入**空闲自动释放**（[idleReleaseMs]，默认 15s，后台清扫
 * 线程执行）：爆发期内的密集操作复用句柄（保性能），空闲后释放写锁（保另一进程可用）。
 *
 * 锁竞争语义：另一进程持锁时 open/操作报含 "lock" 的错误 → 失效该缓存项 + 最多
 * [lockAttempts] 次尝试（默认 40×400ms≈16s，覆盖对方一个空闲释放窗口）；若对方持续活跃
 * 超过该窗口则上抛（错误即 zvec 原始 lock 报错，JNI 层已不再掩盖）。
 * 其他异常 → 失效 + 重试一次（陈旧句柄自愈），再失败上抛。
 *
 * 陈旧自愈：缓存项记录打开时库目录的文件指纹（inode fileKey）；每次取用前比对（一次 stat，
 * 微秒级），目录被整删重建（vdbrebuild 维度不兼容分支）→ 指纹变更 → 失效重开；
 * dim 不一致（correctSemDims 配置纠正后）同样失效重开。
 *
 * 并发安全：缓存访问/close/句柄使用/清扫全部收在 synchronized(ZvecEngine) 全局锁内
 * （native 调用本来就走它串行，Java synchronized 可重入），取句柄与执行原子完成，
 * 杜绝 use-after-close 与使用中被清扫。
 *
 * 纯 JVM 可测：构造注入 opener/dirKey/clock/间隔参数，autoSweep=false 不碰线程与 native。
 */
internal class VdbHandleCache(
    private val opener: (dir: String, dim: Int) -> ZvecEngine.Collection = { d, m -> ZvecEngine.open(d, m) },
    private val dirKey: (String) -> Any? = ::defaultDirKey,
    private val onOpen: (dir: String, dim: Int, elapsedMs: Long) -> Unit = { _, _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleReleaseMs: Long = IDLE_RELEASE_MS,
    private val lockAttempts: Int = LOCK_ATTEMPTS,
    private val lockRetryMs: Long = LOCK_RETRY_MS,
    autoSweep: Boolean = true
) {
    /** 缓存项：句柄 + 维度 + 打开时目录指纹 + 最后使用时间（空闲释放依据）。 */
    private class Entry(
        val coll: ZvecEngine.Collection,
        val dim: Int,
        val fingerprint: Any?,
        @Volatile var lastUsedAt: Long
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    init {
        if (autoSweep) {
            thread(isDaemon = true, name = "vdb-handle-sweeper") {
                while (true) {
                    Thread.sleep(SWEEP_INTERVAL_MS)
                    runCatching { sweepIdle() }
                }
            }
        }
    }

    /** 缓存中的库数（诊断/测试用）。 */
    val size: Int get() = entries.size

    /** 取句柄执行 block（缓存命中复用；未命中/指纹变更/dim 不符 → 失效重开；重试语义见类 KDoc）。 */
    fun <T> withHandle(dir: String, dim: Int, block: (ZvecEngine.Collection) -> T): T {
        var attempt = 0
        while (true) {
            try {
                return synchronized(ZvecEngine) {
                    sweepIdleLocked()
                    val e = getOrOpenLocked(dir, dim)
                    try {
                        block(e.coll)
                    } finally {
                        e.lastUsedAt = clock()
                    }
                }
            } catch (t: Throwable) {
                invalidate(dir)
                attempt++
                val isLock = t.message.orEmpty().contains("lock", ignoreCase = true)
                val maxAttempts = if (isLock) lockAttempts else STALE_ATTEMPTS
                if (attempt >= maxAttempts) throw t
                if (isLock) Thread.sleep(lockRetryMs)
            }
        }
    }

    /** 失效单个库的缓存句柄（close + 移除；未缓存零操作）。 */
    fun invalidate(dir: String) {
        synchronized(ZvecEngine) { invalidateLocked(dir) }
    }

    /** 全部失效（引擎禁用开关关闭 / 破坏性维护前）。 */
    fun invalidateAll() {
        synchronized(ZvecEngine) {
            entries.values.forEach { closeQuiet(it) }
            entries.clear()
        }
    }

    /** 清扫空闲超 [idleReleaseMs] 的句柄（释放跨进程写锁；清扫线程与各 withHandle 入口都会调）。 */
    fun sweepIdle() {
        synchronized(ZvecEngine) { sweepIdleLocked() }
    }

    private fun sweepIdleLocked() {
        val now = clock()
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.lastUsedAt >= idleReleaseMs) {
                it.remove()
                closeQuiet(e.value)
            }
        }
    }

    /** 锁内取句柄：命中且（dim 一致 + 目录指纹一致）直接复用，否则失效重开并重新登记指纹。 */
    private fun getOrOpenLocked(dir: String, dim: Int): Entry {
        val e = entries[dir]
        if (e != null && e.dim == dim && e.fingerprint == dirKey(dir)) return e
        if (e != null) invalidateLocked(dir)
        val t0 = System.nanoTime()
        val c = opener(dir, dim)
        onOpen(dir, dim, (System.nanoTime() - t0) / 1_000_000)
        val ne = Entry(c, dim, dirKey(dir), clock())
        entries[dir] = ne
        return ne
    }

    private fun invalidateLocked(dir: String) {
        entries.remove(dir)?.let { closeQuiet(it) }
    }

    /** close 异常吞掉（native 已崩/重复 close 不影响缓存正确性）。 */
    private fun closeQuiet(e: Entry) {
        runCatching { e.coll.close() }
    }

    companion object {
        private const val LOCK_ATTEMPTS = 40   // lock 竞争：40×400ms≈16s，覆盖对方一个空闲释放窗口
        private const val STALE_ATTEMPTS = 2   // 其他异常：失效后重试一次
        private const val LOCK_RETRY_MS = 400L

        /** 句柄空闲多久后自动 close（释放 RocksDB 风跨进程写锁，让另一进程能 open）。 */
        const val IDLE_RELEASE_MS = 15_000L

        /** 后台清扫节奏（决定锁释放的最坏延迟 ≈ idleReleaseMs + sweepIntervalMs）。 */
        const val SWEEP_INTERVAL_MS = 3_000L

        /**
         * 库目录指纹：inode fileKey（rmtree+重建必变，WAL 日常写不变——目录 mtime 会随
         * WAL 文件增删抖动，不能用）。读取失败/目录不存在 → null（null==null 退化为不比指纹，
         * dim 校验仍在，见类 KDoc 的可接受降级）。
         */
        private fun defaultDirKey(dir: String): Any? = runCatching {
            java.nio.file.Files.readAttributes(
                File(dir).toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
            ).fileKey()
        }.getOrNull()
    }
}
