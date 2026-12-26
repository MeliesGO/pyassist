package com.pyassist.trigger.watch

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Watch 运行时原语的纯逻辑内核（docs/Watch运行时原语方案.md §3 契约）：configJson 解析归一化、
 * 观察资源 URI 解析、谓词 AND 评估、三语义（becomes/remains/changes）状态机、动作文案模板展开。
 * 全部为纯 Kotlin 函数/数据类（禁 android.* import），JVM 单测直测（WatchCoreTest）。
 * 契约变更必须同步方案文档 §3 与 WatchCoreTest。
 */

// ---- 配置契约（kotlinx-serialization；unknown keys 容忍——agent 生成的配置向前兼容） ----

/** 单条谓词：snapshot[key] 与 value 按 op 比较。exists 忽略 value（只看 key 是否出现在快照）。 */
@Serializable
data class WatchPredicate(
    val key: String = "",
    val op: String = WatchCore.OP_EQ,
    val value: JsonElement? = null,
) {
    /** 人类可读摘要（evidence/未满足原因用），如「level lt 20」。 */
    fun summary(): String =
        if (op == WatchCore.OP_EXISTS) "$key exists" else "$key ${op} ${value?.toString().orEmpty()}"

    /** 对快照评估：key 缺失一律 false（exists 除外）；数值双侧可解析按数值比，否则字符串比。 */
    fun eval(snapshot: Map<String, String>): Boolean {
        val k = key.trim()
        if (k.isEmpty()) return false
        val actual = snapshot[k]
        if (op == WatchCore.OP_EXISTS) return actual != null
        if (actual == null) return false
        val expected = value?.jsonAsString() ?: return false
        return when (op) {
            WatchCore.OP_EQ -> compare(actual, expected) { a, b -> a == b }
            WatchCore.OP_NE -> !compare(actual, expected) { a, b -> a == b }
            WatchCore.OP_GT -> compareNum(actual, expected) { a, b -> a > b }
            WatchCore.OP_GTE -> compareNum(actual, expected) { a, b -> a >= b }
            WatchCore.OP_LT -> compareNum(actual, expected) { a, b -> a < b }
            WatchCore.OP_LTE -> compareNum(actual, expected) { a, b -> a <= b }
            WatchCore.OP_CONTAINS -> actual.contains(expected)
            else -> false
        }
    }

    /** 等值比较：两侧均为合法数字时按数值（"20"=="20.0"），否则字符串精确比较。 */
    private fun compare(a: String, b: String, f: (String, String) -> Boolean): Boolean {
        val na = a.trim().toDoubleOrNull()
        val nb = b.trim().toDoubleOrNull()
        return if (na != null && nb != null) na == nb else f(a, b)
    }

    private fun compareNum(a: String, b: String, f: (Double, Double) -> Boolean): Boolean {
        val na = a.trim().toDoubleOrNull() ?: return false
        val nb = b.trim().toDoubleOrNull() ?: return false
        return f(na, nb)
    }
}

/** 命中动作（v1 三型：notify/script/workflow；agent/webhook/verify 后续 Step）。 */
@Serializable
data class WatchAction(
    val type: String = WatchCore.ACTION_NOTIFY,
    val message: String = "",
    val scriptId: Long = 0,
    val workflowId: Long = 0,
)

/** 防骚扰策略：命中冷却 + 当日配额 + notify 静默。 */
@Serializable
data class WatchPolicy(
    val cooldownMinutes: Int = 60,
    val maxPerDay: Int = 5,
    val silent: Boolean = false,
)

/** Watch 配置（watches.configJson）。 */
@Serializable
data class WatchConfig(
    val semantic: String = WatchCore.SEM_BECOMES,
    val remainMinutes: Int = 0,
    val conditions: List<WatchPredicate> = emptyList(),
    val action: WatchAction = WatchAction(),
    val policy: WatchPolicy = WatchPolicy(),
    /** 预留：语义判定的自然语言条件（Step 4 接 llmJudge/internal:assistant，v1 出现即拒绝落库）。 */
    @SerialName("semantic_query") val semanticQuery: String = "",
)

