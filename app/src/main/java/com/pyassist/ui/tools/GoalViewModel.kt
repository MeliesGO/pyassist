package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.StateStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject

/** 证据条目（写回步骤的验收/执行结果；与 pyext/goals 步骤 evidence 条目同构）。 */
data class GoalEvidence(val ts: Long, val kind: String, val summary: String, val ref: String)

/** 今日落地摘要（完成步骤数 + 完成细分任务数 + 验收证据条数，按本地自然日统计）。 */
data class GoalDailySummary(val doneSteps: Int, val evidenceCount: Int, val doneTasks: Int = 0)

/**
 * 目标页 ViewModel（目标自治 2.0）：经 StateStore 读写 state.db[domain=goals]（与 pyext/goals 同契约，
 * 事务原子读改写；旧 goals.json 首次读取一次性导入）。步骤可绑验收标准/证据/卡点，目标带下一步与时间线。
 */
@HiltViewModel
class GoalViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context
) : ViewModel() {

    data class Task(
        val text: String,
        val status: String,
        val acceptance: String = "",
        val evidence: List<GoalEvidence> = emptyList(),
        val blocker: String = "",
        val due: String = ""
    )
    data class Step(
        val text: String,
        val status: String,
        val acceptance: String = "",
        val evidence: List<GoalEvidence> = emptyList(),
        val blocker: String = "",
        val tasks: List<Task> = emptyList()
    )
    data class Note(val ts: Long, val text: String)
    data class TimelineEvent(val ts: Long, val type: String, val text: String, val action: String = "")
    data class Goal(
        val id: String, val title: String, val detail: String, val status: String,
        val plan: List<Step>, val notes: List<Note>, val createdAt: Long,
        val archivedAt: Long = 0, val nextAction: String = "", val nextActionAt: Long = 0,
        val blocker: String = "", val timeline: List<TimelineEvent> = emptyList()
    )

    private val _goals = MutableStateFlow<List<Goal>>(emptyList())
    val goals: StateFlow<List<Goal>> = _goals

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val store get() = StateStore.get(ctx)
    private val legacyFile get() = StateStore.goalsFile(ctx)

    init {
        load()
    }

    fun consumeMessage() {
        _message.value = null
    }

    /** 重读 goals 域（IO 线程，避免主线程 SQLite；页面 ON_RESUME/刷新/写入后调用）。 */
    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            _goals.value = readGoals()
        }
    }

    private fun readGoals(): List<Goal> = runCatching {
        parseGoalsJson(store.getJson(StateStore.domainGoals(), legacyFile, "[]"))
    }.getOrDefault(emptyList())

    /** 新建目标（行首缩进的步骤行=细分任务，可写「任务｜验收标准｜截止」；与 pyext/goals.add 同契约）。 */
    fun addGoal(title: String, detail: String, stepsText: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val t = title.trim()
            if (t.isEmpty()) return@launch
            val plan = buildPlan(stepsText)
            val now = System.currentTimeMillis() / 1000
            val timeline = JSONArray().put(JSONObject()
                .put("ts", now).put("type", "create").put("text", "立目标：$t"))
            val goal = JSONObject()
                .put("id", "g_${System.currentTimeMillis()}").put("title", t).put("detail", detail.trim())
                .put("status", "active").put("plan", plan).put("notes", JSONArray())
                .put("next_action", "").put("next_action_at", 0).put("blocker", "")
                .put("timeline", timeline).put("created_at", now).put("archived_at", 0)
            mutate { it.put(goal) }
            _goals.value = readGoals()
            _message.value = "目标已立：$t（每日 8:00 目标引擎自动推进并写验收证据）"
        }
    }

    /** 步骤状态切换：pending ↔ done（仅无细分任务的步骤；有 tasks 时由任务汇总，请用 toggleTask）。 */
    fun toggleStep(goalId: String, index: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            mutate { arr ->
                for (i in 0 until arr.length()) {
                    val g = arr.optJSONObject(i) ?: continue
                    if (g.optString("id") != goalId) continue
                    val plan = g.optJSONArray("plan") ?: continue
                    val step = plan.optJSONObject(index) ?: continue
                    val tasks = step.optJSONArray("tasks")
                    if (tasks != null && tasks.length() > 0) continue
                    val next = if (step.optString("status") == "done") "pending" else "done"
                    step.put("status", next)
                    val label = if (next == "done") "完成" else "回到待办"
                    appendTimeline(g, "step", "步骤${index + 1} $label：${step.optString("text")}", action = next)
                    if (next == "done" && step.optString("blocker").isNotBlank()) {
                        step.put("blocker", "")
                        appendTimeline(g, "blocker", "步骤${index + 1} 完成，卡点解除", "blocker")
                    }
                }
                arr
            }
            _goals.value = readGoals()
        }
    }

    /** 细分任务状态切换（pending ↔ done）；完成后清任务卡点并按任务汇总步骤状态。 */
    fun toggleTask(goalId: String, stepIndex: Int, taskIndex: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            mutate { arr ->
                for (i in 0 until arr.length()) {
                    val g = arr.optJSONObject(i) ?: continue
                    if (g.optString("id") != goalId) continue
                    val plan = g.optJSONArray("plan") ?: continue
                    val step = plan.optJSONObject(stepIndex) ?: continue
                    val tasks = step.optJSONArray("tasks") ?: continue
                    val task = tasks.optJSONObject(taskIndex) ?: continue
                    val next = if (task.optString("status") == "done") "pending" else "done"
                    task.put("status", next)
                    val label = if (next == "done") "完成" else "回到待办"
                    appendTimeline(
                        g, "task",
                        "任务${stepIndex + 1}.${taskIndex + 1} $label：${task.optString("text")}",
                        action = next, stepIndex = stepIndex, taskIndex = taskIndex
                    )
                    if (next == "done" && task.optString("blocker").isNotBlank()) {
                        task.put("blocker", "")
                        appendTimeline(
                            g, "blocker",
                            "任务${stepIndex + 1}.${taskIndex + 1} 完成，卡点解除",
                            "blocker", stepIndex = stepIndex, taskIndex = taskIndex
                        )
                    }
                    recomputeStepStatus(g, step, stepIndex)
                }
                arr
            }
            _goals.value = readGoals()
        }
    }

    /** 步骤有细分任务时按任务汇总状态（全 done→done；任一开工/完成→in_progress；全 pending→pending）。 */
    private fun recomputeStepStatus(g: JSONObject, step: JSONObject, stepIndex: Int) {
        val tasks = step.optJSONArray("tasks") ?: return
        if (tasks.length() == 0) return
        var allDone = true
        var anyStarted = false
        for (i in 0 until tasks.length()) {
            val st = tasks.optJSONObject(i)?.optString("status", "pending") ?: "pending"
            if (st != "done") allDone = false
            if (st == "done" || st == "in_progress") anyStarted = true
        }
        val next = when {
            allDone -> "done"
            anyStarted -> "in_progress"
            else -> "pending"
        }
        if (step.optString("status") == next) return
        step.put("status", next)
        val label = when (next) {
            "done" -> "完成"
            "in_progress" -> "进行中"
            else -> "回到待办"
        }
        appendTimeline(
            g, "step", "步骤${stepIndex + 1} 汇总$label：${step.optString("text")}",
            action = next, stepIndex = stepIndex
        )
        if (next == "done" && step.optString("blocker").isNotBlank()) {
            step.put("blocker", "")
            appendTimeline(g, "blocker", "步骤${stepIndex + 1} 完成，卡点解除", "blocker", stepIndex = stepIndex)
        }
    }

    fun archive(goalId: String, done: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis() / 1000
            mutate { arr ->
                for (i in 0 until arr.length()) {
                    val g = arr.optJSONObject(i) ?: continue
                    if (g.optString("id") != goalId) continue
                    g.put("status", if (done) "archived_done" else "archived")
                    g.put("archived_at", now)
                    val title = g.optString("title")
                    appendTimeline(
                        g, "archive",
                        if (done) "达成归档：$title" else "放弃归档：$title", "archive"
                    )
                }
                arr
            }
            _message.value = if (done) "已达成归档" else "已归档"
            _goals.value = readGoals()
        }
    }

    /** 读-改-写（fn 收到 JSONArray 可就地改或整体替换返回；StateStore 事务内原子落库）。 */
    private fun mutate(fn: (JSONArray) -> JSONArray) {
        store.mutateJson(StateStore.domainGoals(), legacyFile, "[]") { current ->
            val arr = runCatching { JSONArray(current) }.getOrNull() ?: JSONArray()
            fn(arr).toString(1)
        }
    }

    private fun appendTimeline(
        g: JSONObject, type: String, text: String, action: String? = null,
        stepIndex: Int? = null, taskIndex: Int? = null
    ) {
        var tl = g.optJSONArray("timeline")
        if (tl == null) {
            tl = JSONArray()
            val notes = g.optJSONArray("notes")
            if (notes != null) {
                for (i in 0 until notes.length()) {
                    val n = notes.optJSONObject(i) ?: continue
                    tl.put(JSONObject().put("ts", n.optLong("ts")).put("type", "note")
                        .put("text", n.optString("text")))
                }
            }
        }
        val ev = JSONObject().put("ts", System.currentTimeMillis() / 1000)
            .put("type", type).put("text", text)
        if (action != null) ev.put("action", action)
        if (stepIndex != null) ev.put("step_index", stepIndex)
        if (taskIndex != null) ev.put("task_index", taskIndex)
        tl.put(ev)
        val trimmed = JSONArray()
        val from = maxOf(0, tl.length() - TIMELINE_CAP)
        for (i in from until tl.length()) trimmed.put(tl.get(i))
        g.put("timeline", trimmed)
    }

    companion object {
        private const val TIMELINE_CAP = 80

        private fun splitStepLine(line: String): Pair<String, String> {
            val idx = line.indexOfFirst { it == '｜' || it == '|' }
            if (idx <= 0) return line.trim() to ""
            val left = line.substring(0, idx).trim()
            val right = line.substring(idx + 1).trim()
            return if (left.isEmpty() || right.isEmpty()) line.trim() to ""
            else left to right.take(200)
        }

        private fun splitTaskLine(line: String): Triple<String, String, String> {
            val parts = line.split('｜', '|').map { it.trim() }
            val text = parts.getOrElse(0) { "" }
            val acceptance = parts.getOrElse(1) { "" }.take(200)
            val due = parts.getOrElse(2) { "" }.take(32)
            return Triple(text, acceptance, due)
        }

        /** 解析新建目标输入：顶层行=阶段步骤「步骤｜验收标准」；行首缩进（可带 - * ·）=上一步的细分任务「任务｜验收标准｜截止」。 */
        internal fun buildPlan(stepsText: String): JSONArray {
            val plan = JSONArray()
            stepsText.lines().forEach { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return@forEach
                val indented = raw.firstOrNull()?.let { it == ' ' || it == '\t' } == true
                val body = if (indented) {
                    trimmed.removePrefix("-").removePrefix("*").removePrefix("·").trim()
                } else {
                    trimmed
                }
                if (body.isEmpty()) return@forEach
                if (indented && plan.length() > 0) {
                    val step = plan.optJSONObject(plan.length() - 1) ?: return@forEach
                    val (text, acceptance, due) = splitTaskLine(body)
                    if (text.isNotBlank()) {
                        var tasks = step.optJSONArray("tasks")
                        if (tasks == null) {
                            tasks = JSONArray()
                            step.put("tasks", tasks)
                        }
                        tasks.put(JSONObject().put("text", text).put("status", "pending")
                            .put("acceptance", acceptance).put("evidence", JSONArray())
                            .put("blocker", "").put("due", due))
                    }
                    return@forEach
                }
                val (text, acceptance) = splitStepLine(body)
                if (text.isNotBlank()) {
                    plan.put(JSONObject().put("text", text).put("status", "pending")
                        .put("acceptance", acceptance).put("evidence", JSONArray())
                        .put("blocker", "").put("tasks", JSONArray()))
                }
            }
            return plan
        }

        private fun parseEvidenceArray(arr: JSONArray?): List<GoalEvidence> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val summary = o.optString("summary").trim()
                if (summary.isEmpty()) return@mapNotNull null
                GoalEvidence(
                    ts = o.optLong("ts"),
                    kind = o.optString("kind", "manual").ifBlank { "manual" },
                    summary = summary,
                    ref = o.optString("ref").trim()
                )
            }
        }

        private fun parseTimeline(goalObj: JSONObject, notes: List<Note>): List<TimelineEvent> {
            val arr = goalObj.optJSONArray("timeline")
            val out = ArrayList<TimelineEvent>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("text").trim()
                    if (text.isEmpty()) continue
                    out += TimelineEvent(
                        ts = o.optLong("ts"),
                        type = o.optString("type", "note").ifBlank { "note" },
                        text = text,
                        action = o.optString("action")
                    )
                }
            }
            if (arr == null) {
                notes.forEach { out += TimelineEvent(it.ts, "note", it.text) }
            }
            return out.sortedBy { it.ts }
        }

        /** 解析 goals 域 JSON（缺 2.0 字段的旧目标安全降级：timeline 用 notes 播种）。 */
        internal fun parseGoalsJson(json: String): List<Goal> = runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) return@mapNotNull null
                val planArr = o.optJSONArray("plan")
                val plan = (0 until (planArr?.length() ?: 0)).mapNotNull { j ->
                    val s = planArr?.optJSONObject(j) ?: return@mapNotNull null
                    val tasksArr = s.optJSONArray("tasks")
                    val tasks = (0 until (tasksArr?.length() ?: 0)).mapNotNull { k ->
                        val t = tasksArr?.optJSONObject(k) ?: return@mapNotNull null
                        val taskText = t.optString("text").trim()
                        if (taskText.isEmpty()) return@mapNotNull null
                        Task(
                            text = taskText,
                            status = t.optString("status", "pending").ifBlank { "pending" },
                            acceptance = t.optString("acceptance"),
                            evidence = parseEvidenceArray(t.optJSONArray("evidence")),
                            blocker = t.optString("blocker"),
                            due = t.optString("due")
                        )
                    }
                    Step(
                        text = s.optString("text"),
                        status = s.optString("status", "pending"),
                        acceptance = s.optString("acceptance"),
                        evidence = parseEvidenceArray(s.optJSONArray("evidence")),
                        blocker = s.optString("blocker"),
                        tasks = tasks
                    )
                }
                val notesArr = o.optJSONArray("notes")
                val notes = (0 until (notesArr?.length() ?: 0)).mapNotNull { j ->
                    val n = notesArr?.optJSONObject(j) ?: return@mapNotNull null
                    Note(n.optLong("ts"), n.optString("text"))
                }
                Goal(
                    id = id,
                    title = o.optString("title"),
                    detail = o.optString("detail"),
                    status = o.optString("status", "active"),
                    plan = plan,
                    notes = notes,
                    createdAt = o.optLong("created_at"),
                    archivedAt = o.optLong("archived_at"),
                    nextAction = o.optString("next_action"),
                    nextActionAt = o.optLong("next_action_at"),
                    blocker = o.optString("blocker"),
                    timeline = parseTimeline(o, notes)
                )
            }
        }.getOrDefault(emptyList())

        private fun dayRange(nowMs: Long, tz: TimeZone): Pair<Long, Long> {
            val cal = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val start = cal.timeInMillis
            cal.add(Calendar.DAY_OF_YEAR, 1)
            return start to cal.timeInMillis
        }

        /** 今日实际落地：今天完成/推进的步骤数 + 细分任务完成数 + 今天写回的验收证据条数。 */
        internal fun dailySummary(
            goal: Goal,
            nowMs: Long = System.currentTimeMillis(),
            tz: TimeZone = TimeZone.getDefault()
        ): GoalDailySummary {
            val (start, end) = dayRange(nowMs, tz)
            val doneSteps = goal.timeline.count {
                it.type == "step" && it.action == "done" && it.ts * 1000L in start until end
            }
            val doneTasks = goal.timeline.count {
                it.type == "task" && it.action == "done" && it.ts * 1000L in start until end
            }
            val evidenceCount = goal.plan.sumOf { step ->
                step.evidence.count { it.ts * 1000L in start until end } +
                    step.tasks.sumOf { task ->
                        task.evidence.count { it.ts * 1000L in start until end }
                    }
            }
            return GoalDailySummary(doneSteps, evidenceCount, doneTasks)
        }

        /** 近 7 天（含今天）每日活动事件数（时间线事件，旧→新共 7 格）。 */
        internal fun weeklyActivity(
            goal: Goal,
            nowMs: Long = System.currentTimeMillis(),
            tz: TimeZone = TimeZone.getDefault()
        ): List<Int> {
            val cal = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, -6)
            }
            val starts = LongArray(7)
            val ends = LongArray(7)
            for (i in 0 until 7) {
                starts[i] = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, 1)
                ends[i] = cal.timeInMillis
            }
            val counts = IntArray(7)
            goal.timeline.forEach { ev ->
                val ms = ev.ts * 1000L
                if (ms <= 0) return@forEach
                for (i in 0 until 7) {
                    if (ms in starts[i] until ends[i]) {
                        counts[i]++
                        break
                    }
                }
            }
            return counts.toList()
        }
    }
}
