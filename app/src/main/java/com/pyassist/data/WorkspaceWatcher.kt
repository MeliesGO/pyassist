package com.pyassist.data

import android.content.Context
import android.os.FileObserver
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 对账防抖器（纯逻辑，JVM 单测直调）：事件在 windowMs 窗口内连续到来时合并为一次触发，
 * 触发点随新事件后延（最后一次事件 + windowMs）；tryFire 消费后到点才可再次登记。
 */
class ReconcileDebounce(private val windowMs: Long) {
    private var fireAt = -1L

    /** 登记一次事件，返回当前应触发的绝对时刻（随新事件后延）。 */
    @Synchronized fun offer(now: Long): Long {
        val t = now + windowMs
        if (t > fireAt) fireAt = t
        return fireAt
    }

    /** 当前预定触发时刻（无待触发事件返回 -1）。 */
    @Synchronized fun deadline(): Long = fireAt

    /** 到点尝试触发：到/过预定时刻 → 消费并返回 true；未到点 false（调用方按新 deadline 重排）。 */
    @Synchronized fun tryFire(now: Long): Boolean =
        if (fireAt >= 0 && now >= fireAt) {
            fireAt = -1
            true
        } else false
}

/**
 * 工作区外部变更实时感知（产物归工作区 P2；仅主进程挂，:py 不挂）：
 * 对当前工作区根的 scripts/workflows/nodes 三个顶层目录挂 FileObserver（不递归，电量友好），
 * 外部新增/改名/删除/写入 → 防抖 1.5s 合并 → 跑一次 WorkspaceManager.reconcile（幂等入口复用），
 * 脚本页/工作流页 StateFlow 即刷新。根切换后 [restart] 重挂；SAF 通道根无本地目录可监听，自动跳过。
 */
@Singleton
class WorkspaceWatcher @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val workspace: WorkspaceManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ws-watcher").apply { isDaemon = true }
    }
    private val debounce = ReconcileDebounce(DEBOUNCE_MS)
    private var observers: List<FileObserver> = emptyList()
    private var pending: ScheduledFuture<*>? = null

    /** 启动/重挂监听（幂等：先摘旧挂新；根切换、SAF 根变化后调用）。 */
    @Synchronized
    fun start() {
        stopLocked()
        // SAF 兜底通道根没有可监听的本地目录（realFile=null），跳过
        if (workspace.familyIo().realFile("scripts", "") == null) return
        val dirs = listOf(workspace.scriptsDir(), workspace.workflowsDir(), workspace.nodesDir())
        observers = dirs.map { dir ->
            object : FileObserver(
                dir.absolutePath,
                CREATE or DELETE or MOVED_FROM or MOVED_TO or CLOSE_WRITE or DELETE_SELF or MOVE_SELF
            ) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    onFsEvent()
                }
            }.apply { startWatching() }
        }
        Log.i(TAG, "工作区监听已挂：${dirs.joinToString { it.name }}（${dirs.firstOrNull()?.parent}）")
    }

    /** 停止监听（进程退出/根切换前）。 */
    @Synchronized
    fun stop() = stopLocked()

    /** 根切换后重挂（= start；start 本身幂等会先摘旧）。 */
    fun restart() = start()

    private fun stopLocked() {
        observers.forEach { it.stopWatching() }
        observers = emptyList()
        pending?.cancel(false)
        pending = null
    }

    /** 文件系统事件入口（FileObserver 回调线程）：登记防抖并排定触发。 */
    private fun onFsEvent() {
        val at = debounce.offer(System.currentTimeMillis())
        scheduleAt(at)
    }

    @Synchronized
    private fun scheduleAt(at: Long) {
        if (at < 0) return
        pending?.cancel(false)
        val delay = max(0L, at - System.currentTimeMillis())
        pending = scheduler.schedule({
            val now = System.currentTimeMillis()
            if (debounce.tryFire(now)) {
                scope.launch {
                    runCatching { workspace.reconcile() }
                        .onFailure { Log.w(TAG, "外部变更对账失败: $it") }
                }
            } else {
                // 窗口被新事件后延：按新 deadline 重排
                scheduleAt(debounce.deadline())
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    companion object {
        private const val TAG = "WorkspaceWatcher"

        /** 防抖窗口（外部变更合并间隔；1.5s 兼顾响应与电量）。 */
        const val DEBOUNCE_MS = 1500L
    }
}
