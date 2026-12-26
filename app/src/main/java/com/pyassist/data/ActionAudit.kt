package com.pyassist.data

import org.json.JSONObject
import java.util.Calendar

/**
 * 代理行动审计纯逻辑（缺口① Step2）：dspace「actions」留痕解析 + 「undo_log」撤销对账。
 * 全部纯函数（JVM 单测直测）；IO（dataspace.db 读取在 ViewModel、撤销执行在 [ActionUndo]）。
 * ref.kind 白名单与 pyext/agent.py _JOURNAL_REF_SPECS 对齐（tools/tests/test_agent_journal_ref.py 钉死）。
 */
object ActionAudit {

    /** 可撤销族（停用优先全可恢复；不在集合的 kind 仅留痕）。 */
    val UNDOABLE_KINDS = setOf(
        "trigger", "watch", "skill", "job", "goal", "followup", "script", "ws_file", "memory"
    )

    const val FILTER_ALL = "all"
    const val FILTER_UNDOABLE = "undoable"
    const val FILTER_DONE = "done"

    /** 撤销态：NONE=未撤销 / DONE=已撤销 / FAILED=撤销失败（可重试）。 */
    const val STATE_NONE = "none"
    const val STATE_DONE = "done"
    const val STATE_FAILED = "failed"

    /** 撤销定位（id 按 kind 语义：数字 id 串 / 目标 g_ id / 回访 text / ws 相对路径 / 记忆行 id）。 */
    data class Ref(val kind: String, val id: String, val snap: String = "")

    /** 一笔行动留痕（aid 空 = 旧格式记录，仅留痕不可撤销）。 */
    data class Entry(
        val aid: String, val ts: Long, val tool: String, val label: String,
        val brief: String, val source: String, val ref: Ref?
    )

    /** 一笔撤销回执（人手审计 UI 发起；ok=false 带错误原因）。 */
    data class UndoRec(
        val aid: String, val ts: Long, val kind: String, val op: String,
        val ok: Boolean, val error: String
    )

    /** ref 解析：kind/id 任一为空 → null（坏行降级为仅留痕，不炸列表）。 */
    fun parseRef(o: JSONObject?): Ref? {
        if (o == null) return null
        val kind = o.optString("kind")
        val id = o.optString("id")
        if (kind.isEmpty() || id.isEmpty()) return null
        return Ref(kind, id, o.optString("snap"))
    }

    /** actions 行解析（ts 来自 entries 表列，data 为 JSON 正文）。 */
    fun parseEntry(ts: Long, data: JSONObject): Entry = Entry(
        aid = data.optString("aid"), ts = ts,
        tool = data.optString("tool"),
        label = data.optString("label").ifEmpty { data.optString("tool") },
        brief = data.optString("brief"), source = data.optString("source"),
        ref = parseRef(data.optJSONObject("ref"))
    )

    /** undo_log 行解析；缺 aid 的坏行归 null。 */
    fun parseUndo(ts: Long, data: JSONObject): UndoRec? {
        val aid = data.optString("aid")
        if (aid.isEmpty()) return null
        return UndoRec(
            aid, ts, data.optString("kind"), data.optString("op"),
            data.optBoolean("ok"), data.optString("error")
        )
    }

    /** 撤销态对账：同 aid 取最新一条回执（重试成功覆盖旧失败）。 */
    fun undoState(entry: Entry, undos: List<UndoRec>): String {
        if (entry.aid.isEmpty()) return STATE_NONE
        val latest = undos.filter { it.aid == entry.aid }.maxByOrNull { it.ts } ?: return STATE_NONE
        return if (latest.ok) STATE_DONE else STATE_FAILED
    }

    /** 最新回执的错误详情（失败态行内展示；成功/未撤销返回空串）。 */
    fun undoError(entry: Entry, undos: List<UndoRec>): String {
        if (entry.aid.isEmpty()) return ""
        val latest = undos.filter { it.aid == entry.aid }.maxByOrNull { it.ts } ?: return ""
        return if (latest.ok) "" else latest.error
    }

    /** 可撤销判定：有 aid（回执对账键）+ 有 ref + kind 在白名单 + 未成功撤销（失败态允许重试）。 */
    fun isUndoable(entry: Entry, undos: List<UndoRec>): Boolean =
        entry.aid.isNotEmpty() && entry.ref != null && entry.ref.kind in UNDOABLE_KINDS &&
            undoState(entry, undos) != STATE_DONE

    /** 撤销操作语义（确认弹窗与 undo_log.op 同口径；停用优先，全部可恢复）。 */
    fun opLabel(kind: String): String = when (kind) {
        "trigger" -> "停用触发器"
        "watch" -> "停用观察"
        "skill" -> "停用技能"
        "job" -> "取消任务"
        "goal" -> "归档目标"
        "followup" -> "标记已处理"
        "script" -> "回滚上一版"
        "ws_file" -> "恢复改前快照"
        "memory" -> "删除该记忆"
        else -> "撤销"
    }

    /** 筛选（全部 / 可撤销 / 已撤销），保持入参顺序。 */
    fun applyFilter(entries: List<Entry>, undos: List<UndoRec>, filter: String): List<Entry> =
        when (filter) {
            FILTER_UNDOABLE -> entries.filter { isUndoable(it, undos) }
            FILTER_DONE -> entries.filter { undoState(it, undos) == STATE_DONE }
            else -> entries
        }

    /** 本地当日 0 点（日界分组用）。 */
    fun dayStartOf(ms: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** 按本地日界分组：天外→新，组内 ts 降序。返回 (dayStartMs, entries) 列表。 */
    fun groupByDay(entries: List<Entry>): List<Pair<Long, List<Entry>>> =
        entries.groupBy { dayStartOf(it.ts) }
            .toSortedMap(compareByDescending { it })
            .map { (day, list) -> day to list.sortedByDescending { it.ts } }
}