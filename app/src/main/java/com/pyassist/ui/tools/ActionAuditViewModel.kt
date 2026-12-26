package com.pyassist.ui.tools

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ActionAudit
import com.pyassist.data.ActionUndo
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import javax.inject.Inject

/**
 * 行动审计页 ViewModel（缺口① Step2）：直读 dataspace.db「actions」留痕 +「undo_log」撤销回执
 * （主进程只读连接，NotifyCenterViewModel 同模式），聚合/筛选/分组委托 [ActionAudit] 纯函数；
 * 撤销执行走 [ActionUndo]（仅人手 UI 触发）。IO 全在 Dispatchers.IO。
 */
@HiltViewModel
class ActionAuditViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val actionUndo: ActionUndo
) : ViewModel() {

    /** 页面状态（days 已按当前筛选过滤并日界分组；undos 供行内撤销态徽标）。 */
    data class UiState(
        val loading: Boolean = true,
        val days: List<Pair<Long, List<ActionAudit.Entry>>> = emptyList(),
        val undos: List<ActionAudit.UndoRec> = emptyList(),
        val filter: String = ActionAudit.FILTER_ALL,
        val total: Int = 0,
        val notice: String? = null
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var entries: List<ActionAudit.Entry> = emptyList()
    private var undos: List<ActionAudit.UndoRec> = emptyList()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val since = System.currentTimeMillis() - RANGE_DAYS * DAY_MS
            val loadedEntries = ArrayList<ActionAudit.Entry>()
            val loadedUndos = ArrayList<ActionAudit.UndoRec>()
            runCatching {
                val dbFile = File(ctx.filesDir, "dataspace.db")
                if (!dbFile.isFile) return@runCatching
                val db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
                )
                db.use {
                    it.rawQuery(
                        "SELECT ts, data FROM entries WHERE space='actions' AND ts>=? ORDER BY ts DESC LIMIT ?",
                        arrayOf(since.toString(), ENTRY_LIMIT.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            runCatching {
                                loadedEntries += ActionAudit.parseEntry(c.getLong(0), JSONObject(c.getString(1)))
                            }
                        }
                    }
                    it.rawQuery(
                        "SELECT ts, data FROM entries WHERE space='undo_log' ORDER BY ts DESC LIMIT ?",
                        arrayOf(UNDO_LIMIT.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            runCatching {
                                ActionAudit.parseUndo(c.getLong(0), JSONObject(c.getString(1)))
                                    ?.let { rec -> loadedUndos += rec }
                            }
                        }
                    }
                }
            }
            entries = loadedEntries
            undos = loadedUndos
            publish()
        }
    }

    fun setFilter(filter: String) {
        _state.value = _state.value.copy(filter = filter)
        publish()
    }

    /** 人手撤销一笔（确认弹窗后调用）；执行完刷新对账态并弹结果提示。 */
    fun undo(entry: ActionAudit.Entry) {
        viewModelScope.launch(Dispatchers.IO) {
            val (ok, msg) = actionUndo.execute(entry)
            _state.value = _state.value.copy(notice = if (ok) msg else "撤销失败：$msg")
            refresh()
        }
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    private fun publish() {
        val filter = _state.value.filter
        val filtered = ActionAudit.applyFilter(entries, undos, filter)
        _state.value = _state.value.copy(
            loading = false,
            days = ActionAudit.groupByDay(filtered),
            undos = undos,
            total = entries.size
        )
    }

    private companion object {
        const val RANGE_DAYS = 30L
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val ENTRY_LIMIT = 1000
        const val UNDO_LIMIT = 2000
    }
}