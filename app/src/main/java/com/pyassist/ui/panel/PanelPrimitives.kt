package com.pyassist.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * 面板 4.0 R1 组合卡渲染层：原语树 → Compose。
 * 原语分四类：布局（row/column/spacer）、展示（text/badge/icon/progress/sparkline/divider）、
 * 输入（toggle/slider/segmented）、动作（button/actionrow）。
 * 与 8 个旧卡型同源复用 CardShell/stateColor/resolveRef/act；新增原语只需在此加分支 + PanelModel 加节点类。
 */
@Composable
fun CompositeCardView(
    card: CompositeCard2, state: Map<String, String>, errors: List<String>, act: CardActions,
    editor: PrimitiveEditorHooks? = null
) {
    CardShell(onLongClick = act.menu, active = card.accent == "primary") {
        Column(Modifier.fillMaxWidth()) {
            if (errors.isNotEmpty()) {
                Text(
                    "⚠ ${errors.first()}${if (errors.size > 1) " 等 ${errors.size} 项" else ""}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(6.dp))
            }
            if (card.label.isNotBlank() || card.icon.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (card.icon.isNotBlank()) {
                        IconBadge(
                            card.icon, size = PanelBadgeSize,
                            tint = if (card.accent.isNotBlank()) stateColor(card.accent) else null
                        )
                        Spacer(Modifier.size(10.dp))
                    }
                    Text(
                        card.label,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (card.accent.isNotBlank()) stateColor(card.accent)
                        else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            card.tree.forEachIndexed { i, node ->
                EditorWrap(editor, "$i") { PrimitiveRenderer(node, card, state, act, editor, "$i") }
            }
        }
    }
}

/** 画板编辑挂钩（低代码画板）：null=纯渲染（现状零变化）；非空时每个原语包可点选壳。 */
class PrimitiveEditorHooks(val sel: String, val onSelect: (String) -> Unit)

/** 编辑态包装：点选回报路径 + 选中描边（仅 editor 非空生效）。 */
@Composable
internal fun EditorWrap(hooks: PrimitiveEditorHooks?, path: String, content: @Composable () -> Unit) {
    if (hooks == null) {
        content()
        return
    }
    Box(
        Modifier
            .clickable { hooks.onSelect(path) }
            .then(
                if (hooks.sel == path) Modifier.border(
                    2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)
                ) else Modifier
            )
    ) { content() }
}

/** 递归渲染一个原语节点。editor/path：画板编辑态挂钩（默认纯渲染）。 */
@Composable
fun PrimitiveRenderer(
    node: PrimitiveNode, card: CompositeCard2, state: Map<String, String>, act: CardActions,
    editor: PrimitiveEditorHooks? = null, path: String = ""
) {
    when (node) {
        is RowNode -> Row(
            horizontalArrangement = Arrangement.spacedBy(node.gap.dp),
            verticalAlignment = when (node.align) {
                "top" -> Alignment.Top
                "bottom" -> Alignment.Bottom
                else -> Alignment.CenterVertically
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            node.children.forEachIndexed { i, c ->
                val childPath = if (path.isEmpty()) "$i" else "$path.$i"
                EditorWrap(editor, childPath) { PrimitiveRenderer(c, card, state, act, editor, childPath) }
            }
        }

        is ColumnNode -> Column(
            verticalArrangement = Arrangement.spacedBy(node.gap.dp),
            horizontalAlignment = when (node.align) {
                "center" -> Alignment.CenterHorizontally
                "end" -> Alignment.End
                else -> Alignment.Start
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            node.children.forEachIndexed { i, c ->
                val childPath = if (path.isEmpty()) "$i" else "$path.$i"
                EditorWrap(editor, childPath) { PrimitiveRenderer(c, card, state, act, editor, childPath) }
            }
        }

        is SpacerNode -> Spacer(Modifier.height(node.height.dp))

        is TextNode -> Text(
            resolveRef(node.value, state),
            style = when (node.size) {
                "label" -> MaterialTheme.typography.labelMedium
                "title" -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.bodyMedium
            },
            fontWeight = if (node.bold) FontWeight.Bold else null,
            color = if (node.color.isNotBlank()) stateColor(node.color) else MaterialTheme.colorScheme.onSurface,
            maxLines = node.maxLines,
            overflow = TextOverflow.Ellipsis
        )

        is BadgeNode -> {
            val t = resolveRef(node.text, state)
            if (t.isNotBlank() && t != "—") {
                Text(
                    t,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier
                        .background(stateColor(node.color).copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }

        is IconNode -> PanelGlyph(
            node.name, size = node.size.dp,
            tint = if (node.color.isNotBlank()) stateColor(node.color) else MaterialTheme.colorScheme.onSurfaceVariant,
            fallbackFontSize = (node.size * 0.9f).sp
        )

        is ProgressNode -> {
            val v = PanelState.parseNum(state[node.key]) ?: 0f
            val safeMax = if (node.max > 0) node.max else 100f  // max<=0 防 NaN（配置错误不该崩渲染）
            LinearProgressIndicator(
                progress = { (v / safeMax).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "${v.toInt()}/${safeMax.toInt()}${node.unit}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        is SparklineNode -> SparklineView(
            values = (state[node.key] ?: "").split(",").mapNotNull { PanelState.parseNum(it) },
            height = node.height,
            colorToken = node.color,
            values2 = if (node.key2.isBlank()) emptyList()
            else (state[node.key2] ?: "").split(",").mapNotNull { PanelState.parseNum(it) },
            threshold = node.threshold,
            labels = node.labels
        )

        is KvNode -> Column(Modifier.fillMaxWidth()) {
            node.keys.forEach { k ->
                val v = state[k]
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        k,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        v ?: "—",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (v != null) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        is ListNode -> {
            val raw = state[node.key] ?: ""
            // data 层列表键已并轨为 JSON 数组字符串；解析失败/非数组 → 非空按单行原文兜底
            val arr = try {
                PanelStore.json.parseToJsonElement(raw) as? JsonArray
            } catch (_: Exception) {
                null
            }
            Column(Modifier.fillMaxWidth()) {
                if (arr == null || arr.isEmpty()) {
                    if (arr == null && raw.isNotBlank()) {
                        Text(
                            raw,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    } else {
                        Text(
                            node.empty,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    // 最新在前：取末尾 max 条倒序
                    arr.takeLast(node.max).asReversed().forEach { el ->
                        Text(
                            if (el is JsonPrimitive) el.content else el.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
        }

        is DividerNode -> Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        )

        is ToggleNode -> {
            val key = PanelState.keyOf(node.stateKey, node.binding, null)
            val on = PanelState.isOn(state[key])
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        val newVal = (!on).toString()
                        act.setState(key, newVal)
                        val extras = node.fixed.toMutableMap()
                        if (node.binding.isNotBlank()) extras[node.binding] = newVal
                        if (node.script.isNotBlank()) act.run(card, node.script, extras, "")
                    }
                    .padding(vertical = 2.dp)
            ) {
                if (node.label.isNotBlank()) {
                    Text(node.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Switch(checked = on, onCheckedChange = null)
            }
        }

        is SliderNode -> {
            val key = PanelState.keyOf(node.stateKey, node.binding, node.label)
            val lo = minOf(node.min, node.max)
            val hi = maxOf(node.min, node.max)
            val saved = (PanelState.parseNum(state[key]) ?: lo).coerceIn(lo, hi)
            // 拖动途中不被外部状态回流重置（remember 键不含 saved；松手/非拖动时才同步）
            var drag by remember(card.id, key) { mutableFloatStateOf(saved) }
            var dragging by remember { mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(saved) { if (!dragging) drag = saved }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (node.label.isNotBlank()) {
                    Text(node.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Text(
                    "${drag.toInt()}${node.unit}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Slider(
                value = drag,
                onValueChange = { dragging = true; drag = it },
                onValueChangeFinished = {
                    dragging = false
                    val v = drag.toInt().toString()
                    act.setState(key, v)
                    val extras = node.fixed.toMutableMap()
                    if (node.binding.isNotBlank()) extras[node.binding] = v
                    if (node.script.isNotBlank()) act.run(card, node.script, extras, "")
                },
                valueRange = lo..hi,
                // steps 可为 -1（step > 值域）直接崩组合，钳到 ≥0
                steps = if (node.step > 0) (((hi - lo) / node.step).toInt() - 1).coerceAtLeast(0) else 0
            )
        }

        is SegmentedNode -> {
            val key = PanelState.keyOf(node.stateKey, node.binding, null)
            // B13：无状态回写前不高亮任何档位（默认首选项是"假状态"）
            val current = state[key] ?: ""
            if (node.label.isNotBlank()) {
                Text(node.label, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                node.options.forEachIndexed { i, opt ->
                    SegmentedButton(
                        selected = opt == current,
                        onClick = {
                            act.setState(key, opt)
                            val extras = node.fixed.toMutableMap()
                            if (node.binding.isNotBlank()) extras[node.binding] = opt
                            if (node.script.isNotBlank()) act.run(card, node.script, extras, "")
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = node.options.size)
                    ) { Text(opt, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
                }
            }
        }

        is SelectNode -> {
            val key = PanelState.keyOf(node.stateKey, node.binding, null)
            // 与 segmented 同约：无状态回写前不显示选中项（默认首选项是"假状态"）
            val current = state[key] ?: ""
            var open by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                if (node.label.isNotBlank()) {
                    Text(node.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Box {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clickable { open = true }
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            current.ifBlank { "请选择" },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (current.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.primary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            Icons.Default.ArrowDropDown, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        node.options.forEach { opt ->
                            DropdownMenuItem(
                                text = { Text(opt) },
                                onClick = {
                                    open = false
                                    if (opt == current) return@DropdownMenuItem
                                    act.setState(key, opt)
                                    val extras = node.fixed.toMutableMap()
                                    if (node.binding.isNotBlank()) extras[node.binding] = opt
                                    if (node.script.isNotBlank()) act.run(card, node.script, extras, "")
                                }
                            )
                        }
                    }
                }
            }
        }

        is ButtonNode -> Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { act.run(card, node.script, node.fixed, node.confirm) }
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 9.dp)
        ) {
            if (node.icon.isNotBlank()) {
                PanelGlyph(node.icon, size = 15.dp, tint = MaterialTheme.colorScheme.primary, fallbackFontSize = 14.sp)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                node.label.ifBlank { "执行" },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }

        is LinkNode -> {
            val context = androidx.compose.ui.platform.LocalContext.current
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (node.url.isNotBlank()) {
                            try {
                                context.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(node.url)
                                    )
                                )
                            } catch (_: Exception) {
                                act.hint("无法打开链接: ${node.url}")
                            }
                        } else if (node.panel.isNotBlank() && '/' !in node.panel && '\\' !in node.panel) {
                            act.openPanel(node.panel)
                        }
                    }
                    .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                PanelGlyph(
                    node.icon.ifBlank { "link" }, size = 15.dp,
                    tint = MaterialTheme.colorScheme.tertiary, fallbackFontSize = 14.sp
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    node.label.ifBlank { node.url.ifBlank { node.panel } }.ifBlank { "打开" },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }

        is GaugeNode -> GaugeView(
            value = PanelState.parseNum(state[node.key]) ?: 0f,
            max = if (node.max > 0) node.max else 100f, unit = node.unit, colorToken = node.color
        )
        is ImageNode -> WorkspaceImage(
            src = resolveRef(node.src, state),  // src 支持 $key：脚本/HTTP 源写路径键即可刷新画面
            height = node.height,
            onClick = if (node.script.isNotBlank()) ({ act.run(card, node.script, node.fixed, "") }) else null
        )
        is TextFieldNode -> {
            val key = node.stateKey.ifBlank { node.binding }
            // 输入途中不被外部状态回流覆盖（remember 键不含 state 值；非焦点时才同步外部值）
            var text by remember(node.label, key) { mutableStateOf(state[key] ?: "") }
            var focused by remember { mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(state[key]) {
                if (!focused) text = state[key] ?: ""
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
                label = { Text(node.label.ifBlank { "输入" }) },
                placeholder = { if (node.hint.isNotBlank()) Text(node.hint) },
                suffix = { if (node.unit.isNotBlank()) Text(node.unit) },
                singleLine = true,
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = {
                    var out = text.trim()
                    if (node.numeric) {
                        // 数字模式：非数字不提交（面板状态不写垃圾值）；min<max 时钳到值域
                        val n = out.toFloatOrNull()
                        if (n == null) {
                            act.hint("${node.label.ifBlank { "输入" }}需要数字")
                            return@KeyboardActions
                        }
                        out = PanelState.numStr(if (node.min < node.max) n.coerceIn(node.min, node.max) else n)
                        text = out
                    }
                    act.setState(key, out)
                    val extras = mutableMapOf<String, String>()
                    if (node.binding.isNotBlank()) extras[node.binding] = out
                    if (node.script.isNotBlank()) act.run(card, node.script, extras, "")
                }),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = if (node.numeric) androidx.compose.ui.text.input.KeyboardType.Decimal
                    else androidx.compose.ui.text.input.KeyboardType.Text,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done
                )
            )
        }
        is StepperNode -> {
            val key = node.key
            // min>max 时 coerceIn 抛 empty range——配置错误降级为交换边界，不崩渲染
            val lo = minOf(node.min, node.max)
            val hi = maxOf(node.min, node.max)
            val v = (PanelState.parseNum(state[key]) ?: lo).coerceIn(lo, hi)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (node.label.isNotBlank()) {
                    Text(node.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.background(
                        MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp)
                    )
                ) {
                    Text("−", style = MaterialTheme.typography.titleMedium, modifier = Modifier
                        .clickable {
                            // B12：整数值写 "41" 而非 "41.0"，与 slider 卡格式统一
                            val nv = PanelState.numStr((v - node.step).coerceIn(lo, hi))
                            act.setState(key, nv)
                            if (node.script.isNotBlank()) act.run(card, node.script, mapOf(key to nv), "")
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp))
                    Text(
                        "${v.toInt()}${node.unit}",
                        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                    Text("+", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier
                        .clickable {
                            val nv = PanelState.numStr((v + node.step).coerceIn(lo, hi))
                            act.setState(key, nv)
                            if (node.script.isNotBlank()) act.run(card, node.script, mapOf(key to nv), "")
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        }
        is BoxNode -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(stateColor(node.color).copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                .padding(node.pad.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            node.children.forEachIndexed { i, c ->
                val childPath = if (path.isEmpty()) "$i" else "$path.$i"
                EditorWrap(editor, childPath) { PrimitiveRenderer(c, card, state, act, editor, childPath) }
            }
        }
        is ActionRowNode -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            node.actions.forEach { a ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clickable { act.run(card, a.script, a.fixed, "") }
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    if (a.icon.isNotBlank()) {
                        PanelGlyph(a.icon, size = 14.dp, tint = MaterialTheme.colorScheme.primary, fallbackFontSize = 13.sp)
                        if (a.label.isNotBlank()) Spacer(Modifier.width(4.dp))
                    }
                    Text(a.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** 迷你趋势图：折线 + 数据点（状态值为逗号分隔数字）。
 *  values2 非空叠加第二序列（只画线不画点）；threshold>0 画虚线阈值；labels=true 右上角标注最小/最大值。 */
@Composable
fun SparklineView(
    values: List<Float>, height: Int, colorToken: String,
    values2: List<Float> = emptyList(), threshold: Float = 0f, labels: Boolean = false
) {
    if (values.isEmpty() && values2.isEmpty()) return
    val color = if (colorToken.isBlank()) MaterialTheme.colorScheme.primary else stateColor(colorToken)
    val color2 = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    val thresholdColor = MaterialTheme.colorScheme.outlineVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.fillMaxWidth().height(height.dp)) {
        // 刻度范围 = 主序列 ∪ 第二序列 ∪ threshold（若非 0）
        val all = values + values2 + if (threshold != 0f) listOf(threshold) else emptyList()
        val mn = all.min()
        val mx = all.max()
        val range = (mx - mn).takeIf { it > 0f } ?: 1f
        fun yOf(v: Float) = size.height - ((v - mn) / range) * (size.height - 8f) - 4f
        if (threshold > 0f) {
            val y = yOf(threshold)
            drawLine(
                thresholdColor, Offset(0f, y), Offset(size.width, y),
                strokeWidth = 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f))
            )
        }
        if (values2.isNotEmpty()) {
            val stepX2 = if (values2.size > 1) size.width / (values2.size - 1) else size.width
            var prev2: Offset? = null
            values2.forEachIndexed { i, v ->
                val p = Offset(stepX2 * i, yOf(v))
                prev2?.let { drawLine(color2, it, p, strokeWidth = 3f, cap = StrokeCap.Round) }
                prev2 = p
            }
        }
        val stepX = if (values.size > 1) size.width / (values.size - 1) else size.width
        var prev: Offset? = null
        values.forEachIndexed { i, v ->
            val p = Offset(stepX * i, yOf(v))
            prev?.let { drawLine(color, it, p, strokeWidth = 4f, cap = StrokeCap.Round) }
            drawCircle(color, radius = 5f, center = p)
            prev = p
        }
        if (labels && values.isNotEmpty()) {
            val paint = android.graphics.Paint().apply {
                this.color = labelColor.toArgb()
                textSize = 28f
                textAlign = android.graphics.Paint.Align.RIGHT
                isAntiAlias = true
            }
            drawContext.canvas.nativeCanvas.drawText(PanelState.numStr(values.max()), size.width - 4f, 26f, paint)
            drawContext.canvas.nativeCanvas.drawText(PanelState.numStr(values.min()), size.width - 4f, 54f, paint)
        }
    }
}

/** 弧形仪表盘：270° 弧 + 中心数值。 */
@Composable
fun GaugeView(value: Float, max: Float, unit: String, colorToken: String) {
    val color = if (colorToken.isBlank()) MaterialTheme.colorScheme.primary else stateColor(colorToken)
    val frac = if (max > 0f) (value / max).coerceIn(0f, 1f) else 0f
    val track = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(Modifier.fillMaxWidth().height(110.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(100.dp)) {
            val stroke = 10f
            drawArc(
                color = track,
                startAngle = 135f, sweepAngle = 270f, useCenter = false,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = StrokeCap.Round)
            )
            drawArc(
                color = color,
                startAngle = 135f, sweepAngle = 270f * frac, useCenter = false,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "${value.toInt()}$unit",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold
            )
        }
    }
}

/** workspace 图片：按目标高度降采样解码（IO 线程），失败占位；onClick 非空时点按触发（如重新抓拍）。 */
@Composable
fun WorkspaceImage(src: String, height: Int, onClick: (() -> Unit)? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var bmp by remember(src) { mutableStateOf<android.graphics.Bitmap?>(null) }
    androidx.compose.runtime.LaunchedEffect(src) {
        val loaded = withContext(Dispatchers.IO) {
            try {
                val f = java.io.File(context.filesDir, "workspace/$src")
                if (!f.exists()) return@withContext null
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
                opts.inSampleSize = maxOf(1, opts.outWidth / 900)
                opts.inJustDecodeBounds = false
                android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            } catch (_: Exception) {
                null
            }
        }
        if (loaded != null) bmp = loaded
    }
    val b = bmp
    if (b == null) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(height.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
            contentAlignment = Alignment.Center
        ) {
            Text("图片不可用: $src", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        androidx.compose.foundation.Image(
            bitmap = b.asImageBitmap(),
            contentDescription = src,
            modifier = Modifier
                .fillMaxWidth()
                .height(height.dp)
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop
        )
    }
}
