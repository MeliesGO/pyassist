package com.pyassist.ui.panel

import androidx.compose.runtime.Composable
import kotlin.reflect.KClass

/**
 * 卡片类型注册表（面板 3.0 R2）：一种卡型的全部外在知识收敛到一个描述件。
 *
 * 解决的问题：此前新增卡型要手写 7 处 when 分支（渲染分发在 PanelScreen 与编辑器预览里重复两份），
 * 漏一处即崩/不显示。现在新增卡型 = 在 [descriptors] 注册一项，渲染/摘要/脚本引用全部自动生效。
 *
 * 渲染环境包：把卡片渲染所需的上下文打包，避免各卡型签名发散（Custom 要错误表、Output 要日志行、Scene 要进度）。
 */
class CardRenderEnv(
    val state: Map<String, String>,
    val act: CardActions,
    val logLines: List<String> = emptyList(),
    val customErrors: List<String> = emptyList(),
    val sceneRunning: Boolean = false,
    val sceneProgress: Pair<Int, Int>? = null
)

/** 卡型描述件：类型标识 + 展示名 + 渲染入口 + 主脚本引用 + 摘要句。 */
class CardTypeDescriptor<T : CardSpec2>(
    val typeId: String,
    val label: String,
    val klass: KClass<T>,
    val render: @Composable (card: T, env: CardRenderEnv) -> Unit,
    val scriptOf: (T) -> String,
    val summarize: (CardDraft) -> String
)

object CardRegistry {

    private val toggle = CardTypeDescriptor(
        typeId = "toggle", label = "开关卡", klass = ToggleCard2::class,
        render = { c, env -> ToggleCardView(c, env.state, env.act) },
        scriptOf = { it.script },
        summarize = { d -> "切换【${d.label}】（${d.binding.ifBlank { "无参数" }}）" }
    )
    private val slider = CardTypeDescriptor(
        typeId = "slider", label = "滑条卡", klass = SliderCard2::class,
        render = { c, env -> SliderCardView(c, env.state, env.act) },
        scriptOf = { it.script },
        summarize = { d -> "把【${d.label}】设为【${d.min.toInt()}~${d.max.toInt()}${d.unit}】" }
    )
    private val segmented = CardTypeDescriptor(
        typeId = "segmented", label = "档位卡", klass = SegmentedCard2::class,
        render = { c, env -> SegmentedCardView(c, env.state, env.act) },
        scriptOf = { it.script },
        summarize = { d -> "把【${d.label}】设为【${d.options.joinToString("/")}】" }
    )
    private val action = CardTypeDescriptor(
        typeId = "action", label = "动作卡", klass = ActionCard2::class,
        render = { c, env -> ActionCardView(c, env.state, env.act) },
        scriptOf = { it.script },
        summarize = { d -> "执行【${d.label}】" }
    )
    private val scene = CardTypeDescriptor(
        typeId = "scene", label = "场景卡", klass = SceneCard2::class,
        render = { c, env -> SceneCardView(c, env.act, running = env.sceneRunning, progress = env.sceneProgress) },
        scriptOf = { "" },
        summarize = { d -> "依次执行 ${d.steps.size} 个脚本" }
    )
    private val status = CardTypeDescriptor(
        typeId = "status", label = "状态卡", klass = StatusCard2::class,
        render = { c, env -> StatusCardView(c, env.state, env.act) },
        scriptOf = { it.stateScript },
        summarize = { d -> "状态展示【${d.label}】" }
    )
    private val output = CardTypeDescriptor(
        typeId = "output", label = "输出卡", klass = OutputCard2::class,
        render = { c, env -> OutputCardView(c, env.logLines, env.act) },
        scriptOf = { "" },
        summarize = { "输出区（调试用）" }
    )
    // 网页卡：内嵌 WebView（本地 dashboard/HA），无脚本无状态
    private val web = CardTypeDescriptor(
        typeId = "web", label = "网页卡", klass = WebCard2::class,
        render = { c, env -> WebCardView(c, env.act) },
        scriptOf = { "" },
        summarize = { d -> "网页【${d.label}】" }
    )
    private val custom = CardTypeDescriptor(
        typeId = "custom", label = "自定义卡", klass = CustomCard2::class,
        render = { c, env -> CustomCardView(c, env.state, env.customErrors, env.act) },
        scriptOf = { it.tap?.script ?: "" },
        summarize = { d -> "自定义卡：${d.actions.size} 个动作" }
    )
    // 面板 4.0 R1：组合卡（原语树）——卡片能力从封闭卡型升级为原语组合；旧 8 卡型永久保留为语法糖
    private val composite = CardTypeDescriptor(
        typeId = "composite", label = "组合卡", klass = CompositeCard2::class,
        render = { c, env -> CompositeCardView(c, env.state, env.customErrors, env.act) },
        scriptOf = { "" },  // 脚本绑定在原语上（toggle/slider/button 等），无主脚本
        summarize = { d -> "组合卡：${d.tree.size} 个原语" }
    )

    /** 全部已注册卡型（新增卡型在此追加一项即可）。 */
    val descriptors: List<CardTypeDescriptor<out CardSpec2>> =
        listOf(toggle, slider, segmented, action, scene, status, output, web, custom, composite)

    @Suppress("UNCHECKED_CAST")
    private fun descOf(card: CardSpec2): CardTypeDescriptor<CardSpec2>? =
        descriptors.firstOrNull { it.klass.isInstance(card) } as? CardTypeDescriptor<CardSpec2>

    /** 卡片 → 类型标识（与原 typeOf 同值）。 */
    fun typeOf(card: CardSpec2): String = descOf(card)?.typeId ?: "custom"

    /** 卡片主脚本引用（custom/scene 无主脚本返回空）。 */
    fun scriptOf(card: CardSpec2): String = descOf(card)?.scriptOf?.invoke(card) ?: ""

    /** 参数摘要句（编辑器属性表单顶部展示）。 */
    fun summarize(draft: CardDraft): String =
        descriptors.firstOrNull { it.typeId == draft.type }?.summarize?.invoke(draft)
            ?: "执行【${draft.label}】"

    /** 卡型选项列表（编辑器形态选择器用）。 */
    fun typeOptions(): List<Pair<String, String>> = descriptors.map { it.typeId to it.label }

    /**
     * 统一渲染入口（面板页与编辑器预览共用，消灭双分发表）。
     * 未注册的卡片类型（未来新增漏注册）渲染为错误占位而不是静默消失。
     */
    @Composable
    fun Render(card: CardSpec2, env: CardRenderEnv) {
        val desc = descOf(card)
        if (desc != null) desc.render(card, env)
        else androidx.compose.material3.Text(
            "未注册的卡片类型：${card::class.simpleName}",
            color = androidx.compose.material3.MaterialTheme.colorScheme.error
        )
    }
}
