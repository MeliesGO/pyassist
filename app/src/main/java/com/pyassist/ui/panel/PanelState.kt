package com.pyassist.ui.panel

/**
 * 面板状态契约（统一事实来源）：状态值词表 + 状态键解析 + 数值格式化。
 * 此前 UI 判定/卡片键解析在 PanelCards/PanelPrimitives/桌面小组件三处各写一套且互不一致
 * （B1 词表、B10 键 fallback、B12 数值格式），全部收敛到这里。
 */
object PanelState {

    /** 视为"开"的状态值词表（大小写不敏感）：脚本 panel.set 写 true/on/1/yes 任意一个 UI 都认。 */
    private val ON_WORDS = setOf("true", "on", "1", "yes")
    private val OFF_WORDS = setOf("false", "off", "0", "no", "")

    /** 状态值是否为"开"（开关卡高亮/Switch 勾选的统一判定）。 */
    fun isOn(v: String?): Boolean = v?.trim()?.lowercase() in ON_WORDS

    /** 布尔词等价（大小写/同义词不敏感）："True"≈"true"、"on"≈"1"。乐观确认匹配用——
     *  脚本 panel.set(k, True) 的 str(True)="True" 不应让确认永不命中。 */
    fun sameBool(a: String?, b: String?): Boolean {
        val na = a?.trim()?.lowercase() ?: ""
        val nb = b?.trim()?.lowercase() ?: ""
        val aBool = na in ON_WORDS || na in OFF_WORDS
        val bBool = nb in ON_WORDS || nb in OFF_WORDS
        return aBool && bBool && isOn(na) == isOn(nb)
    }

    /**
     * 主状态键解析：stateKey（显式指定）→ binding（绑定参数名）→ id（实例兜底）。
     * 卡片渲染、小组件刷新、乐观回写标错全走这里，保证各处读同一个键。
     */
    fun keyOf(stateKey: String?, binding: String?, id: String?): String =
        stateKey?.takeIf { it.isNotBlank() }
            ?: binding?.takeIf { it.isNotBlank() }
            ?: id ?: ""

    /** 状态数值统一格式：整数值不带小数点（"41" 而非 "41.0"），非整数保留原样；NaN/Inf 归 0。 */
    fun numStr(v: Float): String =
        if (!v.isFinite()) "0" else if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()

    /** 状态值安全解析为 Float：NaN/Inf/非数字一律视为无值（防脏状态让控件卡死在 NaN）。 */
    fun parseNum(s: String?): Float? = s?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }

    // ─── 卡片级主键（面板页标错定位、桌面小组件刷新共用） ───

    /** 卡片的主状态键：常规卡 keyOf(stateKey, binding, id)；组合卡取原语树第一个带 key 的原语。 */
    fun primaryKey(card: CardSpec2): String = when (card) {
        is CustomCard2 -> keyOf(card.state?.key, null, card.id)
        is CompositeCard2 -> firstNodeKey(card.tree) ?: card.id
        else -> keyOf(stateKeyOf(card), bindingOf(card), card.id)
    }

    /** 卡片（含组合卡原语树）是否持有某状态键——乐观超时标错时定位卡片用。 */
    fun ownsKey(card: CardSpec2, key: String): Boolean {
        if (key.isBlank()) return false
        if (primaryKey(card) == key) return true
        if (card is CompositeCard2) return nodeOwnsKey(card.tree, key)
        return false
    }

    private fun stateKeyOf(card: CardSpec2): String? = when (card) {
        is StatusCard2 -> card.stateKey
        is ToggleCard2 -> card.stateKey
        is SliderCard2 -> card.stateKey
        is SegmentedCard2 -> card.stateKey
        else -> null
    }

    private fun bindingOf(card: CardSpec2): String? = when (card) {
        is ToggleCard2 -> card.binding
        is SliderCard2 -> card.binding
        is SegmentedCard2 -> card.binding
        else -> null
    }

    /** 原语树里第一个带 key 的原语（progress/sparkline/toggle/slider/segmented/select/stepper/gauge/textfield）。 */
    private fun firstNodeKey(nodes: List<PrimitiveNode>): String? {
        for (n in nodes) {
            val k = nodeKey(n)
            if (!k.isNullOrBlank()) return k
            val child = firstNodeKey(childrenOf(n))
            if (!child.isNullOrBlank()) return child
        }
        return null
    }

    private fun nodeOwnsKey(nodes: List<PrimitiveNode>, key: String): Boolean =
        nodes.any { nodeKey(it) == key || nodeOwnsKey(childrenOf(it), key) }

    private fun nodeKey(n: PrimitiveNode): String? = when (n) {
        is ProgressNode -> n.key
        is SparklineNode -> n.key
        is ToggleNode -> keyOf(n.stateKey, n.binding, null).ifBlank { null }
        is SliderNode -> keyOf(n.stateKey, n.binding, n.label).ifBlank { null }
        is SegmentedNode -> keyOf(n.stateKey, n.binding, null).ifBlank { null }
        is SelectNode -> keyOf(n.stateKey, n.binding, null).ifBlank { null }
        is StepperNode -> n.key
        is GaugeNode -> n.key
        is TextFieldNode -> keyOf(n.stateKey, n.binding, null).ifBlank { null }
        else -> null
    }

    private fun childrenOf(n: PrimitiveNode): List<PrimitiveNode> = when (n) {
        is RowNode -> n.children
        is ColumnNode -> n.children
        is BoxNode -> n.children
        else -> emptyList()
    }
}
