package com.pyassist.trigger.manual

import android.content.Context
import com.pyassist.data.LogRepository
import com.pyassist.engine.ExecutionBus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 执行终态联动器（Step 45）：订阅 ExecutionBus 终态事件 →
 * ① ShortcutBindingStore 记录脚本上次运行 ② 刷新桌面小组件（上次 ✓/✗ HH:mm）③ 请求系统刷新磁贴。
 * 主进程 Application.onCreate 里 start（幂等）；磁贴打开时的即时反馈由 TileService 自行观察 logId，不经过这里。
 */
@Singleton
class RunFinishNotifier @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus,
    private val logRepository: LogRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    /** 幂等启动终态监听。 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            executionBus.statusEvents.collect { event ->
                val log = logRepository.getById(event.logId) ?: return@collect
                ShortcutBindingStore.recordLastRun(ctx, log.scriptId, event.status, System.currentTimeMillis())
                ScriptWidgetProvider.refreshAll(ctx)
                ScriptListWidgetProvider.notifyDataChanged(ctx)
                BaseScriptTileService.requestRefreshAll(ctx)
            }
        }
    }
}