/** JsonElement → 比较用字符串（仅接受原始类型；对象/数组不可比较返回 null）。 */
private fun JsonElement.jsonAsString(): String? =
    (this as? JsonPrimitive)?.let { p -> p.contentOrNullSafe() }

private fun JsonPrimitive.contentOrNullSafe(): String? =
    when {
        isString -> content
        booleanOrNull != null -> content
        doubleOrNull != null -> content
        else -> null
    }

/**
 * Watch 纯函数收口：词表常量 + 配置归一化 + 资源 URI 解析 + 谓词评估 + 语义状态机 + 模板展开。
 */
object WatchCore {

    // 语义词表
    const val SEM_BECOMES = "becomes"   // false→true 沿触发
    const val SEM_REMAINS = "remains"   // 连续成立 N 分钟触发
    const val SEM_CHANGES = "changes"   // 观察键变化触发（reaches 由 becomes+数值谓词覆盖，不设独立语义）
    val SEMANTICS = setOf(SEM_BECOMES, SEM_REMAINS, SEM_CHANGES)

    // 谓词 op 词表
    const val OP_EQ = "eq"
    const val OP_NE = "ne"
    const val OP_GT = "gt"
    const val OP_GTE = "gte"
    const val OP_LT = "lt"
    const val OP_LTE = "lte"
    const val OP_CONTAINS = "contains"
    const val OP_EXISTS = "exists"
    val OPS = setOf(OP_EQ, OP_NE, OP_GT, OP_GTE, OP_LT, OP_LTE, OP_CONTAINS, OP_EXISTS)

    // 动作类型词表
    const val ACTION_NOTIFY = "notify"
    const val ACTION_SCRIPT = "script"
    const val ACTION_WORKFLOW = "workflow"
    val ACTION_TYPES = setOf(ACTION_NOTIFY, ACTION_SCRIPT, ACTION_WORKFLOW)

    private val json = Json { ignoreUnknownKeys = true }

    /** 配置 → 规范 JSON（桥面归一化回写用：丢未知键、补默认值，落库恒存规范形）。 */
    fun encodeConfig(cfg: WatchConfig): String = json.encodeToString(WatchConfig.serializer(), cfg)

    // ---- 配置归一化 ----

    /** 解析 + 校验，返回 (config, 错误原因)；成功时 error 为 null（失败整条拒绝，不部分接受）。 */
    fun parseConfig(jsonStr: String): Pair<WatchConfig?, String?> {
        val cfg = try {
            json.decodeFromString<WatchConfig>(jsonStr)
        } catch (t: Throwable) {
            return null to "配置 JSON 非法：${t.message}"
        }
        val err = validate(cfg)
        return if (err == null) cfg to null else null to err
    }

    /** 校验：null=通过，否则错误原因。 */
    fun validate(cfg: WatchConfig): String? {
        if (cfg.semantic !in SEMANTICS) return "未知语义：${cfg.semantic}"
        if (cfg.semantic == SEM_REMAINS && cfg.remainMinutes !in 1..1440) return "remains 需要 remainMinutes 在 1..1440"
        cfg.conditions.forEach { c ->
            if (c.key.isBlank()) return "条件缺 key"
            if (c.op !in OPS) return "未知 op：${c.op}"
            if (c.op != WatchCore.OP_EXISTS && c.value?.jsonAsString() == null) return "条件 ${c.key} 缺 value 或 value 非原始类型"
        }
        if (cfg.action.type !in ACTION_TYPES) return "未知动作类型：${cfg.action.type}"
        when (cfg.action.type) {
            ACTION_NOTIFY -> if (cfg.action.message.isBlank()) return "notify 动作缺 message"
            ACTION_SCRIPT -> if (cfg.action.scriptId <= 0) return "script 动作缺 scriptId"
            ACTION_WORKFLOW -> if (cfg.action.workflowId <= 0) return "workflow 动作缺 workflowId"
        }
        if (cfg.policy.cooldownMinutes < 0) return "cooldownMinutes 不能为负"
        if (cfg.policy.maxPerDay < 0) return "maxPerDay 不能为负"
        if (cfg.semanticQuery.length > 500) return "semantic_query 过长（≤500 字符）"
        return null
    }

