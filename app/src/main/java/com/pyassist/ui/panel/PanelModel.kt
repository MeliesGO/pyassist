package com.pyassist.ui.panel

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 面板 2.0 数据模型（docs/面板2.0方案.md §四）：kotlinx-serialization 多态 JSON，
 * type 字段即 classDiscriminator；读写一行，替代旧 snakeyaml 手写解析。
 */

@Serializable
@Immutable
data class PanelSpec2(
    val name: String = "面板",
    val icon: String = "📱",
    val columns: Int = 2,
    val sections: List<SectionSpec2> = emptyList(),
    /** 面板 4.0 R1：数据源（轮询脚本/HTTP），写入统一状态仓，卡片绑定对来源透明。 */
    val sources: List<PanelSource3> = emptyList()
)

/**
 * 数据源（面板 4.0 R1）：type=script（every 秒轮询面板脚本，panel.set 落状态）
 * / http（every 秒 GET url，响应 JSON 按 keys（状态键→点路径）映射写状态）
 * / dataspace（A+B Phase 1：只读查询 files/dataspace.db 的空间行，JSON 数组写状态键，趋势图数据面）。
 * every=0 仅面板打开时执行一次；失败静默（Log），不打扰卡面。
 */
@Serializable
@Immutable
data class PanelSource3(
    val id: String,
    val type: String = "script",
    val script: String = "",
    val url: String = "",
    val every: Int = 0,
    val keys: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    /** type=dataspace：数据空间名（脚本侧 pyext.dspace.append(space, ...) 的 space）。 */
    val space: String = "",
    /** type=dataspace：只取最近 N 秒（0=全部）。 */
    val sinceSecs: Long = 0,
    /** type=dataspace：写入的状态键（缺省=space 名）；值为行对象 JSON 数组（旧→新，行含 ts 与数据字段）。 */
    val key: String = ""
) {
    /** dataspace 源实际写入的状态键。 */
    val effectiveKey: String get() = key.ifBlank { space }
}

@Serializable
@Immutable
data class SectionSpec2(val title: String = "", val cards: List<CardSpec2> = emptyList())

/** 卡片基类：所有卡片共用 id/label/icon 三个定位字段 + device（跨端：空=本机，非空=配对设备名）。 */
@Serializable
sealed class CardSpec2 {
    abstract val id: String
    abstract val label: String
    abstract val icon: String

    /** 目标设备名（空=本机执行；非空=经 RemoteApi 调配对设备的暴露脚本）。 */
    abstract val device: String
}

/** 开关卡：点卡=切换并执行，binding 指定开关值写入的参数名。 */
@Serializable
@SerialName("toggle")
@Immutable
data class ToggleCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val binding: String = "",
    val stateKey: String = ""
) : CardSpec2()

/** 滑条卡：拖动实时回显，松手才执行（防脚本风暴）。 */
@Serializable
@SerialName("slider")
@Immutable
data class SliderCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val binding: String = "",
    val min: Float = 0f,
    val max: Float = 100f,
    val step: Float = 1f,
    val unit: String = "",
    val stateKey: String = ""
) : CardSpec2()

/** 档位卡：enum 参数 → SegmentedButton，点档位=带该值执行。 */
@Serializable
@SerialName("segmented")
@Immutable
data class SegmentedCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val binding: String = "",
    val options: List<String> = emptyList(),
    val stateKey: String = ""
) : CardSpec2()

/** 动作卡：大图标磁贴，点按执行；sendState 为旧面板迁移专用（extras 合并全部状态值）。 */
@Serializable
@SerialName("action")
@Immutable
data class ActionCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val confirm: String = "",
    val color: String = "primary",
    val sendState: Boolean = false
) : CardSpec2()

/** 场景卡：脚本序列（P1 仅渲染，序列执行 P3 提供）。 */
/** 场景卡：脚本序列。R2：mode=serial（默认，顺序执行）/parallel（全部并发）；全局互斥已放开（多场景可并发）。 */
@Serializable
@SerialName("scene")
@Immutable
data class SceneCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val confirm: String = "",
    val mode: String = "serial",
    val steps: List<SceneStep2> = emptyList()
) : CardSpec2()

