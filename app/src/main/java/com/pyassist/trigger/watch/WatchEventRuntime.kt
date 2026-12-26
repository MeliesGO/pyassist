package com.pyassist.trigger.watch

import android.content.Context
import android.util.Log
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Watch 事件即评路径（docs/Watch运行时原语方案.md §4 观察器的 event 半边）：通知到达/文件变动
 * 不等 15 分钟轮询，立刻评估订阅了该事件的 watch。与轮询共用 WatchEngine 单步（裁决/动作/回写
 * 行为不因路径分叉）；无匹配 watch 时 O(一次表读) 退出，不取快照不付动作成本。
 * 调用方向：NotifyListenerService / WatchFileObserver（主进程）→ 本对象 IO 协程，回调线程不阻塞。
 */
object WatchEventRuntime {

    private const val TAG = "WatchEvent"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 通知到达事件（NotifyListenerService.onNotificationPosted → 立即评估 notify:// 观察）。 */
    fun onNotifyEvent(ctx: Context, pkg: String, title: String, text: String) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                dispatchFor(appCtx, "notify", pkg) {
                    mapOf(
                        "pkg" to pkg, "title" to title, "text" to text,
                        "ts" to System.currentTimeMillis().toString(),
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "notify 事件评估失败 pkg=$pkg", t)
            }
        }
    }

    /** 文件变动事件（WatchFileObserver 防抖后 → 评估 file://ws/<dir> 观察；快照=目录现状）。 */
    fun onFileEvent(ctx: Context, wsRelDir: String) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                dispatchFor(appCtx, "file", wsRelDir) {
                    WatchObservers.snapshot(appCtx, "file://$wsRelDir")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "file 事件评估失败 dir=$wsRelDir", t)
            }
        }
    }

    /** 共用分发：过滤启用的订阅 watch → 取一次快照（同事件多 watch 共享）→ 逐条 WatchEngine。 */
    private suspend fun dispatchFor(
        ctx: Context,
        kind: String,
        key: String,
        snapshotFor: suspend () -> Map<String, String>?,
    ) {
        val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        val targets = ep.watchDao().observeAll().first()
            .filter { it.enabled && WatchCore.eventMatches(it.resource, kind, key) }
        if (targets.isEmpty()) return
        val snapshot = snapshotFor()
        targets.forEach { watch ->
            try {
                WatchEngine.observeWithSnapshot(ctx, ep, watch, snapshot)
            } catch (t: Throwable) {
                Log.w(TAG, "Watch ${watch.id} 事件评估异常（不炸整批）", t)
            }
        }
    }
}
