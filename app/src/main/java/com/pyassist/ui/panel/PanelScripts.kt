package com.pyassist.ui.panel

import com.pyassist.data.ScriptRepository
import java.io.File

/**
 * 面板卡脚本引用解析（面板脚本纳入脚本体系）：
 * 卡片 script 字段以 "@" 开头 = 引用脚本库脚本（@<uuid>，uuid 是备份还原的稳定锚点），
 * 否则为面板目录下的本地文件名（旧行为，兼容存量面板）。
 * 库引用让面板脚本进 Room：脚本列表可见（文件夹=面板名）、编辑器可改、有版本/计数/备份。
 */
object PanelScripts {

    const val REF_PREFIX = "@"

    fun isRef(script: String): Boolean = script.startsWith(REF_PREFIX)

    /** 解析结果：可执行文件 + 库脚本元数据（引用命中时非空，供日志关联/运行计数用）。 */
    data class Resolved(val file: File, val entityId: Long = 0L, val entityName: String = "")

    /**
     * 解析卡片 script 字段为实际脚本文件。
     * 调用方向：Kotlin UI/执行层 → ScriptRepository（suspend，请在 IO 上下文调用）。
     * 引用未命中（脚本被删等）回落为面板目录路径，由调用方 exists() 检查统一报错。
     * 本地文件不存在且不是 .py 文件名时，按库脚本名兜底——兼容 AI 生成组合卡原语曾残留裸脚本名
     * （tree 未重写 @uuid 的存量面板，自愈不再弹「脚本不存在」）。
     */
    suspend fun resolve(repo: ScriptRepository, scriptDir: String, script: String): Resolved {
        if (isRef(script)) {
            val entity = repo.getByUuid(script.removePrefix(REF_PREFIX))
            if (entity != null) return Resolved(repo.fileOf(entity), entity.id, entity.name)
        }
        val local = File(scriptDir, script)
        if (local.exists()) return Resolved(local)
        // 兼容存量：AI 生成的组合卡原语曾不重写 @uuid（裸脚本名残留）→ 按库脚本名兜底解析
        repo.getByName(script)?.let { return Resolved(repo.fileOf(it), it.id, it.name) }
        // 带 .py 后缀的裸名也兜底（按去后缀名查库）
        if (script.endsWith(".py")) {
            repo.getByName(script.removeSuffix(".py"))?.let { return Resolved(repo.fileOf(it), it.id, it.name) }
        }
        return Resolved(local)
    }

    /** 入库迁移：把面板定义里的本地脚本引用按 mapping（文件名 → @uuid）重写为库引用。 */
    fun rewriteRefs(spec: PanelSpec2, mapping: Map<String, String>): PanelSpec2 {
        if (mapping.isEmpty()) return spec
        fun map(s: String): String = mapping[s] ?: s
        return spec.copy(
            // 数据源的轮询脚本同样重写（此前漏掉：本地 .py 迁移删除后 sources 静默失效）
            sources = spec.sources.map { src ->
                if (src.type == "script" && mapping.containsKey(src.script)) src.copy(script = map(src.script)) else src
            },
            sections = spec.sections.map { sec ->
            sec.copy(cards = sec.cards.map { card ->
                when (card) {
                    is ToggleCard2 -> card.copy(script = map(card.script))
                    is SliderCard2 -> card.copy(script = map(card.script))
                    is SegmentedCard2 -> card.copy(script = map(card.script))
                    is ActionCard2 -> card.copy(script = map(card.script))
                    is StatusCard2 -> card.copy(stateScript = map(card.stateScript))
                    is SceneCard2 -> card.copy(steps = card.steps.map { it.copy(script = map(it.script)) })
                    is CustomCard2 -> card.copy(
                        actions = card.actions.map { it.copy(script = map(it.script)) },
                        tap = card.tap?.let { t -> t.copy(script = map(t.script)) }
                    )
                    // 面板 4.0 R1：组合卡的原语树内脚本引用一并重写（含容器递归与 textfield/stepper，见 rewriteNode）
                    is CompositeCard2 -> card.copy(tree = card.tree.map { rewriteNode(it, ::map) })
                    is OutputCard2 -> card
                    is WebCard2 -> card
                }
            })
            }
        )
    }

    /** 原语节点脚本引用重写（递归布局容器；box 也要递归——此前漏了，组合卡色块里的脚本引用不被重写）。 */
    private fun rewriteNode(node: PrimitiveNode, map: (String) -> String): PrimitiveNode = when (node) {
        is RowNode -> node.copy(children = node.children.map { rewriteNode(it, map) })
        is ColumnNode -> node.copy(children = node.children.map { rewriteNode(it, map) })
        is BoxNode -> node.copy(children = node.children.map { rewriteNode(it, map) })
        is ToggleNode -> node.copy(script = map(node.script))
        is SliderNode -> node.copy(script = map(node.script))
        is SegmentedNode -> node.copy(script = map(node.script))
        is SelectNode -> node.copy(script = map(node.script))
        is ImageNode -> node.copy(script = map(node.script))
        is ButtonNode -> node.copy(script = map(node.script))
        is TextFieldNode -> node.copy(script = map(node.script))
        is StepperNode -> node.copy(script = map(node.script))
        is ActionRowNode -> node.copy(actions = node.actions.map { it.copy(script = map(it.script)) })
        else -> node
    }
}