@Serializable
@Immutable
data class SceneStep2(
    val label: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    /** R2 执行条件表达式（"$mode == 'home'"）；空 = 无条件。false 跳过该步。 */
    @SerialName("when") val cond: String = "",
    /** R2：失败中止场景（默认 false 保持既有「失败继续」语义）。 */
    val abortOnFail: Boolean = false
)

/** 状态卡：只读行，stateScript 为可选查询脚本（点刷新执行）。 */
@Serializable
@SerialName("status")
@Immutable
data class StatusCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val stateKey: String = "",
    val stateScript: String = "",
    val unit: String = ""
) : CardSpec2()

/** 输出卡：展示 pyassist.panel.log() 追加的日志（P1 全面板共享一份日志）。 */
@Serializable
@SerialName("output")
@Immutable
data class OutputCard2(
    override val id: String = "",
    override val label: String = "输出",
    override val icon: String = "",
override val device: String = "",
) : CardSpec2()

/** 网页卡：内嵌 WebView 展示 URL（本地 dashboard / Home Assistant / 摄像头页面）；无脚本无状态。 */
@Serializable
@Immutable
@SerialName("web")
data class WebCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    /** 目标 URL（仅 http/https，其他 scheme 渲染层拒载并提示）。 */
    val url: String = "",
    /** WebView 高度 dp。 */
    val height: Int = 220
) : CardSpec2()

/**
 * 自定义卡：封闭词表 + 固定槽位的拼装卡（方案 §三·CustomCard），
 * 合法性由 [CustomCardValidator] 强制，坏卡标红不炸面板。
 */
@Serializable
@SerialName("custom")
@Immutable
data class CustomCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    val layout: String = "tile",
    val subtitle: String = "",
    val state: StateRuleSpec2? = null,
    val badges: List<BadgeSpec2> = emptyList(),
    val progress: ProgressSpec2? = null,
    val actions: List<CustomAction2> = emptyList(),
    val tap: CustomAction2? = null,
    val confirm: String = ""
) : CardSpec2()

@Serializable
@Immutable
data class StateRuleSpec2(val key: String = "", val rules: List<StateRule2> = emptyList())

/** eq 为空且 default=true = 默认规则；color 只允许语义 token（校验器强制，禁止裸 hex）。 */
@Serializable
@Immutable
data class StateRule2(
    val eq: String = "",
    val color: String = "",
    val icon: String = "",
    val label: String = "",
    val default: Boolean = false
)

@Serializable
@Immutable
data class BadgeSpec2(val text: String = "", val color: String = "tertiary")

@Serializable
@Immutable
data class ProgressSpec2(val key: String = "", val max: Float = 100f, val unit: String = "")

@Serializable
@Immutable
data class CustomAction2(
    val icon: String = "",
    val label: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap()
)

/** CustomCard 字段白名单（词表封闭，校验器据此拦截未知字段）。 */
val CUSTOM_CARD_FIELDS = setOf(
    "type", "id", "label", "icon", "layout", "subtitle", "state",
    "badges", "progress", "actions", "tap", "confirm", "device"
)
val STATE_RULE_FIELDS = setOf("eq", "color", "icon", "label", "default")
val COLOR_TOKENS = setOf(
    "active", "idle", "running", "error", "primary", "secondary", "tertiary", "surface"
)

/** 面板加载结果：坏卡与原因逐条携带，渲染层据此标红，不炸整面板。 */
@Immutable
data class PanelLoadResult(
    val spec: PanelSpec2,
    val sections: List<SectionLoadResult>,
    /** 根对象里模型不认识的额外字段（前向兼容）：persist 回写时原样保留，防一次保存抹掉新字段。 */
    val extraRoot: Map<String, JsonElement> = emptyMap()
)

@Immutable
data class SectionLoadResult(
    val title: String,
    val cards: List<CardLoadResult>
)

@Immutable
data class CardLoadResult(
    val card: CardSpec2?,
    val raw: JsonObject?,
    val error: String
)

/** 面板 JSON 读写与旧 YAML 迁移入口。 */
object PanelStore {

    /** 宽松解析：未知字段忽略（前向兼容）；custom 卡的词表封闭由校验器负责。 */
    val json = Json { ignoreUnknownKeys = true }

