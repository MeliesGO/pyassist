package com.pyassist.ui.designer

import android.content.Context
import com.pyassist.ui.panel.ActionRowNode
import com.pyassist.ui.panel.BadgeNode
import com.pyassist.ui.panel.BoxNode
import com.pyassist.ui.panel.ButtonNode
import com.pyassist.ui.panel.ColumnNode
import com.pyassist.ui.panel.CompositeCard2
import com.pyassist.ui.panel.CompositeCardValidator
import com.pyassist.ui.panel.DividerNode
import com.pyassist.ui.panel.GaugeNode
import com.pyassist.ui.panel.IconNode
import com.pyassist.ui.panel.ImageNode
import com.pyassist.ui.panel.KvNode
import com.pyassist.ui.panel.LinkNode
import com.pyassist.ui.panel.ListNode
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.panel.PrimitiveNode
import com.pyassist.ui.panel.ProgressNode
import com.pyassist.ui.panel.RowNode
import com.pyassist.ui.panel.SegmentedNode
import com.pyassist.ui.panel.SelectNode
import com.pyassist.ui.panel.SliderNode
import com.pyassist.ui.panel.SpacerNode
import com.pyassist.ui.panel.SparklineNode
import com.pyassist.ui.panel.StepperNode
import com.pyassist.ui.panel.TextFieldNode
import com.pyassist.ui.panel.TextNode
import com.pyassist.ui.panel.ToggleNode
import java.io.File

/**
 * 画板纯逻辑层（JVM 可测）：原语树路径操作 + 默认节点模板 + 属性字段表 + 组件库/写面板落盘。
 * 路径编码：点分下标（"0.2.1" = 根第 0 个的孩子第 2 个的孩子第 1 个；容器原语 row/column/box 才有 children）。
 */
object TreeEdit {

    /** 属性字段定义。 */
    data class FieldDef(val key: String, val label: String, val kind: Kind)
    enum class Kind { TEXT, NUM, BOOL, CSV, JSON }

    /** 原语块清单（点选放置）：显示名 / type / 默认节点。 */
    val PALETTE: List<Triple<String, String, PrimitiveNode>> = listOf(
        Triple("行", "row", RowNode()),
        Triple("列", "column", ColumnNode()),
        Triple("盒子", "box", BoxNode()),
        Triple("文本", "text", TextNode(value = "文本 \$键")),
        Triple("徽章", "badge", BadgeNode(text = "徽章")),
        Triple("图标", "icon", IconNode(name = "bolt")),
        Triple("进度", "progress", ProgressNode(key = "progress")),
        Triple("趋势图", "sparkline", SparklineNode(key = "series")),
        Triple("仪表", "gauge", GaugeNode(key = "percent")),
        Triple("键值", "kv", KvNode(keys = listOf("键1", "键2"))),
        Triple("列表", "list", ListNode(key = "records")),
        Triple("图片", "image", ImageNode(src = "assets/图.png")),
        Triple("开关", "toggle", ToggleNode(label = "开关", binding = "flag")),
        Triple("滑条", "slider", SliderNode(label = "滑条", binding = "level")),
        Triple("档位", "segmented", SegmentedNode(label = "档位", binding = "mode", options = listOf("A", "B"))),
        Triple("下拉", "select", SelectNode(label = "下拉", binding = "choice", options = listOf("甲", "乙"))),
        Triple("输入框", "textfield", TextFieldNode(label = "输入", binding = "input", hint = "…")),
        Triple("步进", "stepper", StepperNode(label = "步进", key = "count", max = 10f)),
        Triple("按钮", "button", ButtonNode(label = "执行", icon = "run")),
        Triple("动作排", "actionrow", ActionRowNode()),
        Triple("链接", "link", LinkNode(label = "链接", url = "https://")),
        Triple("间隔", "spacer", SpacerNode()),
        Triple("分隔线", "divider", DividerNode),
    )

    val CONTAINER_TYPES = setOf("row", "column", "box")