    // ---- 观察资源 URI ----

    /** 解析 `<kind>://<target>`，非法返回 null。kind 词表由 WatchObservers 决定，这里只管形态。 */
    fun parseResource(uri: String): Pair<String, String>? {
        val m = Regex("^([a-z]+)://(.+)$").matchEntire(uri.trim()) ?: return null
        val target = m.groupValues[2].trim()
        if (target.isEmpty()) return null
        return m.groupValues[1] to target
    }

    // ---- 事件观察匹配（事件即评路径用，纯函数） ----

    /**
     * watch 的 resource 是否订阅了这次事件。notify 事件（eventKey=包名）：notify://<pkg> 精确匹配、
     * notify://all 通配；file 事件（eventKey=工作区相对目录）：file://ws/<dir> 匹配 ==dir 或其子树
     * （为将来递归观察预留，尾斜杠归一化）。device/dspace 无事件通路（纯轮询）恒 false。
     */
    fun eventMatches(resource: String, eventKind: String, eventKey: String): Boolean {
        val (kind, target0) = parseResource(resource) ?: return false
        if (kind != eventKind) return false
        return when (kind) {
            "notify" -> target0 == "all" || target0 == eventKey
            "file" -> {
                val target = target0.trimEnd('/')
                eventKey == target || eventKey.startsWith("$target/")
            }
            else -> false
        }
    }

    // ---- 谓词评估 ----

    /** 全条件 AND 评估：返回 (是否全真, 首个未满足的人类可读摘要)。空条件 = 真。 */
    fun evalPredicates(conditions: List<WatchPredicate>, snapshot: Map<String, String>): Pair<Boolean, String> {
        for (c in conditions) {
            if (!c.eval(snapshot)) return false to c.summary() +
                (snapshot[c.key.trim()]?.let { "（实际 $it）" } ?: "（快照无此键）")
        }
        return true to ""
    }

    /** 动作文案模板展开：`{key}` 替换为快照值，缺键保留字面（让用户看出配置错了）。 */
    fun expandTemplate(tpl: String, snapshot: Map<String, String>): String =
        Regex("\\{([A-Za-z0-9_]+)\\}").replace(tpl) { m -> snapshot[m.groupValues[1]] ?: m.value }

    // ---- 三语义状态机 ----

    /** 状态机输入：来自 WatchEntity 的持久化运行态列。 */
    data class MachineState(
        val edgeState: Boolean,      // 上次谓词结果
        val firstTrueAt: Long,       // 本次连续成立起点（0=未成立）
        val firedEpisode: Boolean,   // 本成立周期是否已触发过
        val lastFiredAt: Long,
        val fireCount: Int,
        val fireCountDate: String,
    )

    /** 状态机输出：是否触发动作 + 人类可读原因 + 回写实体的新运行态（fireCountDelta=1 表示命中计数 +1）。 */
    data class Decision(
        val fire: Boolean,
        val reason: String,
        val edgeState: Boolean,
        val firstTrueAt: Long,
        val firedEpisode: Boolean,
        val fireCountDelta: Int,
    )