    /**
     * 加载面板 JSON：根字段手工提取，逐卡独立解码——单卡损坏只丢该卡并记录原因。
     * 调用方向：Kotlin 渲染层 → 面板 JSON 文件。
     */
    fun load(file: File): PanelLoadResult {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val sections = mutableListOf<SectionLoadResult>()
        val secArr = root["sections"] as? JsonArray
        for (secEl in secArr?.jsonArray ?: emptyList()) {
            val secObj = secEl as? JsonObject ?: continue
            val cards = mutableListOf<CardLoadResult>()
            val cardArr = secObj["cards"] as? JsonArray
            for (cardEl in cardArr?.jsonArray ?: emptyList()) {
                val cardObj = cardEl as? JsonObject
                if (cardObj == null) {
                    cards.add(CardLoadResult(null, null, "卡片不是 JSON 对象"))
                    continue
                }
                val hint = cardObj.str("label") ?: cardObj.str("id") ?: "未命名"
                val type = cardObj.str("type") ?: "?"
                val card = try {
                    json.decodeFromJsonElement<CardSpec2>(cardEl)
                } catch (e: Exception) {
                    null
                }
                if (card == null) {
                    cards.add(CardLoadResult(null, cardObj, "卡「$hint」(type=$type) 解析失败：字段或 type 不合法"))
                } else {
                    cards.add(CardLoadResult(card, cardObj, ""))
                }
            }
            sections.add(SectionLoadResult(secObj.str("title") ?: "", cards))
        }
        // spec.sections 必须带上合法卡（坏卡被过滤）——渲染层以 spec.sections 为唯一事实来源
        val spec = PanelSpec2(
            name = root.str("name") ?: "面板",
            icon = root.str("icon") ?: "📱",
            // B8：columns=0 = 宽度自适应（渲染层 GridCells.Adaptive 分支此前因钳制不可达）；缺省仍 2
            columns = root.str("columns")?.toIntOrNull()?.coerceIn(0, 3) ?: 2,
            sections = sections.map { SectionSpec2(it.title, it.cards.mapNotNull { c -> c.card }) },
            sources = (root["sources"] as? JsonArray)?.let { arr ->
                runCatching {
                    json.decodeFromJsonElement<List<PanelSource3>>(arr)
                }.getOrDefault(emptyList())
            } ?: emptyList()
        )
        return PanelLoadResult(
            spec, sections,
            extraRoot = root.filterKeys { it !in setOf("name", "icon", "columns", "sections", "sources") }
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString || it.content.isNotEmpty() }?.content

    /** 保存（原子写：tmp + rename，防并发写坏面板）。
     *  badCards：加载时解析失败的卡（分区 title → 原始 JSON），按分区名插回原分区末尾——
     *  B9：persist 全量重写 panel.json 时不再静默抹掉坏卡定义（数据丢失不可逆）。
     *  extraRoot：load 时记住的模型外根字段，原样写回（前向兼容不被 persist 抹掉）。 */
    fun save(file: File, spec: PanelSpec2, badCards: Map<String, List<JsonObject>> = emptyMap(),
             extraRoot: Map<String, JsonElement> = emptyMap()) {
        val encoded = json.encodeToJsonElement(PanelSpec2.serializer(), spec).jsonObject
        val withExtra = if (extraRoot.isEmpty()) encoded
        else JsonObject(encoded + extraRoot.filterKeys { it !in encoded.keys })
        val text = if (badCards.isEmpty()) {
            withExtra.toString()
        } else {
            val secs = (withExtra["sections"] as? JsonArray) ?: JsonArray(emptyList())
            val used = mutableSetOf<String>()
            val merged = secs.map { secEl ->
                val secObj = secEl.jsonObject
                val title = (secObj["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                val bad = if (title in used) emptyList() else badCards[title].orEmpty()
                if (bad.isEmpty()) {
                    secObj
                } else {
                    used += title
                    val cards = (secObj["cards"] as? JsonArray) ?: JsonArray(emptyList())
                    JsonObject(secObj + ("cards" to JsonArray(cards + bad)))
                }
            }
            // 分区被改名/删除后对不上号的坏卡：塞进第一个分区末尾；一个分区都没有则新建「待修复」分区
            val orphans = badCards.filterKeys { it !in used }.values.flatten()
            val finalSecs = when {
                orphans.isEmpty() -> merged
                merged.isNotEmpty() -> {
                    val first = merged[0].jsonObject
                    val cards = (first["cards"] as? JsonArray) ?: JsonArray(emptyList())
                    listOf(JsonObject(first + ("cards" to JsonArray(cards + orphans)))) + merged.drop(1)
                }
                else -> listOf(
                    JsonObject(
                        mapOf(
                            "title" to kotlinx.serialization.json.JsonPrimitive("待修复"),
                            "cards" to JsonArray(orphans)
                        )
                    )
                )
            }
            JsonObject(withExtra + ("sections" to JsonArray(finalSecs))).toString()
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    /** 扫描面板目录（列表页/桌面小组件共用）：panel.json 优先，yaml 走 legacy 头解析。 */
    fun scanPanels(scriptsDir: File): List<Triple<String, String, File>> {
        val out = mutableListOf<Triple<String, String, File>>()
        val dirs = scriptsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return out
        for (dir in dirs) {
            val jsonPanel = File(dir, "panel.json")
            val yamlPanel = File(dir, "panel.yaml")
            val f = when {
                jsonPanel.exists() -> jsonPanel
                yamlPanel.exists() -> yamlPanel
                else -> continue
            }
            try {
                val header = if (f.extension == "json") readHeader(f) else {
                    val legacy = PanelLegacyParser.parse(f)
                    (legacy?.name ?: "面板") to (legacy?.icon ?: "📱")
                }
                out.add(Triple(header.first, header.second, f))
            } catch (_: Exception) {
            }
        }
        return out
    }

    /** 读面板头（名称/图标），供列表页扫描，不解析卡片。 */
    fun readHeader(file: File): Pair<String, String> {
        return try {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            (root.str("name") ?: "面板") to (root.str("icon") ?: "📱")
        } catch (_: Exception) {
            "面板" to "📱"
        }
    }

    /**
     * 旧 panel.yaml 一次性迁移：解析成功则写同目录 panel.json（yaml 保留作备份）并返回新文件；
     * 已有 panel.json 直接返回；解析失败返回 null。调用方向：Kotlin 打开面板 → 旧 YAML → 新 JSON。
     */
    fun migrateIfLegacy(yamlFile: File): File? {
        if (!yamlFile.name.endsWith(".yaml") && !yamlFile.name.endsWith(".yml")) return yamlFile
        val jsonFile = File(yamlFile.parentFile, "panel.json")
        if (jsonFile.exists()) return jsonFile
        val legacy = PanelLegacyParser.parse(yamlFile) ?: return null
        save(jsonFile, legacy)
        return jsonFile
    }
}

/** 校验结果：errors 硬错误（阻断保存）；warnings 软提示（脚本存在性等输入中间态，不阻断）。 */
data class CardCheck(val errors: List<String>, val warnings: List<String>)

/**
 * CustomCard 校验器（方案 §三 硬约束）：词表封闭 / 语义色 token / 槽位上限 / $引用语法 / 脚本存在性。
 * validate 返回硬错误列表（空 = 合法）；scriptDir 非空时才做脚本存在性检查（软警告，见 check）。
 */
object CustomCardValidator {

    /** 对原始 JsonObject 做词表封闭检查（含未知字段定位），再对解码后的卡做语义检查。 */
    fun validate(raw: JsonObject, card: CustomCard2, scriptDir: String? = null, libNames: Set<String> = emptySet()): List<String> =
        check(raw, card, scriptDir, libNames).errors

    /** 完整检查：硬错误 + 软警告（编辑器实时校验用——脚本存在性降级为警告，输入中间态不阻断）。
     *  libNames：脚本库脚本名集合——裸名/去 .py 后缀命中库脚本视为可解析（与 PanelScripts.resolve 兜底对齐），不报警告。 */
    fun check(raw: JsonObject, card: CustomCard2, scriptDir: String? = null, libNames: Set<String> = emptySet()): CardCheck {
        val warns = mutableListOf<String>()
        val errs = checkInner(raw, card, scriptDir, libNames, warns)
        return CardCheck(errs, warns)
    }

    private fun checkInner(raw: JsonObject, card: CustomCard2, scriptDir: String?, libNames: Set<String>, warns: MutableList<String>): List<String> {
        val errs = mutableListOf<String>()
        for (key in raw.keys) {
            if (key !in CUSTOM_CARD_FIELDS) errs.add("未知字段: $key（词表封闭，见面板方案 §三）")
        }
        raw["state"]?.jsonObject?.let { st ->
            for (key in st.keys) if (key !in setOf("key", "rules")) errs.add("state 未知字段: $key")
            (st["rules"] as? JsonArray)?.forEach { r ->
                (r as? JsonObject)?.keys?.forEach {
                    if (it !in STATE_RULE_FIELDS) errs.add("state.rules 未知字段: $it")
                }
            }
        }
        if (card.layout !in setOf("tile", "wide")) errs.add("layout 只允许 tile/wide")
        if (card.badges.size > 2) errs.add("badges 最多 2 个")
        card.badges.forEach { tokenErr(it.color, "badges.color", errs) }
        card.progress?.let { if (it.key.isBlank()) errs.add("progress.key 必填") }
        if (card.actions.size > 4) errs.add("actions 最多 4 个")
        card.state?.let { st ->
            if (st.key.isBlank()) errs.add("state.key 必填")
            if (st.rules.size > 8) errs.add("state.rules 最多 8 条")
            st.rules.forEach { tokenErr(it.color, "state.rules.color", errs) }
        }
        refErr(card.subtitle, "subtitle", errs)
        card.badges.forEach { refErr(it.text, "badges.text", errs) }
        (card.actions + listOfNotNull(card.tap)).forEach { a ->
            if (a.script.isBlank()) errs.add("动作「${a.label}」缺 script")
            // 库引用（@uuid）不做文件存在性检查（在 Room 里）；本地文件名才查面板目录。
            // 存在性只是软警告：输入中间态（打字半途的前缀）不该弹错阻断；
            // 裸名/去 .py 后缀命中库脚本视为可解析（与 PanelScripts.resolve 兜底对齐）
            if (scriptDir != null && a.script.isNotBlank() && !PanelScripts.isRef(a.script)
                && !File(scriptDir, a.script).exists()
                && a.script !in libNames && a.script.removeSuffix(".py") !in libNames) {
                warns.add("脚本不存在: ${a.script}（可先保存，运行前补齐）")
            }
        }
        return errs
    }

    private fun tokenErr(color: String, where: String, errs: MutableList<String>) {
        if (color.isNotBlank() && color !in COLOR_TOKENS) {
            errs.add("$where 只允许语义色 token: $color")
        }
    }

    private fun refErr(text: String, where: String, errs: MutableList<String>) {
        // 字面 $ 写 $$；单个 $ 后必须跟合法键名
        val cleaned = text.replace("$$", "")
        val m = Regex("""\$([\u4e00-\u9fffA-Za-z0-9_.-]*)""").find(cleaned)
        if (m != null && m.groupValues[1].isEmpty()) errs.add("$where 的 \$ 后缺状态键名")
    }
}

// ─── 面板 4.0 R1：组合卡（原语树）——卡片从封闭卡型升级为原语组合声明 ───
// 8 个旧卡型永久保留为语法糖（不迁移、零风险）；新能力（图表/显隐/输入控件/表达式）全部走组合卡。

/** 组合卡：原语树 + 显隐表达式 + 网格跨列 + 语义点缀色。合法性由 [CompositeCardValidator] 强制。 */
@Serializable
@Immutable
@SerialName("composite")
data class CompositeCard2(
    override val id: String = "",
    override val label: String = "",
    override val icon: String = "",
    override val device: String = "",
    /** 原语树（嵌套 ≤3 层、节点总数 ≤40，校验器强制）。 */
    val tree: List<PrimitiveNode> = emptyList(),
    /** 显隐表达式（如 "$power == 'on'"）；空 = 恒显，语法错误编辑器拦截、运行期按隐藏处理。 */
    val visible: String = "",
    /** 网格跨列 1..3（渲染时钳制到当前行最大跨列）。 */
    val span: Int = 1,
    /** 卡面点缀语义色 token（标题/图标强调；空 = 不强调）。 */
    val accent: String = ""
) : CardSpec2()

/** 原语树节点基类（kotlinx sealed 多态，type 判别字段）。 */
@Serializable
@Immutable
sealed class PrimitiveNode

@Serializable
@Immutable
@SerialName("row")
data class RowNode(val children: List<PrimitiveNode> = emptyList(), val gap: Int = 8, val align: String = "center") : PrimitiveNode()

@Serializable
@Immutable
@SerialName("column")
data class ColumnNode(val children: List<PrimitiveNode> = emptyList(), val gap: Int = 8, val align: String = "start") : PrimitiveNode()

@Serializable
@Immutable
@SerialName("spacer")
data class SpacerNode(val height: Int = 8) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("text")
data class TextNode(
    val value: String = "",          // 支持 $key 状态引用
    val size: String = "body",       // label | body | title
    val color: String = "",          // 语义色 token（空 = 默认前景）
    val bold: Boolean = false,
    val maxLines: Int = 2
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("badge")
data class BadgeNode(val text: String = "", val color: String = "tertiary") : PrimitiveNode()

@Serializable
@Immutable
@SerialName("icon")
data class IconNode(val name: String = "", val size: Int = 22, val color: String = "") : PrimitiveNode()

@Serializable
@Immutable
@SerialName("progress")
data class ProgressNode(val key: String = "", val max: Float = 100f, val unit: String = "") : PrimitiveNode()

/** 迷你趋势图：状态值为逗号分隔数字。threshold>0 画虚线阈值；key2 非空叠加第二序列（对比色）；labels=true 标注最小/最大值。 */
@Serializable
@Immutable
@SerialName("sparkline")
data class SparklineNode(
    val key: String = "",
    val height: Int = 40,
    val color: String = "primary",
    val key2: String = "",
    val threshold: Float = 0f,   // 0=不画（阈值 0 本身无法表达，取舍见文档）
    val labels: Boolean = false
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("divider")
object DividerNode : PrimitiveNode()

/** 内联开关（组合卡内）：语义与开关卡一致，无 CardShell 嵌套。 */
@Serializable
@Immutable
@SerialName("toggle")
data class ToggleNode(
    val label: String = "",
    val binding: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val stateKey: String = ""
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("slider")
data class SliderNode(
    val label: String = "",
    val binding: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val min: Float = 0f,
    val max: Float = 100f,
    val step: Float = 1f,
    val unit: String = "",
    val stateKey: String = ""
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("segmented")
data class SegmentedNode(
    val label: String = "",
    val binding: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val options: List<String> = emptyList(),
    val stateKey: String = ""
) : PrimitiveNode()

/** 下拉选择（segmented 的多选项版：选项 >4 个一排放不下时用）；选中写状态键并可选执行脚本。 */
@Serializable
@Immutable
@SerialName("select")
data class SelectNode(
    val label: String = "",
    val binding: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val options: List<String> = emptyList(),
    val stateKey: String = ""
) : PrimitiveNode()

/** 深链：打开 URL（http/https 等）或跳转另一个面板（panel=目标面板目录名）；二者必须且只能填一个。 */
@Serializable
@Immutable
@SerialName("link")
data class LinkNode(
    val label: String = "",
    val icon: String = "link",
    val url: String = "",
    val panel: String = ""
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("button")
data class ButtonNode(
    val label: String = "",
    val icon: String = "",
    val script: String = "",
    val fixed: Map<String, String> = emptyMap(),
    val confirm: String = ""
) : PrimitiveNode()

@Serializable
@Immutable
@SerialName("actionrow")
data class ActionRowNode(val actions: List<MiniAction> = emptyList()) : PrimitiveNode()

@Serializable
@Immutable
data class MiniAction(val icon: String = "", val label: String = "", val script: String = "", val fixed: Map<String, String> = emptyMap())

/** 仪表盘：弧形表盘显示 key/max 比例，中心显示数值。 */
@Serializable
@Immutable
@SerialName("gauge")
data class GaugeNode(val key: String = "", val max: Float = 100f, val unit: String = "", val color: String = "primary") : PrimitiveNode()

/** 图片：src 为 workspace 相对路径（支持 $key 引用——脚本/HTTP 源把图片路径写进状态键即可刷新画面，如监控快照）；
 *  script 非空时点按图片执行（典型用途：重新抓拍）。 */
@Serializable
@Immutable
@SerialName("image")
data class ImageNode(
    val src: String = "",
    val height: Int = 160,
    val script: String = "",
    val fixed: Map<String, String> = emptyMap()
) : PrimitiveNode()

/** 文本输入：完成输入（键盘 Done）时写 binding 并可选执行脚本。
 *  numeric=true 切数字键盘且非数字不提交；min<max 时提交值钳到值域内（min==max 表示不设限）。 */
@Serializable
@Immutable
@SerialName("textfield")
data class TextFieldNode(
    val label: String = "",
    val binding: String = "",
    val stateKey: String = "",
    val script: String = "",
    val hint: String = "",
    val numeric: Boolean = false,
    val min: Float = 0f,
    val max: Float = 0f,
    val unit: String = ""
) : PrimitiveNode()

/** 步进器：+/- 调值（点一次写一次，值域钳制）。 */
@Serializable
@Immutable
@SerialName("stepper")
data class StepperNode(
    val label: String = "",
    val key: String = "",
    val min: Float = 0f,
    val max: Float = 100f,
    val step: Float = 1f,
    val unit: String = "",
    val script: String = ""
) : PrimitiveNode()

/** 键值对：一组状态键的只读清单（设备详情块：温度/湿度/电量…）；键名即行标签（可用中文键）。 */
@Serializable
@Immutable
@SerialName("kv")
data class KvNode(val keys: List<String> = emptyList()) : PrimitiveNode()

/** 历史列表：吃 JSON 数组状态键（panel.data_append 的列表键已并轨进状态图）；倒序展示最近 max 条。 */
@Serializable
@Immutable
@SerialName("list")
data class ListNode(val key: String = "", val max: Int = 5, val empty: String = "暂无记录") : PrimitiveNode()

/** 色底容器：给一组子原语垫语义色背景（卡片内分区块）。 */
@Serializable
@Immutable
@SerialName("box")
data class BoxNode(val children: List<PrimitiveNode> = emptyList(), val color: String = "surface", val pad: Int = 10) : PrimitiveNode()

/**
 * 组合卡校验器：原语白名单（sealed 天然保证）/ 嵌套深度 ≤3 / 节点总数 ≤40 /
 * 表达式语法 / 语义色 token / 动作类原语的脚本存在性。返回错误列表（空 = 合法）。
 */
object CompositeCardValidator {

    fun validate(card: CompositeCard2, scriptDir: String? = null, libNames: Set<String> = emptySet()): List<String> =
        check(card, scriptDir, libNames).errors

    /** 完整检查：硬错误 + 软警告（脚本存在性为警告——输入中间态不阻断保存）。
     *  libNames：脚本库脚本名集合——裸名命中库脚本视为可解析（与 PanelScripts.resolve 兜底对齐）。 */
    fun check(card: CompositeCard2, scriptDir: String? = null, libNames: Set<String> = emptySet()): CardCheck {
        val errs = mutableListOf<String>()
        val warns = mutableListOf<String>()
        if (card.accent.isNotBlank() && card.accent !in COLOR_TOKENS) errs.add("accent 只允许语义色 token: ${card.accent}")
        if (card.span !in 1..3) errs.add("span 只允许 1..3")
        if (card.visible.isNotBlank() && !PanelExpr.isValid(card.visible)) errs.add("visible 表达式语法错误: ${card.visible}")
        if (card.tree.isEmpty()) errs.add("原语树为空")
        var count = 0
        var depthErr = false
        fun walk(nodes: List<PrimitiveNode>, depth: Int) {
            if (depthErr) return
            if (depth > 3) { errs.add("原语树嵌套超过 3 层"); depthErr = true; return }
            for (n in nodes) {
                count++
                if (count > 40) { errs.add("原语节点超过 40 个"); depthErr = true; return }
                when (n) {
                    is RowNode -> walk(n.children, depth + 1)
                    is ColumnNode -> walk(n.children, depth + 1)
                    is TextNode -> if (n.size !in setOf("label", "body", "title")) errs.add("text.size 只允许 label/body/title")
                    is ToggleNode -> {
                        needKey(n.stateKey, n.binding, "toggle", errs)
                        scriptWarn(n.script, "toggle", warns, scriptDir, libNames)
                    }
                    is SliderNode -> {
                        needKey(n.stateKey, n.binding, "slider", errs)
                        if (n.min >= n.max) errs.add("slider min 必须小于 max（当前 ${n.min}~${n.max}，渲染会崩溃）")
                        else if (n.step > n.max - n.min) warns.add("slider step 大于值域，步进标记将被忽略")
                        scriptWarn(n.script, "slider", warns, scriptDir, libNames)
                    }
                    is SegmentedNode -> {
                        needKey(n.stateKey, n.binding, "segmented", errs)
                        if (n.options.isEmpty()) errs.add("segmented 缺 options")
                        scriptWarn(n.script, "segmented", warns, scriptDir, libNames)
                    }
                    is SelectNode -> {
                        needKey(n.stateKey, n.binding, "select", errs)
                        if (n.options.isEmpty()) errs.add("select 缺 options")
                        scriptWarn(n.script, "select", warns, scriptDir, libNames)
                    }
                    is LinkNode -> {
                        if (n.url.isBlank() && n.panel.isBlank()) errs.add("link 缺 url 或 panel")
                        if (n.url.isNotBlank() && n.panel.isNotBlank()) errs.add("link 的 url 和 panel 只能填一个")
                        if (n.url.isNotBlank() && ':' !in n.url) errs.add("link.url 不是合法链接（缺 scheme）: ${n.url}")
                        if (n.panel.isNotBlank() && ('/' in n.panel || '\\' in n.panel)) errs.add("link.panel 填面板目录名，不能带路径分隔符")
                    }
                    is ButtonNode -> scriptErr(n.script, "button", errs, warns, scriptDir, libNames)
                    is ActionRowNode -> n.actions.forEach { a ->
                        scriptErr(a.script, "actionrow「${a.label}」", errs, warns, scriptDir, libNames)
                    }
                    is GaugeNode -> {
                        if (n.key.isBlank()) errs.add("gauge 缺 key")
                        if (n.max <= 0) errs.add("gauge max 必须大于 0（否则渲染出 NaN）")
                    }
                    is ImageNode -> {
                        if (n.src.isBlank()) errs.add("image 缺 src")
                        scriptWarn(n.script, "image", warns, scriptDir, libNames)
                    }
                    is TextFieldNode -> {
                        needKey(n.stateKey, n.binding, "textfield", errs)
                        if (n.numeric && n.min > n.max) errs.add("textfield min 必须小于等于 max（当前 ${n.min}~${n.max}）")
                        scriptWarn(n.script, "textfield", warns, scriptDir, libNames)
                    }
                    is StepperNode -> {
                        if (n.key.isBlank()) errs.add("stepper 缺 key")
                        if (n.min >= n.max) errs.add("stepper min 必须小于 max（渲染会崩溃）")
                        if (n.step <= 0) errs.add("stepper step 必须大于 0")
                        scriptWarn(n.script, "stepper", warns, scriptDir, libNames)
                    }
                    is BoxNode -> walk(n.children, depth + 1)
                    is ProgressNode -> if (n.max <= 0) errs.add("progress max 必须大于 0（否则渲染出 NaN）")
                    is SparklineNode -> if (n.key2.isNotBlank() && n.key2 == n.key) warns.add("sparkline key2 与 key 重复")
                    is KvNode -> if (n.keys.isEmpty()) errs.add("kv 缺 keys")
                    is ListNode -> {
                        if (n.key.isBlank()) errs.add("list 缺 key")
                        if (n.max <= 0) errs.add("list max 必须大于 0")
                    }
                    else -> {}
                }
            }
        }
        walk(card.tree, 1)
        return CardCheck(errs, warns)
    }

    private fun needKey(stateKey: String, binding: String, where: String, errs: MutableList<String>) {
        if (stateKey.isBlank() && binding.isBlank()) errs.add("$where 需要 stateKey 或 binding 之一")
    }

    /** 必填脚本的原语（button/actionrow）：空 = 硬错误；填了但文件不存在 = 软警告。 */
    private fun scriptErr(script: String, where: String, errs: MutableList<String>, warns: MutableList<String>, scriptDir: String?, libNames: Set<String>) {
        if (script.isBlank()) {
            errs.add("$where 缺 script")
        } else {
            scriptWarn(script, where, warns, scriptDir, libNames)
        }
    }

    /** 脚本存在性软警告：库引用（@uuid）在 Room 不查文件；本地文件名查面板目录；
     *  裸名/去 .py 后缀命中库脚本视为可解析（与 PanelScripts.resolve 兜底对齐）。 */
    private fun scriptWarn(script: String, where: String, warns: MutableList<String>, scriptDir: String?, libNames: Set<String>) {
        if (script.isBlank() || script in libNames || script.removeSuffix(".py") in libNames) return
        if (scriptDir != null && !PanelScripts.isRef(script) && !File(scriptDir, script).exists()) {
            warns.add("$where 脚本不存在: $script（可先保存，运行前补齐）")
        }
    }
}