    /** 各原语的属性表单字段（类型强制在 patch 里做）。 */
    val FIELD_DEFS: Map<String, List<FieldDef>> = mapOf(
        "text" to listOf(FieldDef("value", "文本（\$键 引用）", Kind.TEXT), FieldDef("size", "字号 label/body/title", Kind.TEXT), FieldDef("color", "色 token", Kind.TEXT), FieldDef("bold", "粗体", Kind.BOOL), FieldDef("maxLines", "最大行数", Kind.NUM)),
        "badge" to listOf(FieldDef("text", "文本", Kind.TEXT), FieldDef("color", "色 token", Kind.TEXT)),
        "icon" to listOf(FieldDef("name", "图标键/emoji", Kind.TEXT), FieldDef("size", "尺寸", Kind.NUM), FieldDef("color", "色 token", Kind.TEXT)),
        "progress" to listOf(FieldDef("key", "状态键", Kind.TEXT), FieldDef("max", "最大值", Kind.NUM), FieldDef("unit", "单位", Kind.TEXT)),
        "sparkline" to listOf(FieldDef("key", "状态键", Kind.TEXT), FieldDef("key2", "对比序列键", Kind.TEXT), FieldDef("height", "高度", Kind.NUM), FieldDef("threshold", "阈值(0=不画)", Kind.NUM), FieldDef("labels", "标注最值", Kind.BOOL), FieldDef("color", "色 token", Kind.TEXT)),
        "gauge" to listOf(FieldDef("key", "状态键", Kind.TEXT), FieldDef("max", "最大值", Kind.NUM), FieldDef("unit", "单位", Kind.TEXT), FieldDef("color", "色 token", Kind.TEXT)),
        "kv" to listOf(FieldDef("keys", "键清单", Kind.CSV)),
        "list" to listOf(FieldDef("key", "状态键", Kind.TEXT), FieldDef("max", "条数", Kind.NUM), FieldDef("empty", "空态文案", Kind.TEXT)),
        "image" to listOf(FieldDef("src", "图片路径（\$键 可用）", Kind.TEXT), FieldDef("height", "高度", Kind.NUM), FieldDef("script", "点按脚本", Kind.TEXT)),
        "toggle" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("binding", "绑定参数", Kind.TEXT), FieldDef("stateKey", "状态键", Kind.TEXT), FieldDef("script", "脚本", Kind.TEXT), FieldDef("fixed", "固定参数", Kind.JSON)),
        "slider" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("binding", "绑定参数", Kind.TEXT), FieldDef("script", "脚本", Kind.TEXT), FieldDef("min", "最小", Kind.NUM), FieldDef("max", "最大", Kind.NUM), FieldDef("step", "步长", Kind.NUM), FieldDef("unit", "单位", Kind.TEXT)),
        "segmented" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("binding", "绑定参数", Kind.TEXT), FieldDef("options", "选项", Kind.CSV), FieldDef("script", "脚本", Kind.TEXT)),
        "select" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("binding", "绑定参数", Kind.TEXT), FieldDef("options", "选项", Kind.CSV), FieldDef("script", "脚本", Kind.TEXT)),
        "textfield" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("binding", "绑定参数", Kind.TEXT), FieldDef("hint", "占位", Kind.TEXT), FieldDef("numeric", "数字", Kind.BOOL), FieldDef("script", "脚本", Kind.TEXT)),
        "stepper" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("key", "状态键", Kind.TEXT), FieldDef("min", "最小", Kind.NUM), FieldDef("max", "最大", Kind.NUM), FieldDef("step", "步长", Kind.NUM), FieldDef("unit", "单位", Kind.TEXT), FieldDef("script", "脚本", Kind.TEXT)),
        "button" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("icon", "图标", Kind.TEXT), FieldDef("script", "脚本", Kind.TEXT), FieldDef("fixed", "固定参数", Kind.JSON), FieldDef("confirm", "确认文案", Kind.TEXT)),
        "actionrow" to listOf(FieldDef("actions", "动作数组 [{icon,label,script,fixed}]", Kind.JSON)),
        "link" to listOf(FieldDef("label", "标签", Kind.TEXT), FieldDef("url", "URL", Kind.TEXT), FieldDef("icon", "图标", Kind.TEXT)),
        "spacer" to listOf(FieldDef("height", "高度", Kind.NUM)),
        "row" to listOf(FieldDef("gap", "间距", Kind.NUM), FieldDef("align", "对齐 center/top/bottom", Kind.TEXT)),
        "column" to listOf(FieldDef("gap", "间距", Kind.NUM), FieldDef("align", "对齐 start/center/end", Kind.TEXT)),
        "box" to listOf(FieldDef("color", "底色 token", Kind.TEXT), FieldDef("pad", "内边距", Kind.NUM)),
    )

    /** 原语节点的 type 判别名（kotlinx sealed 序列化的 classDiscriminator 值）。 */
    fun typeOf(node: PrimitiveNode): String = PanelStore.json.encodeToString(PrimitiveNode.serializer(), node)
        .let { PanelStore.json.parseToJsonElement(it) }
        .let { (it as kotlinx.serialization.json.JsonObject)["type"]?.toString()?.trim('"') ?: "" }

    /** 取路径节点（容器经 children 下钻）；根级 = 空串返回 null。 */
    fun nodeAt(tree: List<PrimitiveNode>, path: String): PrimitiveNode? {
        if (path.isBlank()) return null
        var cur: List<PrimitiveNode> = tree
        var node: PrimitiveNode? = null
        for (seg in path.split('.')) {
            val i = seg.toIntOrNull() ?: return null
            node = cur.getOrNull(i) ?: return null
            cur = childrenOf(node!!)
        }
        return node
    }

    fun childrenOf(node: PrimitiveNode): List<PrimitiveNode> = when (node) {
        is RowNode -> node.children
        is ColumnNode -> node.children
        is BoxNode -> node.children
        else -> emptyList()
    }

    private fun withChildren(node: PrimitiveNode, kids: List<PrimitiveNode>): PrimitiveNode = when (node) {
        is RowNode -> node.copy(children = kids)
        is ColumnNode -> node.copy(children = kids)
        is BoxNode -> node.copy(children = kids)
        else -> node
    }

    /** 父容器的孩子数组定位（移动/删除/复制用）。 */
    private fun locate(tree: List<PrimitiveNode>, path: String): Pair<List<PrimitiveNode>, Int>? {
        val segs = path.split('.').dropLast(1)
        val idx = path.substringAfterLast('.').toIntOrNull() ?: return null
        var cur = tree
        for (s in segs) {
            val n = cur.getOrNull(s.toIntOrNull() ?: return null) ?: return null
            cur = childrenOf(n)
        }
        return cur to idx
    }

    /** 深递归改树：path 节点的 children/自身被 transform 替换。 */
    private fun mapAt(tree: List<PrimitiveNode>, path: String, transform: (List<PrimitiveNode>, Int) -> List<PrimitiveNode>): List<PrimitiveNode> {
        val segs = path.split('.')
        val idx = segs.last().toIntOrNull() ?: return tree
        if (segs.size == 1) return transform(tree, idx)
        val head = segs.first().toIntOrNull() ?: return tree
        return tree.mapIndexed { i, n ->
            if (i != head) n else withChildren(n, mapAt(childrenOf(n), segs.drop(1).joinToString("."), transform))
        }
    }

    /** 点选放置：选中容器则放入其内，否则追加根级。返回 (新树, 新选中路径)。 */
    fun addNode(tree: List<PrimitiveNode>, sel: String, node: PrimitiveNode): Pair<List<PrimitiveNode>, String> {
        val target = nodeAt(tree, sel)
        if (target != null && CONTAINER_TYPES.contains(typeOf(target))) {
            // 容器内放置 = 原位替换该容器（children 追加；mapAt 语义是"改包含它的列表"）
            val newTree = mapAt(tree, sel) { kids, i ->
                if (i !in kids.indices) kids
                else kids.toMutableList().apply { set(i, withChildren(get(i), childrenOf(get(i)) + node)) }
            }
            return newTree to sel + "." + childrenOf(nodeAt(newTree, sel)!!).lastIndex
        }
        val newTree = tree + node
        return newTree to (newTree.lastIndex.toString())
    }

    fun moveNode(tree: List<PrimitiveNode>, path: String, delta: Int): Pair<List<PrimitiveNode>, String> {
        val (arr, idx) = locate(tree, path) ?: return tree to path
        val j = idx + delta
        if (j !in arr.indices) return tree to path
        val newTree = mapAt(tree, path) { kids, i ->
            if (j !in kids.indices) kids
            else kids.toMutableList().apply { add(j, removeAt(i)) }
        }
        // 新路径重拼：父路径 + 新下标（根级无父前缀）
        val parentPath = path.substringBeforeLast('.', "")
        return newTree to (if (parentPath.isEmpty()) "$j" else "$parentPath.$j")
    }

    fun deleteNode(tree: List<PrimitiveNode>, path: String): List<PrimitiveNode> =
        mapAt(tree, path) { kids, i -> kids.toMutableList().apply { if (i in indices) removeAt(i) } }

    fun dupNode(tree: List<PrimitiveNode>, path: String): List<PrimitiveNode> =
        mapAt(tree, path) { kids, i -> kids.toMutableList().apply { if (i in indices) add(i + 1, kids[i]) } }

    /** 属性写入（按节点类型 copy）。非法值/未知键返回原树。 */
    fun patchNode(tree: List<PrimitiveNode>, path: String, key: String, raw: String, kind: Kind): List<PrimitiveNode> {
        val node = nodeAt(tree, path) ?: return tree
        val patched = patchOne(node, key, raw, kind) ?: return tree
        return mapAt(tree, path) { kids, i -> kids.toMutableList().apply { if (i in indices) set(i, patched) } }
    }

    private fun patchOne(node: PrimitiveNode, key: String, raw: String, kind: Kind): PrimitiveNode? = try {
        val json = PanelStore.json
        val obj = json.encodeToJsonElement(PrimitiveNode.serializer(), node) as kotlinx.serialization.json.JsonObject
        val v: kotlinx.serialization.json.JsonElement = when (kind) {
            Kind.TEXT -> kotlinx.serialization.json.JsonPrimitive(raw)
            // NUM 先整后浮：Int 字段吃整型 JSON（浮点 JSON 会被 kotlinx 拒），Float 字段两者通吃
            Kind.NUM -> raw.toLongOrNull()?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                ?: kotlinx.serialization.json.JsonPrimitive(raw.toFloatOrNull() ?: 0f)
            Kind.BOOL -> kotlinx.serialization.json.JsonPrimitive(raw == "true" || raw == "1")
            Kind.CSV -> kotlinx.serialization.json.JsonArray(raw.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }.map { kotlinx.serialization.json.JsonPrimitive(it) })
            Kind.JSON -> json.parseToJsonElement(raw)
        }
        val merged = kotlinx.serialization.json.JsonObject(obj + (key to v))
        json.decodeFromJsonElement(PrimitiveNode.serializer(), merged)
    } catch (_: Exception) {
        null
    }

    /** 树 → JSON 文本。 */
    fun treeToJson(tree: List<PrimitiveNode>): String =
        PanelStore.json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(PrimitiveNode.serializer()), tree
        )

    /** JSON 文本 → 树（坏输入返回 null）。 */
    fun treeFromJson(text: String): List<PrimitiveNode>? = try {
        PanelStore.json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(PrimitiveNode.serializer()), text
        )
    } catch (_: Exception) {
        null
    }

    // ─── 组件库（palette_components/<名>.json 存原语树；画板与未来 Web 端共享） ───

    fun componentsDir(ctx: Context): File = File(ctx.filesDir, "palette_components")

    fun listComponents(ctx: Context): List<String> =
        componentsDir(ctx).listFiles { f -> f.extension == "json" }
            ?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()

    fun saveComponent(ctx: Context, name: String, tree: List<PrimitiveNode>) {
        val safe = name.trim().replace(Regex("""[/\\]"""), "_").replace("..", "_")
        if (safe.isBlank()) return
        componentsDir(ctx).mkdirs()
        File(componentsDir(ctx), "$safe.json").writeText(treeToJson(tree))
    }

    fun readComponent(ctx: Context, name: String): List<PrimitiveNode>? {
        val f = File(componentsDir(ctx), "$name.json")
        return if (f.isFile) treeFromJson(f.readText()) else null
    }

    fun deleteComponent(ctx: Context, name: String) {
        File(componentsDir(ctx), "$name.json").delete()
    }

    // ─── 写入面板（组合卡 upsert 首分区；校验器拦截 + 坏卡/根字段保留） ───

    /** 查首分区是否已有同 id 组合卡（写入前覆盖确认用；读法与 writeCardToPanel 同路，只读不写）。 */
    fun findPanelCard(panelPath: String, cardId: String): CompositeCard2? {
        val f = File(panelPath)
        if (!f.isFile) return null
        return PanelStore.load(f).spec.sections.firstOrNull()?.cards
            ?.filterIsInstance<CompositeCard2>()?.firstOrNull { it.id == cardId }
    }

    /** 返回错误文案列表（空=成功写入）。 */
    fun writeCardToPanel(panelPath: String, card: CompositeCard2, libNames: Set<String> = emptySet()): List<String> {
        val f = File(panelPath)
        if (!f.isFile) return listOf("面板不存在")
        val errs = CompositeCardValidator.validate(card, f.parentFile?.absolutePath, libNames)
        if (errs.isNotEmpty()) return errs
        val loaded = PanelStore.load(f)
        val spec = loaded.spec
        val sections = spec.sections.toMutableList()
        val first = sections.firstOrNull() ?: com.pyassist.ui.panel.SectionSpec2("", emptyList())
        val cards = first.cards.toMutableList()
        val idx = cards.indexOfFirst { it is CompositeCard2 && it.id == card.id }
        if (idx >= 0) cards[idx] = card else cards.add(card)
        val newFirst = first.copy(cards = cards)
        val newSections = if (sections.isEmpty()) listOf(newFirst) else sections.apply { set(0, newFirst) }
        val bad = mutableMapOf<String, List<kotlinx.serialization.json.JsonObject>>()
        loaded.sections.forEach { sec ->
            val raws = sec.cards.mapNotNull { it.raw }
            if (raws.isNotEmpty()) bad[sec.title] = raws
        }
        PanelStore.save(f, spec.copy(sections = newSections), bad, loaded.extraRoot)
        return emptyList()
    }
}