    /**
     * 一次观察的完整裁决：谓词 AND → 语义状态机 → 冷却闸 → 当日配额闸。
     * 抑制语义：becomes 的沿被冷却/配额消耗不补发（过期命中无意义，edgeState 照常推进）；
     * remains 冷却拦截不消耗成立周期（冷却过后仍成立则补发一次，firedEpisode 只在真正动作时置位）；
     * changes 的抑制不重放（下次变化重新判定）。
     */
    fun evaluate(
        cfg: WatchConfig,
        snapshot: Map<String, String>,
        lastSnapshot: Map<String, String>,
        state: MachineState,
        now: Long,
        todayIso: String,
    ): Decision {
        val (cond, failWhy) = evalPredicates(cfg.conditions, snapshot)
        return evaluateWithCond(cfg, cond, failWhy, snapshot, lastSnapshot, state, now, todayIso)
    }

    /**
     * 引擎预计算条件入口：谓词 AND 之外还想 AND 其他判定源时用——语义条件（WatchEngine 里的
     * llmJudge，先过确定性谓词做成本预筛）与 web:// 巡查（verdict=hit 即条件成立）都落到这里，
     * 三语义状态机与闸门行为完全一致。condFailReason 是 cond=false 时的人类可读原因。
     */
    fun evaluateWithCond(
        cfg: WatchConfig,
        cond: Boolean,
        condFailReason: String,
        snapshot: Map<String, String>,
        lastSnapshot: Map<String, String>,
        state: MachineState,
        now: Long,
        todayIso: String,
    ): Decision {
        var fire0 = false
        var reason = ""
        var edge = state.edgeState
        var firstTrue = state.firstTrueAt
        var firedEp = state.firedEpisode
        when (cfg.semantic) {
            SEM_BECOMES -> {
                fire0 = cond && !state.edgeState
                edge = cond
                if (fire0) reason = "条件成立（becomes 沿触发）"
            }
            SEM_REMAINS -> {
                edge = cond
                if (cond) {
                    firstTrue = if (state.edgeState && state.firstTrueAt > 0) state.firstTrueAt else now
                    fire0 = !state.firedEpisode && now - firstTrue >= cfg.remainMinutes * 60_000L
                    if (fire0) reason = "条件已持续成立 ${cfg.remainMinutes} 分钟（remains）"
                } else {
                    firstTrue = 0
                    firedEp = false
                }
            }
            SEM_CHANGES -> {
                // 无条件=全键对比，但排除 ts（dspace/notify 快照自带 ts，每次观察必变——
                // 不排除会让 changes 语义退化成"每轮必发"，靠冷却限成定时炸弹）
                val keys = if (cfg.conditions.isEmpty()) snapshot.keys.filter { it != "ts" }
                           else cfg.conditions.map { it.key.trim() }
                val changed = keys.filter { snapshot[it] != lastSnapshot[it] }
                fire0 = lastSnapshot.isNotEmpty() && changed.isNotEmpty()
                if (fire0) reason = "观察键变化：${changed.joinToString(",")}"
            }
        }
        if (!fire0) {
            if (reason.isEmpty()) {
                reason = if (cond) "条件成立，等待语义（${cfg.semantic}）" else "条件未满足：$condFailReason"
            }
            return Decision(false, reason, edge, firstTrue, firedEp, 0)
        }
        val cdMs = cfg.policy.cooldownMinutes * 60_000L
        if (cdMs > 0 && state.lastFiredAt > 0 && now - state.lastFiredAt < cdMs) {
            val remainMin = ((cdMs - (now - state.lastFiredAt)) + 59_999L) / 60_000L
            return Decision(false, "命中但冷却中（约剩 ${remainMin} 分钟）", edge, firstTrue, firedEp, 0)
        }
        val cnt = if (state.fireCountDate == todayIso) state.fireCount else 0
        if (cfg.policy.maxPerDay > 0 && cnt >= cfg.policy.maxPerDay) {
            return Decision(false, "命中但今日配额用尽（$cnt/${cfg.policy.maxPerDay}）", edge, firstTrue, firedEp, 0)
        }
        return Decision(true, reason, edge, firstTrue, firedEp, 1)
    }
}
