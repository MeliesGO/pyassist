package com.pyassist.data

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.WatchDao
import com.pyassist.engine.JobOpsService
import com.pyassist.trigger.watch.WatchFileObserver
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 代理行动撤销执行器（缺口① Step2）：**仅人手审计 UI 调用，不进 agent 桥**（与 Watch 删除同安全边界）。
 * 停用优先、全部可恢复：trigger/watch/skill 停用、job 取消、goal 归档、followup 标完成、
 * script 回滚上一版、ws_file 恢复改前快照（恢复前现场再快照）、memory 删行。
 * 每笔回执写 dspace「undo_log」（对账键=aid，[ActionAudit.undoState] 消费）。
 * 调用方向：Kotlin 内部（主进程 IO 协程）；阻塞 IO，禁止主线程调用。
 */
@Singleton
class ActionUndo @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val triggerDao: TriggerDao,
    private val watchDao: WatchDao,
    private val skillRepository: SkillRepository,
    private val scriptRepository: ScriptRepository
) {
    /** 执行一笔撤销并留回执；返回 (ok, 人话结果)。调用方先以 [ActionAudit.isUndoable] 判定。 */
    suspend fun execute(entry: ActionAudit.Entry): Pair<Boolean, String> {
        val ref = entry.ref ?: return false to "该记录无撤销定位（旧格式仅留痕）"
        val op = ActionAudit.opLabel(ref.kind)
        val result = runCatching { dispatch(ref) }
            .getOrElse { false to (it.message ?: it.javaClass.simpleName) }
        runCatching {
            DataSpaceWriter.append(
                ctx, "undo_log",
                JSONObject()
                    .put("aid", entry.aid).put("kind", ref.kind).put("id", ref.id)
                    .put("op", op).put("ok", result.first)
                    .put("error", if (result.first) "" else result.second)
            )
        }.onFailure { Log.w(TAG, "undo_log 写入失败（撤销已执行，对账留痕缺失）: ${it.message}") }
        return result
    }

    private suspend fun dispatch(ref: ActionAudit.Ref): Pair<Boolean, String> = when (ref.kind) {
        "trigger" -> {
            val id = ref.id.toLongOrNull() ?: return false to "触发器 id 非法：${ref.id}"
            val t = triggerDao.getById(id) ?: return false to "触发器不存在（可能已被删除）"
            if (t.enabled) triggerDao.update(t.copy(enabled = false))
            true to "已停用触发器 #$id"
        }
        "watch" -> {
            val id = ref.id.toLongOrNull() ?: return false to "Watch id 非法：${ref.id}"
            val w = watchDao.getById(id) ?: return false to "Watch 不存在（可能已被删除）"
            if (w.enabled) {
                watchDao.update(w.copy(enabled = false))
                WatchFileObserver.reload(ctx)
            }
            true to "已停用观察「${w.name}」"
        }
        "skill" -> {
            val id = ref.id.toLongOrNull() ?: return false to "技能 id 非法：${ref.id}"
            val s = skillRepository.getById(id) ?: return false to "技能不存在（可能已被删除）"
            // save 内部 syncTrigger 联动停用定时触发器并重排程（SmartTaskViewModel 同款路径）
            if (s.enabled) skillRepository.save(s.copy(enabled = false))
            true to "已停用技能「${s.name}」"
        }
        "job" -> {
            val id = ref.id.toLongOrNull() ?: return false to "任务 id 非法：${ref.id}"
            val resp = JSONObject(
                JobOpsService.call(
                    ctx, JobOpsService.MSG_CANCEL,
                    Bundle().apply { putLong(JobOpsService.KEY_JOB_ID, id) }
                )
            )
            if (resp.optBoolean("ok")) true to "已取消任务 #$id"
            else false to resp.optString("error", "取消失败（任务可能已终态）")
        }
        "goal" -> archiveGoal(ref.id)
        "followup" -> resolveFollowup(ref.id)
        "script" -> {
            val id = ref.id.toLongOrNull() ?: return false to "脚本 id 非法：${ref.id}"
            val latest = scriptRepository.getVersions(id).firstOrNull()
                ?: return false to "无历史版本可回滚（新建脚本请到脚本页处理）"
            if (scriptRepository.revertToVersion(id, latest.timestamp)) {
                true to "已回滚脚本 #$id 到上一版"
            } else false to "回滚失败（版本文件缺失）"
        }
        "ws_file" -> restoreWsFile(ref)
        "memory" -> {
            val id = ref.id.toLongOrNull() ?: return false to "记忆 id 非法：${ref.id}"
            val n = AgentMemoryDb.get(ctx).forget(id)
            if (n > 0) true to "已删除记忆 #$id" else false to "记忆不存在（可能已删）"
        }
        else -> false to "不支持的撤销类型：${ref.kind}"
    }

    /** goal 归档（StateStore 事务原子读改写，GoalViewModel.archive 同款；已归档幂等放行）。 */
    private fun archiveGoal(goalId: String): Pair<Boolean, String> {
        var hit = false
        StateStore.get(ctx).mutateJson(
            StateStore.domainGoals(), StateStore.goalsFile(ctx), "[]"
        ) { cur ->
            val arr = runCatching { JSONArray(cur) }.getOrDefault(JSONArray())
            val now = System.currentTimeMillis() / 1000
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                if (g.optString("id") != goalId) continue
                hit = true
                if (g.optString("status").startsWith("archived")) continue
                g.put("status", "archived")
                g.put("archived_at", now)
                val tl = g.optJSONArray("timeline") ?: JSONArray()
                tl.put(
                    JSONObject().put("ts", now).put("type", "archive")
                        .put("text", "机主审计撤销：放弃归档").put("action", "archive")
                )
                g.put("timeline", tl)
            }
            arr.toString()
        }
        return if (hit) true to "已归档目标 $goalId" else false to "目标不存在（可能已删）"
    }

    /** followup 标完成（companion_state.items 按 text 命中，companion.mark_done 同款语义）。 */
    private fun resolveFollowup(text: String): Pair<Boolean, String> {
        var hit = false
        StateStore.get(ctx).mutateJson(
            StateStore.domainCompanion(), StateStore.companionStateFile(ctx), "{}"
        ) { cur ->
            val root = runCatching { JSONObject(cur) }.getOrDefault(JSONObject())
            val items = root.optJSONArray("items") ?: JSONArray()
            val now = System.currentTimeMillis() / 1000.0
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("text") == text && !item.optBoolean("done")) {
                    item.put("done", true)
                    item.put("resolved_at", now)
                    hit = true
                }
            }
            root.put("items", items).toString()
        }
        return if (hit) true to "已标记回访事项处理完成" else false to "事项不存在或已处理"
    }

    /**
     * ws 文件恢复改前快照（pyext/workspace.restore 同语义：恢复前现场再快照一份，撤销本身可再撤销）。
     * 快照定位：ref.snap 精确目录；缺省取该文件最新快照。无快照（新建文件/已被清理）→ 明确报错不猜。
     */
    private fun restoreWsFile(ref: ActionAudit.Ref): Pair<Boolean, String> {
        val rel = ref.id
        if (rel.isEmpty() || rel.split('/', '\\').any { it == ".." }) return false to "非法路径：$rel"
        val ws = WorkspaceManager.rootOf(ctx)
        val snapRoot = File(ws, ".snapshots")
        val src = if (ref.snap.isNotEmpty()) File(snapRoot, "${ref.snap}/$rel")
        else newestSnapshot(snapRoot, rel)
            ?: return false to "无改前快照可恢复（新建文件或快照已被清理）"
        if (!src.isFile) return false to "快照不存在：$rel @ ${ref.snap.ifEmpty { "最新" }}"
        val dst = File(ws, rel)
        if (dst.isFile) {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            runCatching {
                val cur = File(snapRoot, "$ts/$rel")
                cur.parentFile?.mkdirs()
                dst.copyTo(cur, overwrite = true)
            }
        }
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
        return true to "已恢复 $rel 到改前快照"
    }

    /** 某相对路径的最新快照文件（目录名字典序=时间序，workspace._snap_ts 单调保证）。 */
    private fun newestSnapshot(snapRoot: File, rel: String): File? =
        snapRoot.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }
            ?.map { File(it, rel) }?.firstOrNull { it.isFile }

    private companion object {
        const val TAG = "ActionUndo"
    }
}