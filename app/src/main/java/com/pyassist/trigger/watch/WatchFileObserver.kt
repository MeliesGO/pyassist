package com.pyassist.trigger.watch

import android.content.Context
import android.os.FileObserver
import android.util.Log
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * file:// 观察器管家（事件观察的文件半边，docs/Watch运行时原语方案.md §4）：
 * 按 watches 表启用的 `file://ws/<dir>` 目标挂 FileObserver（非递归，电量友好；String 构造器
 * 全 API 等级可用），事件经 800ms 防抖合并后交 WatchEventRuntime 即评。reload 幂等对账——
 * 调用点：PyAssistApp init（主进程）、Watch 页增删改、agent 桥建/停 watch（:py 侧自守卫跳过）、
 * 心跳 Watch 巡查收尾（HeartbeatWorker → WatchScheduler.patrolOnce，:py 进程建的 watch 最迟一轮心跳后挂上）。
 * 目录不存在不挂（轮询路径记观察失败，建目录后下轮 reload 自动补挂）。
 */
object WatchFileObserver {

    private const val TAG = "WatchFileObserver"
    private const val DEBOUNCE_MS = 800L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var current: Map<String, FileObserver> = emptyMap()   // ws 相对目录 → observer
    private val debounce = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "watch-file-debounce").apply { isDaemon = true }
    }
    private val pending = ConcurrentHashMap<String, java.util.concurrent.ScheduledFuture<*>>()

    /** 依据 watches 表挂/摘 file 观察器（异步对账；:py 进程自守卫跳过——事件派发只在主进程）。 */
    fun reload(ctx: Context) {
        if (!isMainProcess()) return
        val appCtx = ctx.applicationContext
        scope.launch {
            val wanted = try {
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                ep.watchDao().observeAll().first()
                    .filter { it.enabled }
                    .mapNotNull { w ->
                        val (kind, target) = WatchCore.parseResource(w.resource) ?: return@mapNotNull null
                        if (kind == "file") target else null
                    }.toSet()
            } catch (t: Throwable) {
                Log.w(TAG, "file 观察器 reload 失败", t)
                return@launch
            }
            applyWanted(appCtx, wanted)
        }
    }

    /** 全量摘除（进程级清理用；当前无调用点，与 reload 对称保留）。 */
    fun stopAll() {
        synchronized(lock) {
            current.values.forEach { runCatching { it.stopWatching() } }
            current = emptyMap()
            pending.values.forEach { it.cancel(false) }
            pending.clear()
        }
    }

    /** 是否主进程（:py 侧不挂观察器不派发；照 JobQueue.isMainProcess 同思路自持一份）。 */
    private fun isMainProcess(): Boolean {
        val proc = runCatching { android.app.Application.getProcessName() }.getOrDefault("?")
        return proc == "?" || !proc.endsWith(":py")
    }

    private fun applyWanted(appCtx: Context, wanted: Set<String>) {
        synchronized(lock) {
            // 摘除不再需要的
            current.filterKeys { it !in wanted }.forEach { (dir, obs) ->
                runCatching { obs.stopWatching() }
                pending.remove(dir)?.cancel(false)   // 已排队的防抖任务一并取消
            }
            val keep = current.filterKeys { it in wanted }
            val root = WatchFileSnap.resolveWsRoot(appCtx.filesDir)
            val added = wanted.filter { it !in keep }.mapNotNull { rel ->
                val dir = WatchFileSnap.resolveTarget(root, rel) ?: return@mapNotNull null
                if (!dir.isDirectory) return@mapNotNull null
                rel to watchDir(appCtx, rel, dir)
            }.toMap()
            current = keep + added
            Log.i(TAG, "file 观察器对账：期望$wanted → 挂载${current.keys}（根=${root.path}）")
        }
    }

    /** 挂单目录观察器：CREATE/DELETE/MOVE/CLOSE_WRITE → 800ms 防抖 → 事件即评。 */
    private fun watchDir(appCtx: Context, relDir: String, dir: File): FileObserver {
        val mask = FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        return object : FileObserver(dir.path, mask) {
            override fun onEvent(event: Int, path: String?) {
                Log.d(TAG, "file 事件：mask=$event path=$path dir=$relDir")
                if (path == null) return
                if (event and mask == 0) return
                // 同目录事件窗内合并（防抖器照 ReconcileDebounce 语义：窗口内事件不断后延触发点）
                val old = pending.put(relDir, debounce.schedule({
                    pending.remove(relDir)
                    scope.launch {
                        runCatching { WatchEventRuntime.onFileEvent(appCtx, relDir) }
                            .onFailure { Log.w(TAG, "file 事件分发失败 dir=$relDir", it) }
                    }
                }, DEBOUNCE_MS, TimeUnit.MILLISECONDS))
                old?.cancel(false)
            }
        }.also { it.startWatching() }
    }
}
