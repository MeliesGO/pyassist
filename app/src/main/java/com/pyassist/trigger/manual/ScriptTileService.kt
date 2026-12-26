package com.pyassist.trigger.manual

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.pyassist.MainActivity
import com.pyassist.data.LogRepository
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 快速设置磁贴基类（Step 45）：3 个槽位（manifest 声明 ScriptTileService/2/3），
 * 绑定关系存 ShortcutBindingStore；绑定管理在「设置 → 快捷入口」页。
 * 点击运行后给出「运行中… → ✓/✗」反馈，数秒后恢复常态；
 * 未绑定点击直接拉起快捷入口页（收起通知栏）。
 */
abstract class BaseScriptTileService : TileService() {

    /** 槽位号（1..ShortcutBindingStore.TILE_SLOTS），与绑定存储一一对应。 */
    abstract val slot: Int

    private lateinit var entryPoint: AppEntryPoint

    // 主线程 scope：TileService 的 qsTile/updateTile 生命周期回调都在主线程，保持同线程最稳
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var feedbackJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        // 有反馈任务在跑时不覆盖其「运行中/结果」展示
        if (feedbackJob?.isActive != true) refreshTile()
    }

    /** 点击磁贴：已绑定 → 运行并反馈；未绑定 → 拉起快捷入口页绑定。 */
    override fun onClick() {
        super.onClick()
        val scriptId = ShortcutBindingStore.tileScript(this, slot)
        if (scriptId <= 0) {
            openShortcutCenter()
            refreshTile()
            return
        }
        feedbackJob?.cancel()
        feedbackJob = scope.launch {
            showTransient("运行中…", Tile.STATE_ACTIVE)
            val logId = entryPoint.triggerManager().fire(
                applicationContext,
                scriptId,
                TriggerManager.TYPE_MANUAL_TILE,
                mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_TILE)
            )
            // 等终态（引擎 5 分钟超时兜底，多留 1 分钟余量）
            val terminal = withTimeoutOrNull(6 * 60 * 1000L) {
                entryPoint.logRepository().observeById(logId)
                    .firstOrNull { it != null && it.status != LogRepository.STATUS_RUNNING }
            }
            when (terminal?.status) {
                LogRepository.STATUS_SUCCESS -> showTransient("✓ 运行完成", Tile.STATE_ACTIVE)
                null -> showTransient("结果未知", Tile.STATE_INACTIVE)
                else -> showTransient("✗ ${statusLabel(terminal.status)}", Tile.STATE_INACTIVE)
            }
            delay(RESULT_DISPLAY_MS)
            if (feedbackJob?.isActive == true) refreshTile()
        }
    }

    /** 刷新磁贴为常态：已绑定显示脚本名 + 上次运行，未绑定显示引导文案；脚本已删则自愈解绑。 */
    private fun refreshTile() {
        val tile = qsTile ?: return
        val scriptId = ShortcutBindingStore.tileScript(this, slot)
        if (scriptId <= 0) {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "PyAssist 磁贴$slot"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = "点按去绑定脚本"
            tile.updateTile()
            return
        }
        tile.state = Tile.STATE_ACTIVE
        tile.label = "PyAssist 磁贴$slot"
        tile.updateTile()
        scope.launch {
            val script = entryPoint.scriptRepository().getById(scriptId)
            val t = qsTile ?: return@launch
            if (script == null) {
                // 脚本已删除：自愈解绑，避免点击哑火
                ShortcutBindingStore.bindTile(applicationContext, slot, -1L)
                refreshTile()
                return@launch
            }
            t.state = Tile.STATE_ACTIVE
            t.label = script.name
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                t.subtitle = ShortcutBindingStore.lastRun(applicationContext, scriptId)
                    ?.let { last -> "上次 ${if (last.status == LogRepository.STATUS_SUCCESS) "✓" else "✗"}" }
                    ?: "点击运行"
            }
            t.updateTile()
        }
    }

    /** 短暂展示运行状态文案（运行中/结果），由 feedbackJob 负责恢复常态。 */
    private fun showTransient(text: String, state: Int) {
        val tile = qsTile ?: return
        tile.state = state
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = text else tile.label = text
        tile.updateTile()
    }

    /** 拉起「快捷入口」管理页并收起通知栏（API 34 起只收 PendingIntent 版本）。 */
    private fun openShortcutCenter() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_SHORTCUT_CENTER
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, slot, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        /** 结果文案展示时长（毫秒），过后恢复常态。 */
        private const val RESULT_DISPLAY_MS = 4000L

        /** 请求系统刷新全部磁贴槽位（执行终态/绑定变化/脚本改名时调用；未激活的槽位系统自然忽略）。 */
        fun requestRefreshAll(ctx: Context) {
            listOf(
                ScriptTileService::class.java,
                ScriptTileService2::class.java,
                ScriptTileService3::class.java
            ).forEach { cls ->
                runCatching { requestListeningState(ctx, ComponentName(ctx, cls)) }
            }
        }

        fun statusLabel(status: String): String = when (status) {
            LogRepository.STATUS_FAILED -> "运行失败"
            LogRepository.STATUS_KILLED -> "已停止"
            LogRepository.STATUS_TIMEOUT -> "运行超时"
            else -> status
        }
    }
}

/** 磁贴槽位 1（原 Step 8 磁贴，组件名不变，已添加到面板的用户不受影响）。 */
class ScriptTileService : BaseScriptTileService() {
    override val slot = 1

    companion object {
        // 旧单磁贴存储键（Step 45 起仅 ShortcutBindingStore.migrate 迁移时引用，勿再写入）
        const val PREFS_NAME = "pyassist_prefs"
        const val KEY_TILE_SCRIPT_ID = "tile_script_id"
        const val KEY_TILE_SCRIPT_NAME = "tile_script_name"
    }
}

/** 磁贴槽位 2。 */
class ScriptTileService2 : BaseScriptTileService() {
    override val slot = 2
}

/** 磁贴槽位 3。 */
class ScriptTileService3 : BaseScriptTileService() {
    override val slot = 3
}
