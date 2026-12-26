package com.pyassist.ui.panel

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.ui.theme.contentCardMaterial

/** 卡片回调集合：run=执行脚本（card 用于执行态定位/乐观回拨归属，script 为实际执行脚本——CustomCard 动作脚本与卡脚本可不同），setState=乐观状态回写，hint=轻提示。 */
data class CardActions(
    val run: (card: CardSpec2, script: String, extras: Map<String, String>, confirm: String) -> Unit,
    val setState: (key: String, value: String) -> Unit,
    val hint: (String) -> Unit,
    val menu: (() -> Unit)? = null,
    val runScene: (card: SceneCard2) -> Unit = {},
    /** link 原语的面板跳转（入参=目标面板目录名）；默认 no-op（小组件等无导航场景）。 */
    val openPanel: (String) -> Unit = {}
)

/** 品牌渐变（与主题令牌/AI 助手头像同源；单点定义 = LiquidTokens.AccentGradient）。 */
val PanelBrandGradient = com.pyassist.ui.theme.LiquidTokens.AccentGradient

// ─── 面板设计令牌（R3 视觉统一：全卡件唯一来源，消除散装尺寸/间距/字阶） ───

/** 卡片圆角。 */
internal val PanelCardCorner = 20.dp

/** 卡片内边距（唯一值，替代散装 15/8/10）。 */
internal val PanelCardPadding = 14.dp

/** 卡内图标徽章统一尺寸（替代散装 24/30/32/34/38/48）。 */
internal val PanelBadgeSize = 36.dp

/** 磁贴型卡片（动作/场景）的徽章尺寸（稍大但不失控）。 */
internal val PanelBadgeSizeTile = 40.dp

/** 语义色 token → 当前主题颜色（方案 §三 状态色规范，custom 卡禁裸 hex 的原因）。 */
@Composable
fun stateColor(token: String): Color = when (token) {
    "active", "primary" -> MaterialTheme.colorScheme.primary
    "secondary" -> MaterialTheme.colorScheme.secondary
    "running", "tertiary" -> MaterialTheme.colorScheme.tertiary
    "error" -> MaterialTheme.colorScheme.error
    "surface" -> MaterialTheme.colorScheme.surfaceVariant
    else -> MaterialTheme.colorScheme.surfaceVariant
}

/** "$key" 状态引用解析：命中取值，缺键 "—"；字面 $ 写 $$。 */
fun resolveRef(text: String, state: Map<String, String>): String {
    if (!text.contains('$')) return text
    val replaced = text.replace("$$", "\u0000")
        .replace(Regex("""\$([\u4e00-\u9fffA-Za-z0-9_.-]+)""")) { m -> state[m.groupValues[1]] ?: "—" }
    return replaced.replace("\u0000", "$")
}

/**
 * 图标徽章（科技感视觉核心件）：圆角方形底 + 图标。
 * active=true 用品牌渐变底 + 白图标（点亮态）；否则 surfaceContainerHigh 底 + 语义色图标。
 */
@Composable
fun IconBadge(
    icon: String,
    size: Dp = 40.dp,
    active: Boolean = false,
    tint: Color? = null
) {
    val shape = RoundedCornerShape((size.value * 0.32f).dp)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .then(
                if (active) Modifier.background(PanelBrandGradient)
                else Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ),
        contentAlignment = Alignment.Center
    ) {
        PanelGlyph(
            icon,
            size = size * 0.55f,
            tint = tint ?: (if (active) Color.White else MaterialTheme.colorScheme.onSurfaceVariant),
            fallbackFontSize = (size.value * 0.5f).sp
        )
    }
}

/**
 * 卡片通用外壳（液态玻璃材质）：ContentCard 同款实底卡（[com.pyassist.ui.theme.contentCardMaterial]，active 染
 * primary 浅底色 + primary 描边），按压 0.96 弹性缩放反馈；点按/长按由各卡自行接。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CardShell(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    active: Boolean = false,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessHigh
        ),
        label = "cardPress"
    )
    val clickModifier = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = interactionSource,
            indication = null,  // 自绘缩放反馈，不再要水波纹
            onClick = onClick ?: {},
            onLongClick = onLongClick
        )
    } else Modifier
    val shape = RoundedCornerShape(PanelCardCorner)
    androidx.compose.material3.Surface(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .then(clickModifier)
            .contentCardMaterial(
                shape,
                if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent
            ),
        shape = shape,
        color = Color.Transparent,
        border = if (active) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)) else null
    ) {
        Box(Modifier.padding(PanelCardPadding)) { content() }
    }
}

/** 开关卡：图标徽章（点亮=品牌渐变） + 名称 + Switch；点卡切换并执行，失败回拨依赖状态回流。 */
@Composable
fun ToggleCardView(card: ToggleCard2, state: Map<String, String>, act: CardActions) {
    val key = PanelState.keyOf(card.stateKey, card.binding, card.id)
    val on = PanelState.isOn(state[key])
    CardShell(active = on, onClick = {
        val newVal = (!on).toString()
        act.setState(key, newVal)
        val extras = card.fixed.toMutableMap()
        if (card.binding.isNotBlank()) extras[card.binding] = newVal
        act.run(card, card.script, extras, "")
    }, onLongClick = act.menu) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(
                card.icon.ifBlank { "power" }, size = PanelBadgeSize, active = on,
                tint = if (on) null else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.size(11.dp))
            Text(
                card.label, style = MaterialTheme.typography.titleSmall,
                color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Switch(checked = on, onCheckedChange = null)
        }
    }
}

/** 滑条卡：拖动实时回显，松手才执行。 */
@Composable
fun SliderCardView(card: SliderCard2, state: Map<String, String>, act: CardActions) {
    val key = PanelState.keyOf(card.stateKey, card.binding, card.id)
    val lo = minOf(card.min, card.max)
    val hi = maxOf(card.min, card.max)
    val saved = (PanelState.parseNum(state[key]) ?: lo).coerceIn(lo, hi)
    // 拖动途中不被外部状态回流重置（remember 键不含 saved；非拖动时才同步）
    var dragValue by remember(card.id, key) { mutableFloatStateOf(saved) }
    var dragging by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(saved) { if (!dragging) dragValue = saved }
    CardShell(onLongClick = act.menu) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(card.icon.ifBlank { "sliders" }, size = PanelBadgeSize)
                Spacer(Modifier.size(10.dp))
                Text(
                    card.label, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                // 数值大号加粗，科技感数字位
                Text(
                    "${dragValue.toInt()}${card.unit}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Slider(
                value = dragValue,
                onValueChange = { dragging = true; dragValue = it },
                onValueChangeFinished = {
                    dragging = false
                    val v = dragValue.toInt().toString()
                    act.setState(key, v)
                    val extras = card.fixed.toMutableMap()
                    if (card.binding.isNotBlank()) extras[card.binding] = v
                    act.run(card, card.script, extras, "")
                },
                valueRange = lo..hi,
                // steps 可为 -1（step > 值域）直接崩组合，钳到 ≥0
                steps = if (card.step > 0) (((hi - lo) / card.step).toInt() - 1).coerceAtLeast(0) else 0
            )
        }
    }
}

/** 档位卡：enum 参数 → SegmentedButton，当前档高亮，点档位执行。 */
@Composable
fun SegmentedCardView(card: SegmentedCard2, state: Map<String, String>, act: CardActions) {
    val key = PanelState.keyOf(card.stateKey, card.binding, card.id)
    // B13：无状态回写前不高亮任何档位（默认首选项是"假状态"）
    val current = state[key] ?: ""
    CardShell(onLongClick = act.menu) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(card.icon.ifBlank { "tune" }, size = PanelBadgeSize)
                Spacer(Modifier.size(10.dp))
                Text(card.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                card.options.forEachIndexed { i, opt ->
                    SegmentedButton(
                        selected = opt == current,
                        onClick = {
                            act.setState(key, opt)
                            val extras = card.fixed.toMutableMap()
                            if (card.binding.isNotBlank()) extras[card.binding] = opt
                            act.run(card, card.script, extras, "")
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = card.options.size)
                    ) { Text(opt, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
                }
            }
        }
    }
}

/** 动作卡：米家磁贴形态——品牌渐变图标徽章 + 名称；点按执行。 */
@Composable
fun ActionCardView(card: ActionCard2, state: Map<String, String>, act: CardActions) {
    CardShell(onClick = {
        val extras = card.fixed.toMutableMap()
        if (card.sendState) state.forEach { (k, v) -> extras.putIfAbsent(k, v) }
        act.run(card, card.script, extras, card.confirm)
    }, onLongClick = act.menu) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconBadge(
                card.icon.ifBlank { "bolt" }, size = PanelBadgeSizeTile,
                tint = stateColor(card.color)
            )
            Spacer(Modifier.height(8.dp))
            Text(
                card.label, style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

/** 场景卡：点按顺序执行全部步骤（P3），执行中显示步数进度。 */
@Composable
fun SceneCardView(card: SceneCard2, act: CardActions, running: Boolean = false, progress: Pair<Int, Int>? = null) {
    CardShell(active = running, onClick = { if (!running) act.runScene(card) }, onLongClick = act.menu) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box {
                IconBadge(card.icon.ifBlank { "home" }, size = PanelBadgeSizeTile, tint = MaterialTheme.colorScheme.tertiary)
                if (card.steps.isNotEmpty()) {
                    val badge = if (running && progress != null) "${progress.first}/${progress.second}" else "${card.steps.size}"
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .background(MaterialTheme.colorScheme.tertiaryContainer, RoundedCornerShape(50))
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                card.label + if (running) "（执行中）" else "",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

/** 状态卡：只读行，stateScript 非空时提供手动刷新；有值时徽章点亮。 */
@Composable
fun StatusCardView(card: StatusCard2, state: Map<String, String>, act: CardActions) {
    val value = state[PanelState.keyOf(card.stateKey, null, card.id)]
    CardShell(onClick = if (card.stateScript.isNotBlank()) {
        { act.run(card, card.stateScript, emptyMap(), "") }
    } else null, onLongClick = act.menu) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(card.icon.ifBlank { "chart" }, size = PanelBadgeSize, active = value != null)
            Spacer(Modifier.size(10.dp))
            Text(
                card.label, style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Text(
                (value ?: "—") + card.unit, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** 输出卡：等宽字体日志区（pyassist.panel.log 追加，P1 全面板共享）；终端风格深色底 + 内描边。 */
@Composable
fun OutputCardView(card: OutputCard2, logLines: List<String>, act: CardActions) {
    CardShell(onLongClick = act.menu) {
        Column {
            if (card.label.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge("grid", size = PanelBadgeSize)
                    Spacer(Modifier.size(8.dp))
                    Text(card.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                val scroll = rememberScrollState()
                androidx.compose.runtime.LaunchedEffect(logLines.size) {
                    scroll.animateScrollTo(scroll.maxValue)
                }
                Text(
                    if (logLines.isEmpty()) "（暂无输出）" else logLines.joinToString("\n"),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxSize().verticalScroll(scroll)
                )
            }
        }
    }
}

/**
 * 自定义卡：封闭词表拼装（方案 §三）——图标/标题/副标题/徽标/进度/动作排，
 * 状态规则驱动图标与颜色；errors 非空时卡面标红展示原因。
 */
@Composable
fun CustomCardView(card: CustomCard2, state: Map<String, String>, errors: List<String>, act: CardActions) {
    val rule = card.state?.let { st ->
        val v = state[st.key]
        st.rules.firstOrNull { it.eq.isNotEmpty() && it.eq == v }
            ?: st.rules.firstOrNull { it.default || it.eq.isEmpty() }
    }
    val colorToken = rule?.color?.takeIf { it.isNotBlank() } ?: "idle"
    val icon = rule?.icon?.takeIf { it.isNotBlank() } ?: card.icon
    val title = rule?.label?.takeIf { it.isNotBlank() } ?: card.label

    CardShell(
        onClick = card.tap?.let { tap ->
            {
                if (errors.isEmpty()) act.run(card, tap.script, tap.fixed, card.confirm)
                else act.hint("卡片定义不合法，见卡面红字")
            }
        },
        onLongClick = act.menu
    ) {
        Column {
            if (errors.isNotEmpty()) {
                Text(
                    "⚠ ${errors.first()}${if (errors.size > 1) " 等 ${errors.size} 项" else ""}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(6.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon.isNotBlank()) {
                    // custom 卡状态色语义优先：徽章底色=状态色淡染 + 图标取状态色（不用品牌渐变盖掉 error/running 语义）
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(stateColor(colorToken).copy(alpha = if (colorToken == "idle") 0.35f else 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        PanelGlyph(icon, size = 22.dp, tint = if (colorToken == "idle") MaterialTheme.colorScheme.onSurfaceVariant else stateColor(colorToken), fallbackFontSize = 20.sp)
                    }
                    Spacer(Modifier.size(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    if (title.isNotBlank()) {
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (card.subtitle.isNotBlank()) {
                        Text(
                            resolveRef(card.subtitle, state),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                card.badges.forEach { b ->
                    val t = resolveRef(b.text, state)
                    if (t.isNotBlank() && t != "—") {
                        Text(
                            t, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .background(stateColor(b.color).copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            card.progress?.let { p ->
                Spacer(Modifier.height(8.dp))
                val v = PanelState.parseNum(state[p.key]) ?: 0f
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { (v / p.max).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "${v.toInt()}/${p.max.toInt()}${p.unit}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (card.actions.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    card.actions.forEach { a ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clickable { act.run(card, a.script, a.fixed, "") }
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            if (a.icon.isNotBlank()) {
                                PanelGlyph(
                                    a.icon, size = 14.dp,
                                    tint = MaterialTheme.colorScheme.primary, fallbackFontSize = 13.sp
                                )
                                if (a.label.isNotBlank()) Spacer(Modifier.size(4.dp))
                            }
                            Text(
                                a.label.ifBlank { if (a.icon.isBlank()) "执行" else "" },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 坏卡占位：解析失败的卡标红显示原因，不炸整面板。 */
@Composable
fun ErrorCardView(message: String) {
    com.pyassist.ui.theme.ContentCard(
        shape = RoundedCornerShape(PanelCardCorner),
        containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.10f)
    ) {
        Column(Modifier.padding(PanelCardPadding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge("bell", size = PanelBadgeSize, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.size(8.dp))
                Text("卡片加载失败", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(6.dp))
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
