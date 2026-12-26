package com.pyassist.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import com.pyassist.ui.theme.GlassModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.data.ParamSpec
import com.pyassist.data.ScriptParamExtractor
import com.pyassist.data.db.ScriptEntity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.File

/** 编辑器草稿：一张卡的完整可编辑状态（新建时 original=null）。 */
data class CardDraft(
    val original: CardSpec2?,
    val type: String,
    val script: String,
    val params: List<ParamSpec>,
    val label: String,
    val icon: String,
    val confirm: String,
    val binding: String,
    val stateKey: String,
    val min: Float,
    val max: Float,
    val step: Float,
    val unit: String,
    val options: List<String>,
    val color: String,
    val fixed: MutableMap<String, String>,
    val sendState: Boolean,
    val steps: MutableList<SceneStep2>,
    val layout: String,
    val subtitle: String,
    val stateKeyRule: String,
    val rules: MutableList<StateRule2>,
    val badges: MutableList<BadgeSpec2>,
    val progressKey: String,
    val progressMax: Float,
    val progressUnit: String,
    val actions: MutableList<CustomAction2>,
    val tapScript: String,
    val tapFixed: MutableMap<String, String>,
    /** 整卡点按的图标/标签（往返保留——此前 draftFrom 只读 script/fixed，进一次编辑器就被抹掉）。 */
    val tapIcon: String = "",
    val tapLabel: String = "",
    /** 跨端执行目标设备名（空=本机；非空=经 RemoteApi 调配对设备的暴露脚本）。 */
    val device: String = "",
    /** R2 场景：serial（默认，顺序执行）/ parallel（并发）。 */
    val sceneMode: String = "serial",
    /** R1 组合卡：原语树/显隐表达式/跨列/点缀色。 */
    val tree: List<PrimitiveNode> = emptyList(),
    val visible: String = "",
    val span: Int = 1,
    val accent: String = "",
    /** web 网页卡：目标 URL 与 WebView 高度 dp。 */
    val url: String = "",
    val webHeight: Int = 220
)

/** 卡片类型 → 字符串标识（R2 起委托注册表 CardRegistry）。 */
fun typeOf(card: CardSpec2): String = CardRegistry.typeOf(card)

/** 卡片主脚本文件名（custom/scene 无主脚本返回空；R2 起委托注册表）。 */
fun scriptOf(card: CardSpec2): String = CardRegistry.scriptOf(card)

/** 形态推荐（方案 §六）：bool→开关、enum→档位、数值带区间→滑条、其余→动作。 */
fun recommendedType(params: List<ParamSpec>): String = when {
    params.any { it.type == "bool" } -> "toggle"
    params.any { it.type == "enum" && it.options.isNotEmpty() } -> "segmented"
    params.any { (it.type == "int" || it.type == "float") && it.min != null && it.max != null } -> "slider"
    else -> "action"
}

/** 由脚本 + 卡型生成草稿；type 传空串 = 按参数 schema 自动推荐。 */
fun draftFor(type: String, script: String, params: List<ParamSpec>, original: CardSpec2? = null): CardDraft {
    val resolvedType = original?.let { typeOf(it) } ?: type.ifBlank { recommendedType(params) }
    val boolP = params.firstOrNull { it.type == "bool" }
    val enumP = params.firstOrNull { it.type == "enum" && it.options.isNotEmpty() }
    val numP = params.firstOrNull { (it.type == "int" || it.type == "float") && it.min != null && it.max != null }
    val name = script.removeSuffix(".py")
    val base = CardDraft(
        original = original, type = resolvedType, script = script, params = params,
        label = name, icon = "", confirm = "",
        binding = boolP?.key ?: enumP?.key ?: numP?.key ?: "",
        stateKey = "", min = numP?.min?.toFloat() ?: 0f, max = numP?.max?.toFloat() ?: 100f,
        step = 1f, unit = "", options = enumP?.options ?: emptyList(),
        color = "primary", fixed = mutableMapOf(), sendState = false, steps = mutableListOf(),
        layout = "tile", subtitle = "", stateKeyRule = "",
        rules = mutableListOf(StateRule2(default = true, color = "idle")),
        badges = mutableListOf(), progressKey = "", progressMax = 100f, progressUnit = "",
        actions = mutableListOf(), tapScript = "", tapFixed = mutableMapOf()
    )
    return when (resolvedType) {
        // R3：默认图标用 PanelIcons 矢量键名（与卡片渲染同源），不再默认 emoji
        "toggle" -> base.copy(binding = boolP?.key ?: base.binding, icon = base.icon.ifBlank { "power" })
        "slider" -> base.copy(binding = numP?.key ?: base.binding, icon = base.icon.ifBlank { "sliders" })
        "segmented" -> base.copy(binding = enumP?.key ?: base.binding, options = enumP?.options ?: base.options, icon = base.icon.ifBlank { "tune" })
        "status" -> base.copy(icon = base.icon.ifBlank { "chart" })
        "output" -> base.copy(icon = base.icon.ifBlank { "grid" })
        "web" -> base.copy(icon = base.icon.ifBlank { "globe" })
        "composite" -> base.copy(
            icon = base.icon.ifBlank { "sparkle" },
            // R1：新组合卡给一个可运行的种子树（文本原语），避免空树被校验器拦死
            tree = if (base.tree.isEmpty()) listOf(TextNode(value = "你好，组合卡")) else base.tree
        )
        else -> base.copy(icon = base.icon.ifBlank { "bolt" })
    }
}

/** 从已有卡反向构建草稿（编辑模式）。 */
fun draftFrom(card: CardSpec2, script: String, params: List<ParamSpec>): CardDraft {
    val d = draftFor(typeOf(card), script, params, original = card).copy(device = card.device)
    return when (card) {
        is ToggleCard2 -> d.copy(
            label = card.label, icon = card.icon, script = card.script,
            binding = card.binding, stateKey = card.stateKey, fixed = card.fixed.toMutableMap()
        )
        is SliderCard2 -> d.copy(
            label = card.label, icon = card.icon, script = card.script,
            binding = card.binding, stateKey = card.stateKey,
            min = card.min, max = card.max, step = card.step, unit = card.unit,
            fixed = card.fixed.toMutableMap()
        )
        is SegmentedCard2 -> d.copy(
            label = card.label, icon = card.icon, script = card.script,
            binding = card.binding, stateKey = card.stateKey, options = card.options,
            fixed = card.fixed.toMutableMap()
        )
        is ActionCard2 -> d.copy(
            label = card.label, icon = card.icon, script = card.script,
            confirm = card.confirm, color = card.color, fixed = card.fixed.toMutableMap(),
            sendState = card.sendState
        )
        is SceneCard2 -> d.copy(label = card.label, icon = card.icon, confirm = card.confirm, steps = card.steps.toMutableList(), sceneMode = card.mode)
        is StatusCard2 -> d.copy(label = card.label, icon = card.icon, stateKey = card.stateKey, unit = card.unit, script = card.stateScript)
        is OutputCard2 -> d.copy(label = card.label, icon = card.icon)
        is WebCard2 -> d.copy(label = card.label, icon = card.icon, url = card.url, webHeight = card.height)
        is CompositeCard2 -> d.copy(
            label = card.label, icon = card.icon, tree = card.tree,
            visible = card.visible, span = card.span, accent = card.accent
        )
        is CustomCard2 -> d.copy(
            label = card.label, icon = card.icon, layout = card.layout, subtitle = card.subtitle,
            stateKeyRule = card.state?.key ?: "",
            rules = card.state?.rules?.toMutableList() ?: mutableListOf(StateRule2(default = true, color = "idle")),
            badges = card.badges.toMutableList(),
            progressKey = card.progress?.key ?: "",
            progressMax = card.progress?.max ?: 100f,
            progressUnit = card.progress?.unit ?: "",
            actions = card.actions.toMutableList(),
            tapScript = card.tap?.script ?: "",
            tapFixed = card.tap?.fixed?.toMutableMap() ?: mutableMapOf(),
            tapIcon = card.tap?.icon ?: "",
            tapLabel = card.tap?.label ?: "",
            confirm = card.confirm
        )
    }
}

/** 新卡 id 兜底生成（scene/custom/composite/action 此前恒空串 → 桌面小组件按 id 绑定永远轮不到它们）。 */
private fun CardDraft.genId(): String =
    original?.id?.takeIf { it.isNotBlank() }
        ?: "c" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)

/** 草稿 → 卡片（保存时调用）。 */
fun CardDraft.build(): CardSpec2 = when (type) {
    "toggle" -> ToggleCard2(
        id = original?.id ?: stateKey.ifBlank { binding }.ifBlank { genId() }, label = label, icon = icon, device = device,
        script = script, fixed = fixed, binding = binding, stateKey = stateKey
    )
    "slider" -> SliderCard2(
        id = original?.id ?: binding.ifBlank { genId() }, label = label, icon = icon, device = device,
        script = script, fixed = fixed, binding = binding,
        min = min, max = max, step = step, unit = unit, stateKey = stateKey
    )
    "segmented" -> SegmentedCard2(
        id = original?.id ?: binding.ifBlank { genId() }, label = label, icon = icon, device = device,
        script = script, fixed = fixed, binding = binding, options = options, stateKey = stateKey
    )
    "scene" -> SceneCard2(id = genId(), label = label, icon = icon, device = device, confirm = confirm, mode = sceneMode, steps = steps)
    "status" -> StatusCard2(id = original?.id ?: stateKey.ifBlank { genId() }, label = label, icon = icon, device = device, stateKey = stateKey, stateScript = script, unit = unit)
    "output" -> OutputCard2(id = original?.id ?: "output", label = label, icon = icon, device = device)
    "web" -> WebCard2(id = genId(), label = label, icon = icon, device = device, url = url.trim(), height = webHeight)
    "composite" -> CompositeCard2(
        id = genId(), label = label, icon = icon, device = device,
        tree = tree, visible = visible, span = span, accent = accent
    )
    "custom" -> CustomCard2(
        id = genId(), label = label, icon = icon, device = device, layout = layout, subtitle = subtitle,
        state = if (stateKeyRule.isBlank()) null else StateRuleSpec2(stateKeyRule, rules),
        badges = badges, progress = if (progressKey.isBlank()) null else ProgressSpec2(progressKey, progressMax, progressUnit),
        actions = actions,
        tap = if (tapScript.isBlank()) null else CustomAction2(icon = tapIcon, label = tapLabel, script = tapScript, fixed = tapFixed),
        confirm = confirm
    )
    else -> ActionCard2(
        id = genId(), label = label, icon = icon, device = device,
        script = script, fixed = fixed, confirm = confirm, color = color, sendState = sendState
    )
}

/** 参数摘要句（快捷指令范式；R2 起委托注册表 CardRegistry）。 */
fun summarize(draft: CardDraft): String = CardRegistry.summarize(draft)

/** 目标设备选择器：本机 + 已配对设备（DeviceDao 实时读取）。Surface 行式实现（不用禁用态 TextField，避免语义遮挡）。 */
@Composable
private fun DevicePicker(current: String, onPick: (String) -> Unit) {
    val context = LocalContext.current
    var devices by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            devices = try {
                EntryPointAccessors.fromApplication(context, com.pyassist.di.AppEntryPoint::class.java)
                    .deviceDao().getAll().map { it.name }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    var open by remember { mutableStateOf(false) }
    Box {
        androidx.compose.material3.Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("目标设备", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (current.isBlank()) "本机" else current,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(if (current.isBlank()) "✓ 本机" else "本机") },
                onClick = { onPick(""); open = false }
            )
            devices.forEach { d ->
                DropdownMenuItem(
                    text = { Text(if (current == d) "✓ $d" else d) },
                    onClick = { onPick(d); open = false }
                )
            }
        }
    }
}

/** 图标选择器：内置矢量图标网格（PanelIcons），选中项写入键名；手输框兼容旧 emoji。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconPicker(selected: String, onSelect: (String) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        PanelIcons.all.forEach { def ->
            val isSel = PanelIcons.resolve(selected) == def.res
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clickable { onSelect(def.key) }
                    .background(
                        if (isSel) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(8.dp)
                    )
            ) {
                PanelGlyph(
                    def.key, size = 20.dp,
                    tint = if (isSel) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 面板低代码编辑器（方案 §六）：选脚本 → 推荐形态 → 属性表单（实时预览+校验+试运行）。
 * initial=null 为新建（先进选脚本），非空为编辑（直接进配置表单）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PanelEditorSheet(
    scriptDir: String,
    stateValues: Map<String, String>,
    initial: CardSpec2?,
    onDismiss: () -> Unit,
    onSave: (CardSpec2) -> Unit
) {
    var phase by remember { mutableStateOf(if (initial == null) "PICK" else "CONFIG") }
    // 编辑模式直接以已有卡初始化草稿（remember 内完成，无组合期写入）；
    // 参数 schema 先空后异步补齐——库引用（@uuid）要查 Room，同步读会卡主线程
    var draft by remember {
        mutableStateOf(initial?.let { card -> draftFrom(card, scriptOf(card), emptyList()) })
    }
    val context = LocalContext.current
    val scriptRepo = remember {
        EntryPointAccessors.fromApplication(context, com.pyassist.di.AppEntryPoint::class.java).scriptRepository()
    }
    LaunchedEffect(initial) {
        val card = initial ?: return@LaunchedEffect
        val s = scriptOf(card)
        if (s.isBlank()) return@LaunchedEffect
        val params = withContext(Dispatchers.IO) {
            readParams(PanelScripts.resolve(scriptRepo, scriptDir, s).file)
        }
        draft = draft?.copy(params = params)
    }
    // 状态提升：ModalBottomSheet 内容组合在重组时可能整体重建，
    // 滚动/折叠/试运行状态放这里才能穿越重建不丢失
    val formScroll = rememberScrollState()
    var showMoreParams by remember { mutableStateOf(false) }
    var tryRunOutput by remember { mutableStateOf<List<String>>(emptyList()) }
    var tryRunStatus by remember { mutableStateOf("") }

    if (phase == "PICK") {
        ScriptPickerContent(
            scriptDir = scriptDir,
            onPick = { script, label, params ->
                draft = draftFor("", script, params).copy(label = label)
                phase = "CONFIG"
            },
            onPickScene = { picks ->
                if (picks.size >= 2) {
                    draft = draftFor("scene", picks.first().first, emptyList()).copy(
                        type = "scene", label = "场景",
                        steps = picks.map { SceneStep2(label = it.second, script = it.first) }.toMutableList()
                    )
                    phase = "CONFIG"
                }
            },
            onDismiss = onDismiss,
            onPickNoScript = { type ->
                draft = draftFor(type, "", emptyList()).copy(
                    label = when (type) {
                        "status" -> "状态"
                        "web" -> "网页"
                        else -> "输出"
                    }
                )
                phase = "CONFIG"
            },
            onPickTemplate = { card, scripts ->
                // R2 尾巴：配套脚本落盘到面板目录（已存在则不覆盖用户改动）；小文件直接写（与 JSON 编辑器同先例）
                scripts.forEach { (name, code) ->
                    val f = java.io.File(scriptDir, name)
                    if (!f.exists()) runCatching { f.writeText(code) }
                }
                draft = draftFrom(card, "", emptyList()).copy(original = null)
                phase = "CONFIG"
            }
        )
        return
    }

    val d = draft ?: return
    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        CardConfigContent(
            draft = d,
            scriptDir = scriptDir,
            stateValues = stateValues,
            formScroll = formScroll,
            showMoreParams = showMoreParams,
            onToggleMore = { showMoreParams = !showMoreParams },
            tryRunOutput = tryRunOutput,
            tryRunStatus = tryRunStatus,
            onTryRunOutput = { tryRunOutput = it },
            onTryRunStatus = { tryRunStatus = it },
            onUpdate = { draft = it },
            onSave = {
                // custom 卡保存前强制过校验（词表封闭）；失败必须告知原因（原来静默 return，用户点了没反应）
                val card = d.build()
                if (card is CustomCard2) {
                    val errs = CustomCardValidator.validate(
                        PanelStore.json.encodeToJsonElement(CardSpec2.serializer(), card).jsonObject,
                        card, scriptDir
                    )
                    if (errs.isNotEmpty()) {
                        android.widget.Toast.makeText(
                            context, "卡片未通过校验：\n" + errs.take(3).joinToString("\n"),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        return@CardConfigContent
                    }
                }
                // web 卡：URL 必填且仅 http/https（渲染层拒载其他 scheme，保存时提前拦截）
                if (card is WebCard2 && !card.url.startsWith("http://") && !card.url.startsWith("https://")) {
                    android.widget.Toast.makeText(
                        context, "网页地址必须以 http(s):// 开头",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@CardConfigContent
                }
                onSave(card)
            },
            onDismiss = onDismiss
        )
    }
}

/** 选脚本弹层：搜索 + 面板目录/脚本库分组 + 场景多选。库脚本选用后为 @uuid 引用（不复制副本）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScriptPickerContent(
    scriptDir: String,
    onPick: (String, String, List<ParamSpec>) -> Unit,
    onPickScene: (List<Pair<String, String>>) -> Unit,
    onDismiss: () -> Unit,
    onPickNoScript: (String) -> Unit = {},
    onPickTemplate: (CompositeCard2, List<Pair<String, String>>) -> Unit = { _, _ -> }
) {
    var showTemplates by remember { mutableStateOf(false) }
    var userTemplates by remember { mutableStateOf(emptyList<PanelUserTemplates.UserTemplate>()) }
    val pickerContext = LocalContext.current
    val clipboard = LocalClipboardManager.current
    if (showTemplates) {
        userTemplates = PanelUserTemplates.load(pickerContext)
        GlassDialog(
            onDismissRequest = { showTemplates = false },
            title = { Text("模板库（点选即用，再微调）") },
            text = {
                Column {
                    Text("内置", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    PanelTemplates.library().forEach { t ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                showTemplates = false
                                onPickTemplate(t.build().copy(label = t.name, icon = t.icon, span = t.span), t.scripts)
                            }.padding(vertical = 8.dp)
                        ) {
                            IconBadge(t.icon, size = 34.dp)
                            Spacer(Modifier.size(10.dp))
                            Text(t.name, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Text("我的（长按组合卡可存入）", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
                    if (userTemplates.isEmpty()) {
                        Text("还没有自存模板", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    userTemplates.forEach { t ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            IconBadge(t.icon, size = 30.dp)
                            Spacer(Modifier.size(8.dp))
                            Text(
                                t.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            // R3 卡片包 v1：复制（导出 JSON 到剪贴板）
                            Text("📋", modifier = Modifier
                                .clickable {
                                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(PanelUserTemplates.exportJson(t)))
                                    android.widget.Toast.makeText(pickerContext, "模板 JSON 已复制", android.widget.Toast.LENGTH_SHORT).show()
                                }.padding(horizontal = 4.dp))
                            Text("🗑", color = MaterialTheme.colorScheme.error, modifier = Modifier
                                .clickable {
                                    PanelUserTemplates.remove(pickerContext, t.name)
                                    userTemplates = PanelUserTemplates.load(pickerContext)
                                }.padding(horizontal = 4.dp))
                        }
                    }
                    TextButton(onClick = {
                        val imported = PanelUserTemplates.importJson(clipboard.getText()?.text ?: "")
                        if (imported != null) {
                            PanelUserTemplates.add(pickerContext, imported.name, imported.icon, imported.card)
                            userTemplates = PanelUserTemplates.load(pickerContext)
                            android.widget.Toast.makeText(pickerContext, "已导入：${imported.name}", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            android.widget.Toast.makeText(pickerContext, "剪贴板里没有有效的面板模板 JSON", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("📥 从剪贴板导入") }
                    Text(
                        "模板用语义化默认键名（如 battery/hist），交互动作需在编辑器绑定脚本后才会执行；@uuid 脚本引用不跨设备，导入后请重绑",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {}
        )
    }
    val context = LocalContext.current
    // 选中项 = (脚本引用, 显示名)；本地文件引用即文件名，库脚本引用为 @uuid
    val selected = remember { mutableStateListOf<Pair<String, String>>() }
    var query by remember { mutableStateOf("") }
    var localFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var libraryScripts by remember { mutableStateOf<List<ScriptEntity>>(emptyList()) }
    var multiScene by remember { mutableStateOf(false) }
    val repo = remember {
        EntryPointAccessors.fromApplication(context, com.pyassist.di.AppEntryPoint::class.java).scriptRepository()
    }

    // 数据源：面板目录已有脚本 + 脚本库（Room）
    LaunchedEffect(scriptDir) {
        withContext(Dispatchers.IO) {
            localFiles = File(scriptDir).listFiles()
                ?.filter { it.isFile && it.extension == "py" }?.map { it.name }?.sorted() ?: emptyList()
            try {
                libraryScripts = repo.observeAll().first()
            } catch (_: Exception) {
            }
        }
    }

    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text("选择脚本", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            // R2：模板库入口置顶——免脚本起步的低门槛路径最显眼
            Button(
                onClick = { showTemplates = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("从模板库添加（免脚本，点选即用）", fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("搜索脚本") }, singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                Text("场景模式（多选生成场景卡）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(checked = multiScene, onCheckedChange = { multiScene = it; selected.clear() })
            }
        }
        LazyColumn(Modifier.padding(horizontal = 16.dp).height(400.dp)) {
            val q = query.trim()
            val locals = localFiles.filter { q.isBlank() || it.contains(q, true) }
            if (locals.isNotEmpty()) {
                item {
                    Text("本面板目录", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 6.dp))
                }
                items(locals) { f ->
                    PickerRow(name = f.removeSuffix(".py"), subtitle = f,
                        checked = selected.any { it.first == f }, showCheck = multiScene,
                        onClick = {
                            if (multiScene) {
                                val entry = f to f.removeSuffix(".py")
                                if (selected.any { it.first == f }) selected.removeAll { it.first == f }
                                else selected.add(entry)
                            } else onPick(f, f.removeSuffix(".py"), readParams(File(scriptDir, f)))
                        })
                }
            }
            val libs = libraryScripts.filter { q.isBlank() || it.name.contains(q, true) }
            if (libs.isNotEmpty()) {
                item {
                    Text("脚本库（引用，随库更新）", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 6.dp))
                }
                items(libs, key = { "lib_${it.id}" }) { s ->
                    // 库脚本以 @uuid 引用进面板（不复制副本）：编辑/版本/计数都走脚本体系
                    val ref = "${PanelScripts.REF_PREFIX}${s.uuid}"
                    PickerRow(name = s.name, subtitle = if (s.folder.isBlank()) "脚本库" else "脚本库/${s.folder}",
                        checked = selected.any { it.first == ref }, showCheck = multiScene,
                        onClick = {
                            if (multiScene) {
                                if (selected.any { it.first == ref }) selected.removeAll { it.first == ref }
                                else selected.add(ref to s.name)
                            } else onPick(ref, s.name, readParams(repo.fileOf(s)))
                        })
                }
            }
        }
        // R0：免脚本卡入口——状态卡（只读展示）/输出卡（日志）/网页卡（内嵌 URL），此前无 UI 创建途径
        Row(Modifier.padding(horizontal = 16.dp)) {
            TextButton(onClick = { onPickNoScript("status") }, modifier = Modifier.weight(1f)) { Text("📊 状态卡") }
            TextButton(onClick = { onPickNoScript("output") }, modifier = Modifier.weight(1f)) { Text("📜 输出卡") }
            TextButton(onClick = { onPickNoScript("web") }, modifier = Modifier.weight(1f)) { Text("🌐 网页卡") }
        }
        Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
            Button(
                onClick = { onPickScene(selected.toList()) },
                enabled = multiScene && selected.size >= 2,
                modifier = Modifier.weight(1f)
            ) { Text("生成场景卡(${selected.size})") }
        }
    }
}

@Composable
private fun PickerRow(name: String, subtitle: String, checked: Boolean, showCheck: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showCheck) Checkbox(checked = checked, onCheckedChange = { onClick() })
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 读脚本参数 schema（小文件，主线程直读可接受）。 */
private fun readParams(file: File): List<ParamSpec> = try {
    ScriptParamExtractor.extract(file.readText())
} catch (_: Exception) {
    emptyList()
}

/** 卡片配置表单：通用字段 + 类型专属字段 + 摘要/预览/试运行。 */
@Composable
private fun CardConfigContent(
    draft: CardDraft,
    scriptDir: String,
    stateValues: Map<String, String>,
    formScroll: androidx.compose.foundation.ScrollState,
    showMoreParams: Boolean,
    onToggleMore: () -> Unit,
    tryRunOutput: List<String>,
    tryRunStatus: String,
    onTryRunOutput: (List<String>) -> Unit,
    onTryRunStatus: (String) -> Unit,
    onUpdate: (CardDraft) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scriptRepo = remember {
        EntryPointAccessors.fromApplication(context, com.pyassist.di.AppEntryPoint::class.java).scriptRepository()
    }

    // 库脚本名集合（校验器与 PanelScripts.resolve 的库名兜底对齐：命中库名的裸引用不再误报「脚本不存在」）
    val libNames by produceState(initialValue = emptySet<String>()) {
        value = withContext(Dispatchers.IO) {
            runCatching { scriptRepo.observeAll().first().map { it.name }.toSet() }.getOrDefault(emptySet())
        }
    }

    // custom/composite 卡实时校验（R1：组合卡走 CompositeCardValidator）
    // 硬错误阻断保存；软警告（脚本存在性等输入中间态）仅提示不阻断
    val customCheck = remember(draft, libNames) {
        when (draft.type) {
            "custom" -> {
                val card = draft.build() as CustomCard2
                CustomCardValidator.check(
                    PanelStore.json.encodeToJsonElement(CardSpec2.serializer(), card).jsonObject, card, scriptDir, libNames
                )
            }
            "composite" -> (draft.build() as CompositeCard2).let { CompositeCardValidator.check(it, scriptDir, libNames) }
            else -> CardCheck(emptyList(), emptyList())
        }
    }
    val customErrors = customCheck.errors

    Column(
        Modifier
            .fillMaxHeight(0.92f)
            .verticalScroll(formScroll)
            .padding(horizontal = 16.dp)
    ) {
        // 卡型切换（仅新建；推荐形态已预选）
        if (draft.original == null) {
            val types = listOf("toggle" to "开关", "slider" to "滑条", "segmented" to "档位", "action" to "动作")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                types.forEachIndexed { i, (t, lbl) ->
                    SegmentedButton(
                        selected = draft.type == t,
                        onClick = { onUpdate(draftFor(t, draft.script, draft.params).copy(label = draft.label)) },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = types.size)
                    ) { Text(lbl, fontSize = 12.sp) }
                }
            }
            // 自定义卡入口（词表拼装，实时校验）
            TextButton(onClick = { onUpdate(draftFor("custom", draft.script, draft.params).copy(label = draft.label)) }) {
                Text(if (draft.type == "custom") "✓ 自定义卡" else "改为自定义卡（组件库没有的形态）")
            }
            // R0：status/output 创建入口（此前只能 JSON/AI 生成）
            Row {
                TextButton(onClick = { onUpdate(draftFor("status", draft.script, draft.params).copy(label = draft.label.ifBlank { "状态" })) }) {
                    Text(if (draft.type == "status") "✓ 状态卡" else "改为状态卡（只读）")
                }
                TextButton(onClick = { onUpdate(draftFor("output", "", draft.params).copy(label = draft.label.ifBlank { "输出" })) }) {
                    Text(if (draft.type == "output") "✓ 输出卡" else "改为输出卡（日志）")
                }
                TextButton(onClick = { onUpdate(draftFor("web", "", draft.params).copy(label = draft.label.ifBlank { "网页" })) }) {
                    Text(if (draft.type == "web") "✓ 网页卡" else "改为网页卡（内嵌 URL）")
                }
            }
            // R1：组合卡入口（原语树——图表/显隐/输入控件/表达式都在这里）
            TextButton(onClick = { onUpdate(draftFor("composite", draft.script, draft.params).copy(label = draft.label)) }) {
                Text(if (draft.type == "composite") "✓ 组合卡" else "改为组合卡（原语树，4.0）")
            }
            Spacer(Modifier.height(8.dp))
        }

        OutlinedTextField(value = draft.label, onValueChange = { onUpdate(draft.copy(label = it)) },
            label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        // 图标：矢量图标网格点选 + 手输（兼容旧 emoji）
        IconPicker(draft.icon) { onUpdate(draft.copy(icon = it)) }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = draft.icon, onValueChange = { onUpdate(draft.copy(icon = it.take(24))) },
            label = { Text("图标键名（可手输，兼容旧 emoji）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))

        // 跨端执行（面板 3.0）：目标设备（本机/配对设备）；远程时脚本名=对端暴露别名
        DevicePicker(draft.device) { onUpdate(draft.copy(device = it)) }
        if (draft.device.isNotBlank()) {
            Text(
                "远程执行：脚本名需为对端「对外暴露」的别名；对端脚本输出末行写 {\"panel\":{...}} 可回流状态",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
            )
        }
        Spacer(Modifier.height(6.dp))

        when (draft.type) {
            "toggle" -> {
                BindingField(draft, onUpdate, "开关值写入的参数名（bool）")
                StateKeyField(draft, onUpdate)
            }
            "slider" -> {
                BindingField(draft, onUpdate, "滑条值写入的参数名")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumField("最小", draft.min, { v -> onUpdate(draft.copy(min = v)) }, Modifier.weight(1f))
                    NumField("最大", draft.max, { v -> onUpdate(draft.copy(max = v)) }, Modifier.weight(1f))
                    OutlinedTextField(value = draft.unit, onValueChange = { onUpdate(draft.copy(unit = it)) },
                        label = { Text("单位") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                StateKeyField(draft, onUpdate)
            }
            "segmented" -> {
                BindingField(draft, onUpdate, "档位值写入的参数名（enum）")
                OutlinedTextField(
                    value = draft.options.joinToString(","), onValueChange = { s ->
                        onUpdate(draft.copy(options = s.split(",", "，").map { it.trim() }.filter { it.isNotBlank() }))
                    },
                    label = { Text("档位选项（逗号分隔）") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                StateKeyField(draft, onUpdate)
            }
            "action" -> {
                ColorTokenField(draft, onUpdate)
                ConfirmField(draft, onUpdate)
                if (draft.params.isNotEmpty()) {
                    Text("固定参数", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp))
                    FixedParamsForm(draft, onUpdate, showMoreParams, onToggleMore)
                }
            }
            "scene" -> {
                ConfirmField(draft, onUpdate)
                Spacer(Modifier.height(6.dp))
                Text("执行方式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("serial" to "串行（依次）", "parallel" to "并行（同时）").forEachIndexed { i, (m, lbl) ->
                        SegmentedButton(
                            selected = draft.sceneMode == m,
                            onClick = { onUpdate(draft.copy(sceneMode = m)) },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = 2)
                        ) { Text(lbl, fontSize = 12.sp) }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("步骤", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                draft.steps.forEachIndexed { i, s ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}. ${s.label.ifBlank { s.script }}",
                                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Text("中止", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Switch(checked = s.abortOnFail, onCheckedChange = { on ->
                                onUpdate(draft.copy(steps = draft.steps.toMutableList().apply { set(i, s.copy(abortOnFail = on)) }))
                            }, modifier = Modifier.padding(start = 4.dp))
                            Text("删除", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clickable { onUpdate(draft.copy(steps = draft.steps.toMutableList().apply { removeAt(i) })) }
                                    .padding(horizontal = 6.dp))
                        }
                        OutlinedTextField(
                            value = s.cond,
                            onValueChange = { c ->
                                onUpdate(draft.copy(steps = draft.steps.toMutableList().apply { set(i, s.copy(cond = c)) }))
                            },
                            label = { Text("执行条件（可空；如 \$mode == 'home'）") },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
                        )
                    }
                }
                Text(
                    "条件语法同组合卡 visible；并行模式下条件仍按步判定。中止=该步失败时停止后续步骤。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            "status" -> {
                // R0：状态卡表单（只读展示 + 可选查询脚本）
                StateKeyField(draft, onUpdate)
                OutlinedTextField(value = draft.script, onValueChange = { onUpdate(draft.copy(script = it)) },
                    label = { Text("查询脚本（可选，点刷新时执行）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = draft.unit, onValueChange = { onUpdate(draft.copy(unit = it)) },
                    label = { Text("单位") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            "output" -> {
                Text(
                    "输出卡：展示脚本里 pyassist.panel.log() 追加的日志，全面板共享一份，无需其他配置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            "web" -> {
                // 网页卡表单：URL（http/https 保存时强校验）+ WebView 高度
                OutlinedTextField(value = draft.url, onValueChange = { onUpdate(draft.copy(url = it)) },
                    label = { Text("网页地址（http/https）") }, singleLine = true,
                    placeholder = { Text("http://homeassistant.local:8123") },
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                NumField("高度 dp", draft.webHeight.toFloat(), { v -> onUpdate(draft.copy(webHeight = v.toInt().coerceIn(80, 800))) }, Modifier.fillMaxWidth())
            }
            "composite" -> CompositeCardForm(draft, onUpdate, customErrors, customCheck.warnings, scriptDir)
            "custom" -> CustomCardForm(draft, onUpdate, customErrors, customCheck.warnings)
        }

        Spacer(Modifier.height(8.dp))
        Text(summarize(draft), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 4.dp))

        // 实时预览（渲染卡片真身）
        Text("预览", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth()) {
            val previewCard = draft.build()
            val act = CardActions(run = { _, _, _, _ -> }, setState = { _, _ -> }, hint = {})
            // R2：预览与面板页同一渲染入口（注册表），改卡片样式只改一处
            CardRegistry.Render(
                previewCard,
                CardRenderEnv(
                    state = stateValues, act = act,
                    logLines = tryRunOutput, customErrors = customErrors
                )
            )
        }

        // 试运行：真实执行 + 输出回显（方案 §六「保存并试运行」）
        if (draft.type != "custom" && draft.type != "scene" && draft.script.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                onTryRunStatus("运行中…")
                onTryRunOutput(emptyList())
                scope.launch(Dispatchers.IO) {
                    try {
                        // 库引用（@uuid）解析为库脚本文件；本地文件名走面板目录
                        val resolved = PanelScripts.resolve(scriptRepo, scriptDir, draft.script)
                        if (!resolved.file.exists()) {
                            onTryRunStatus("脚本不存在")
                            return@launch
                        }
                        val ep = EntryPointAccessors.fromApplication(context, com.pyassist.di.AppEntryPoint::class.java)
                        val bus = ep.executionBus()
                        // B7：试运行注入面板上下文——panel.set/log 不再 no-op，用户能真实验证回写逻辑；
                        // 但写影子目录 panel_state_tryrun（非真面板状态仓），试运行的值不会翻卡面/留残
                        val panelCtx = mapOf(
                            "trigger" to "panel",
                            "__panel_id" to java.io.File(scriptDir).name,
                            "__panel_state_dir" to java.io.File(context.filesDir, "panel_state_tryrun").absolutePath
                        )
                        val logId = bus.startExecutionWithPath(
                            scriptId = resolved.entityId, customScriptPath = resolved.file.absolutePath,
                            displayName = draft.label.ifBlank {
                                resolved.entityName.ifBlank { draft.script }
                            }, triggerType = "panel",
                            extras = draft.fixed + panelCtx
                        )
                        val lines = mutableListOf<String>()
                        val status = withTimeoutOrNull(20_000) {
                            kotlinx.coroutines.coroutineScope {
                                val outJob = launch {
                                    bus.outputEvents.collect {
                                        if (it.logId == logId) {
                                            lines.add("${it.tag}: ${it.text}".trimEnd())
                                            onTryRunOutput(lines.toList())
                                        }
                                    }
                                }
                                val st = bus.statusEvents.first { it.logId == logId }
                                outJob.cancel()
                                st.status
                            }
                        } ?: "超时（脚本仍在运行，去日志页看完整输出）"
                        onTryRunStatus(status)
                    } catch (e: Exception) {
                        onTryRunStatus("执行失败: ${e.message}")
                    }
                }
            }) { Text("▶ 试运行（当前表单值）") }
            if (tryRunStatus.isNotBlank()) {
                Text("状态: $tryRunStatus", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
            }
            if (tryRunOutput.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    tryRunOutput.takeLast(30).forEach {
                        Text(it, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(Modifier.padding(bottom = 24.dp)) {
            TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
            Button(
                onClick = onSave,
                enabled = draft.label.isNotBlank() && ((draft.type != "custom" && draft.type != "composite") || customErrors.isEmpty()),
                modifier = Modifier.weight(1f)
            ) { Text("保存卡片") }
        }
    }
}

/** 绑定参数名输入（带 schema 候选提示）。 */
@Composable
private fun BindingField(draft: CardDraft, onUpdate: (CardDraft) -> Unit, hint: String) {
    val candidates = draft.params.map { "${it.key}(${it.type})" }.joinToString(" ")
    OutlinedTextField(
        value = draft.binding, onValueChange = { onUpdate(draft.copy(binding = it)) },
        label = { Text(hint) }, supportingText = if (candidates.isBlank()) null else ({ Text("候选: $candidates") }),
        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    )
}

@Composable
private fun StateKeyField(draft: CardDraft, onUpdate: (CardDraft) -> Unit) {
    OutlinedTextField(
        value = draft.stateKey, onValueChange = { onUpdate(draft.copy(stateKey = it)) },
        label = { Text("状态键（脚本 panel.set 回流，空=用绑定参数名）") },
        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    )
}

@Composable
private fun ConfirmField(draft: CardDraft, onUpdate: (CardDraft) -> Unit) {
    OutlinedTextField(
        value = draft.confirm, onValueChange = { onUpdate(draft.copy(confirm = it)) },
        label = { Text("执行确认文案（空=不确认）") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    )
}

@Composable
private fun ColorTokenField(draft: CardDraft, onUpdate: (CardDraft) -> Unit) {
    Text("颜色", style = MaterialTheme.typography.labelMedium)
    val tokens = listOf("primary", "secondary", "tertiary", "error")
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        tokens.forEachIndexed { i, c ->
            SegmentedButton(
                selected = draft.color == c, onClick = { onUpdate(draft.copy(color = c)) },
                shape = SegmentedButtonDefaults.itemShape(index = i, count = tokens.size)
            ) { Text(c, fontSize = 11.sp) }
        }
    }
}

@Composable
private fun NumField(label: String, value: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    // 保留输入中间态（"1."、""、"-" 不被立即钳成 0）；能解析才上抛，外部值变化时同步
    var text by remember { mutableStateOf(if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()) }
    LaunchedEffect(value) {
        val rendered = if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()
        if (text.toFloatOrNull() != value) text = rendered
    }
    OutlinedTextField(
        value = text,
        onValueChange = { t -> text = t; t.toFloatOrNull()?.let(onChange) },
        label = { Text(label) }, singleLine = true, modifier = modifier
    )
}

/** 固定参数表单：必填行内，可选折叠（方案 §六）。 */
@Composable
private fun FixedParamsForm(
    draft: CardDraft,
    onUpdate: (CardDraft) -> Unit,
    showMore: Boolean,
    onToggleMore: () -> Unit
) {
    val required = draft.params.filter { it.required }
    val optional = draft.params.filter { !it.required }
    (required + if (showMore) optional else emptyList()).forEach { p ->
        val cur = draft.fixed[p.key] ?: p.default ?: ""
        when (p.type) {
            "bool" -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(p.label, modifier = Modifier.weight(1f))
                Switch(checked = cur == "true", onCheckedChange = {
                    onUpdate(draft.copy(fixed = draft.fixed.toMutableMap().apply { put(p.key, it.toString()) }))
                })
            }
            "enum" -> SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                p.options.forEachIndexed { i, opt ->
                    SegmentedButton(
                        selected = cur == opt,
                        onClick = { onUpdate(draft.copy(fixed = draft.fixed.toMutableMap().apply { put(p.key, opt) })) },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = p.options.size)
                    ) { Text(opt, fontSize = 11.sp, maxLines = 1) }
                }
            }
            else -> OutlinedTextField(
                value = cur,
                onValueChange = { onUpdate(draft.copy(fixed = draft.fixed.toMutableMap().apply { put(p.key, it) })) },
                label = { Text("${p.label}${if (p.required) " *" else ""}") },
                placeholder = { if (p.placeholder.isNotBlank()) Text(p.placeholder) },
                singleLine = !p.multiline, minLines = if (p.multiline) 2 else 1,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
            )
        }
    }
    if (optional.isNotEmpty()) {
        TextButton(onClick = onToggleMore) {
            Text(if (showMore) "收起可选参数" else "更多参数（${optional.size} 项可选）")
        }
    }
}

/** Custom 卡词表表单（方案 §三 全字段；实时校验结果由外层传入展示）。 */
@Composable
private fun CustomCardForm(draft: CardDraft, onUpdate: (CardDraft) -> Unit, errors: List<String>, warnings: List<String>) {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    Text("自定义卡配置", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val layouts = listOf("tile" to "磁贴", "wide" to "通栏")
        layouts.forEachIndexed { i, (v, lbl) ->
            SegmentedButton(
                selected = draft.layout == v, onClick = { onUpdate(draft.copy(layout = v)) },
                shape = SegmentedButtonDefaults.itemShape(index = i, count = layouts.size)
            ) { Text(lbl, fontSize = 12.sp) }
        }
    }
    OutlinedTextField(value = draft.subtitle, onValueChange = { onUpdate(draft.copy(subtitle = it)) },
        label = { Text("副标题（\$状态键 引用，字面 \$ 写 \$\$）") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
    OutlinedTextField(value = draft.stateKeyRule, onValueChange = { onUpdate(draft.copy(stateKeyRule = it)) },
        label = { Text("状态规则键（可选，驱动图标/颜色）") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
    if (draft.stateKeyRule.isNotBlank()) {
        draft.rules.forEachIndexed { i, r ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                OutlinedTextField(value = r.eq, onValueChange = { v ->
                    onUpdate(draft.copy(rules = draft.rules.toMutableList().also { it[i] = r.copy(eq = v) }))
                }, label = { Text(if (r.default) "默认" else "值=") }, singleLine = true, modifier = Modifier.weight(1.2f))
                Spacer(Modifier.size(4.dp))
                OutlinedTextField(value = r.icon, onValueChange = { v ->
                    onUpdate(draft.copy(rules = draft.rules.toMutableList().also { it[i] = r.copy(icon = v) }))
                }, label = { Text("图标") }, singleLine = true, modifier = Modifier.weight(0.8f))
                Spacer(Modifier.size(4.dp))
                OutlinedTextField(value = r.color, onValueChange = { v ->
                    onUpdate(draft.copy(rules = draft.rules.toMutableList().also { it[i] = r.copy(color = v) }))
                }, label = { Text("色") }, singleLine = true, modifier = Modifier.weight(0.9f))
                TextButton(onClick = {
                    onUpdate(draft.copy(rules = draft.rules.toMutableList().also { it.removeAt(i) }))
                }) { Text("×") }
            }
        }
        TextButton(onClick = {
            onUpdate(draft.copy(rules = draft.rules.toMutableList().apply { add(StateRule2()) }))
        }) { Text("+ 规则（≤8）") }
    }
    Text("徽标（≤2，支持 \$引用）", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
    draft.badges.forEachIndexed { i, b ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = b.text, onValueChange = { v ->
                onUpdate(draft.copy(badges = draft.badges.toMutableList().also { it[i] = b.copy(text = v) }))
            }, label = { Text("文本") }, singleLine = true, modifier = Modifier.weight(1.6f))
            Spacer(Modifier.size(4.dp))
            OutlinedTextField(value = b.color, onValueChange = { v ->
                onUpdate(draft.copy(badges = draft.badges.toMutableList().also { it[i] = b.copy(color = v) }))
            }, label = { Text("色") }, singleLine = true, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                onUpdate(draft.copy(badges = draft.badges.toMutableList().also { it.removeAt(i) }))
            }) { Text("×") }
        }
    }
    if (draft.badges.size < 2) {
        TextButton(onClick = {
            onUpdate(draft.copy(badges = draft.badges.toMutableList().apply { add(BadgeSpec2()) }))
        }) { Text("+ 徽标") }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value = draft.progressKey, onValueChange = { onUpdate(draft.copy(progressKey = it)) },
            label = { Text("进度键（空=无进度条）") }, singleLine = true, modifier = Modifier.weight(1.4f))
        Spacer(Modifier.size(4.dp))
        NumField("上限", draft.progressMax, { v -> onUpdate(draft.copy(progressMax = v)) }, Modifier.weight(1f))
    }
    Text("动作（≤4）", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
    draft.actions.forEachIndexed { i, a ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = a.label, onValueChange = { v ->
                onUpdate(draft.copy(actions = draft.actions.toMutableList().also { it[i] = a.copy(label = v) }))
            }, label = { Text("动作${i + 1} 文字") }, singleLine = true, modifier = Modifier.weight(1.2f))
            Spacer(Modifier.size(4.dp))
            OutlinedTextField(value = a.script, onValueChange = { v ->
                onUpdate(draft.copy(actions = draft.actions.toMutableList().also { it[i] = a.copy(script = v) }))
            }, label = { Text("脚本") }, singleLine = true, modifier = Modifier.weight(1.3f))
            TextButton(onClick = {
                onUpdate(draft.copy(actions = draft.actions.toMutableList().also { it.removeAt(i) }))
            }) { Text("×") }
        }
    }
    if (draft.actions.size < 4) {
        TextButton(onClick = {
            onUpdate(draft.copy(actions = draft.actions.toMutableList()
                .apply { add(CustomAction2(label = "动作", script = draft.script)) }))
        }) { Text("+ 动作") }
    }
    OutlinedTextField(value = draft.tapScript, onValueChange = { onUpdate(draft.copy(tapScript = it)) },
        label = { Text("整卡点按脚本（可选）") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
    ConfirmField(draft, onUpdate)
    if (errors.isNotEmpty()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            errors.forEach { Text("• $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
    }
    if (warnings.isNotEmpty()) {
        // 软警告（脚本存在性等）：不阻断保存，普通色提示
        Column(Modifier.padding(vertical = 2.dp)) {
            warnings.forEach { Text("⚠ $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/**
 * R1/R2 组合卡表单：显隐表达式 / 跨列 / 点缀色 + **原语树可视化编辑**（R2：列表式增删移 +
 * schema 驱动的字段表单，容器可展开编辑子层），原语树 JSON 保留为「高级」折叠项。
 */
@Composable
private fun CompositeCardForm(
    draft: CardDraft,
    onUpdate: (CardDraft) -> Unit,
    errors: List<String>,
    warnings: List<String>,
    scriptDir: String
) {
    Text("组合卡配置（原语树）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(4.dp))

    OutlinedTextField(
        value = draft.visible,
        onValueChange = { onUpdate(draft.copy(visible = it)) },
        label = { Text("显隐表达式（空 = 恒显）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        supportingText = { Text("例：\$power == 'true' && \$temp > 20；\$键 引用面板状态") }
    )
    Spacer(Modifier.height(6.dp))
    Text("网格跨列", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        (1..3).forEach { i ->
            SegmentedButton(
                selected = draft.span == i,
                onClick = { onUpdate(draft.copy(span = i)) },
                shape = SegmentedButtonDefaults.itemShape(index = i - 1, count = 3)
            ) { Text("$i", fontSize = 12.sp) }
        }
    }
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = draft.accent,
        onValueChange = { onUpdate(draft.copy(accent = it.trim())) },
        label = { Text("点缀色 token（空=不强调；active/primary/tertiary/error…）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))

    // ─── R2：原语树可视化编辑 ───
    Text("原语树", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    TreeNodesEditor(
        nodes = draft.tree,
        scriptDir = scriptDir,
        depth = 1,
        onChange = { onUpdate(draft.copy(tree = it)) }
    )

    // ─── 高级：原语树 JSON（折叠） ───
    var showJson by remember { mutableStateOf(false) }
    TextButton(onClick = { showJson = !showJson }) {
        Text(if (showJson) "收起高级 JSON 编辑" else "高级：原语树 JSON 编辑")
    }
    if (showJson) {
        var treeText by remember(draft.type, draft.original) {
            mutableStateOf(
                runCatching {
                    PanelStore.json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(PrimitiveNode.serializer()), draft.tree
                    )
                }.getOrDefault("[]")
            )
        }
        // 可视化编辑 → JSON 文本框同步（仅当变更不是来自 JSON 框自己时，防打字被回刷）
        var lastTreeFromJson by remember { mutableStateOf<List<PrimitiveNode>?>(null) }
        androidx.compose.runtime.LaunchedEffect(draft.tree) {
            if (draft.tree != lastTreeFromJson) {
                treeText = runCatching {
                    PanelStore.json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(PrimitiveNode.serializer()), draft.tree
                    )
                }.getOrDefault(treeText)
            }
        }
        var treeErr by remember { mutableStateOf<String?>(null) }
        OutlinedTextField(
            value = treeText,
            onValueChange = { t ->
                treeText = t
                val parsed = runCatching {
                    PanelStore.json.decodeFromString(
                        kotlinx.serialization.builtins.ListSerializer(PrimitiveNode.serializer()), t
                    )
                }.getOrNull()
                if (parsed == null) {
                    treeErr = "原语树 JSON 不合法（type/字段名对照帮助）"
                } else {
                    treeErr = null
                    lastTreeFromJson = parsed
                    if (parsed != draft.tree) onUpdate(draft.copy(tree = parsed))
                }
            },
            label = { Text("原语树 JSON") },
            modifier = Modifier.fillMaxWidth().height(200.dp),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        treeErr?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
    }
    if (errors.isNotEmpty()) {
        Text(
            errors.joinToString("\n") { "⚠ $it" },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    if (warnings.isNotEmpty()) {
        // 软警告（脚本存在性等）：不阻断保存，普通色提示
        Text(
            warnings.joinToString("\n") { "⚠ $it" },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    Spacer(Modifier.height(4.dp))
    Text(
        "可用原语：row/column/box（嵌套容器）、spacer、text（value 支持 \$key 引用）、badge、icon、" +
            "progress、gauge（仪表）、sparkline（值=逗号分隔数字，支持 key2 对比序列/threshold 阈值/labels 标注最值）、image（src 支持 \$key，可绑点按脚本）、divider、" +
            "kv（键值对清单，键名即行标签）、list（JSON 数组历史列表，配合 data_append）、" +
            "toggle/slider/segmented/select/textfield/stepper（binding+script）、button、actionrow、link（URL 或跳面板）。节点 ≤40、嵌套 ≤3 层。",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// ─── R2 原语树可视化编辑 ───

/** 原语中文名（R2 用户反馈：树编辑器/选择器全中文显示）。 */
private val PRIM_LABELS: Map<String, String> = mapOf(
    "text" to "文本", "badge" to "徽标", "icon" to "图标", "progress" to "进度条",
    "sparkline" to "趋势图", "kv" to "键值对", "list" to "历史列表", "divider" to "分隔线", "spacer" to "空隙",
    "toggle" to "开关", "slider" to "滑条", "segmented" to "档位", "select" to "下拉选择",
    "button" to "按钮", "actionrow" to "动作排", "gauge" to "仪表盘",
    "image" to "图片", "textfield" to "文本输入", "stepper" to "步进器", "link" to "链接",
    "row" to "横排", "column" to "竖排", "box" to "色块容器"
)

private fun primLabel(type: String): String = PRIM_LABELS[type] ?: type

/** 原语字段规格：驱动 schema 表单自动生成（新增原语只需在此表登记字段）。 */
private data class PrimFieldSpec(val key: String, val label: String, val kind: String, val options: List<String> = emptyList()) {
    companion object {
        const val STR = "str"
        const val INT = "int"
        const val FLOAT = "float"
        const val BOOL = "bool"
        const val TOKEN = "token"
        const val KEY = "key"      // 状态键引用（提示 $ 语义）
        const val LIST = "list"    // 字符串列表（逗号分隔编辑）
    }
}

/** 原语 → 字段规格表（type 判别；容器/无字段原语不登记）。 */
private val PRIM_FIELDS: Map<String, List<PrimFieldSpec>> = mapOf(
    "text" to listOf(
        PrimFieldSpec("value", "文本（支持 \$状态键）", PrimFieldSpec.STR),
        PrimFieldSpec("size", "字号", PrimFieldSpec.TOKEN, listOf("label", "body", "title")),
        PrimFieldSpec("bold", "加粗", PrimFieldSpec.BOOL),
        PrimFieldSpec("color", "颜色 token", PrimFieldSpec.TOKEN),
        PrimFieldSpec("maxLines", "最大行数", PrimFieldSpec.INT)
    ),
    "badge" to listOf(PrimFieldSpec("text", "文本（支持 \$键）", PrimFieldSpec.STR), PrimFieldSpec("color", "颜色 token", PrimFieldSpec.TOKEN)),
    "icon" to listOf(PrimFieldSpec("name", "图标键", PrimFieldSpec.STR), PrimFieldSpec("size", "尺寸", PrimFieldSpec.INT), PrimFieldSpec("color", "颜色 token", PrimFieldSpec.TOKEN)),
    "progress" to listOf(PrimFieldSpec("key", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("max", "最大值", PrimFieldSpec.FLOAT), PrimFieldSpec("unit", "单位", PrimFieldSpec.STR)),
    "sparkline" to listOf(
        PrimFieldSpec("key", "状态键（逗号分隔数字）", PrimFieldSpec.KEY), PrimFieldSpec("height", "高度", PrimFieldSpec.INT),
        PrimFieldSpec("color", "颜色 token", PrimFieldSpec.TOKEN),
        PrimFieldSpec("key2", "对比序列状态键（可空）", PrimFieldSpec.KEY),
        PrimFieldSpec("threshold", "阈值（0=不画）", PrimFieldSpec.FLOAT),
        PrimFieldSpec("labels", "标注最值", PrimFieldSpec.BOOL)
    ),
    "kv" to listOf(PrimFieldSpec("keys", "状态键", PrimFieldSpec.LIST)),
    "list" to listOf(
        PrimFieldSpec("key", "状态键（JSON 数组）", PrimFieldSpec.KEY),
        PrimFieldSpec("max", "最多条数", PrimFieldSpec.INT),
        PrimFieldSpec("empty", "空列表文案", PrimFieldSpec.STR)
    ),
    "spacer" to listOf(PrimFieldSpec("height", "高度", PrimFieldSpec.INT)),
    "toggle" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("binding", "绑定参数名", PrimFieldSpec.STR),
        PrimFieldSpec("stateKey", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("script", "脚本（可空=纯状态）", PrimFieldSpec.STR)
    ),
    "slider" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("binding", "绑定参数名", PrimFieldSpec.STR),
        PrimFieldSpec("stateKey", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("script", "脚本（可空）", PrimFieldSpec.STR),
        PrimFieldSpec("min", "最小", PrimFieldSpec.FLOAT), PrimFieldSpec("max", "最大", PrimFieldSpec.FLOAT),
        PrimFieldSpec("step", "步长", PrimFieldSpec.FLOAT), PrimFieldSpec("unit", "单位", PrimFieldSpec.STR)
    ),
    "segmented" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("binding", "绑定参数名", PrimFieldSpec.STR),
        PrimFieldSpec("stateKey", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("script", "脚本（可空）", PrimFieldSpec.STR),
        PrimFieldSpec("options", "档位（逗号分隔）", PrimFieldSpec.LIST)
    ),
    "select" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("binding", "绑定参数名", PrimFieldSpec.STR),
        PrimFieldSpec("stateKey", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("script", "脚本（可空）", PrimFieldSpec.STR),
        PrimFieldSpec("options", "选项（逗号分隔）", PrimFieldSpec.LIST)
    ),
    "link" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("icon", "图标键", PrimFieldSpec.STR),
        PrimFieldSpec("url", "链接（http/https，与面板名二选一）", PrimFieldSpec.STR),
        PrimFieldSpec("panel", "目标面板目录名（与链接二选一）", PrimFieldSpec.STR)
    ),
    "button" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("icon", "图标键", PrimFieldSpec.STR),
        PrimFieldSpec("script", "脚本", PrimFieldSpec.STR), PrimFieldSpec("confirm", "确认文案", PrimFieldSpec.STR)
    ),
    "actionrow" to listOf(),   // 动作子项走 JSON（低频）；主字段编辑后续按需补
    "gauge" to listOf(PrimFieldSpec("key", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("max", "最大值", PrimFieldSpec.FLOAT), PrimFieldSpec("unit", "单位", PrimFieldSpec.STR), PrimFieldSpec("color", "颜色 token", PrimFieldSpec.TOKEN)),
    "image" to listOf(
        PrimFieldSpec("src", "workspace 相对路径（支持 \$状态键）", PrimFieldSpec.STR),
        PrimFieldSpec("height", "高度", PrimFieldSpec.INT),
        PrimFieldSpec("script", "点按执行（可空，如重新抓拍）", PrimFieldSpec.STR)
    ),
    "textfield" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("binding", "绑定参数名", PrimFieldSpec.STR),
        PrimFieldSpec("stateKey", "状态键", PrimFieldSpec.KEY), PrimFieldSpec("script", "完成时执行（可空）", PrimFieldSpec.STR),
        PrimFieldSpec("hint", "提示", PrimFieldSpec.STR),
        PrimFieldSpec("numeric", "仅数字", PrimFieldSpec.BOOL),
        PrimFieldSpec("min", "最小（数字模式，min<max 生效）", PrimFieldSpec.FLOAT),
        PrimFieldSpec("max", "最大（数字模式）", PrimFieldSpec.FLOAT),
        PrimFieldSpec("unit", "单位", PrimFieldSpec.STR)
    ),
    "stepper" to listOf(
        PrimFieldSpec("label", "标签", PrimFieldSpec.STR), PrimFieldSpec("key", "状态键", PrimFieldSpec.KEY),
        PrimFieldSpec("min", "最小", PrimFieldSpec.FLOAT), PrimFieldSpec("max", "最大", PrimFieldSpec.FLOAT),
        PrimFieldSpec("step", "步长", PrimFieldSpec.FLOAT), PrimFieldSpec("unit", "单位", PrimFieldSpec.STR),
        PrimFieldSpec("script", "变更时执行（可空）", PrimFieldSpec.STR)
    ),
    "row" to listOf(PrimFieldSpec("gap", "间距", PrimFieldSpec.INT)),
    "column" to listOf(PrimFieldSpec("gap", "间距", PrimFieldSpec.INT)),
    "box" to listOf(PrimFieldSpec("color", "底色 token", PrimFieldSpec.TOKEN), PrimFieldSpec("pad", "内边距", PrimFieldSpec.INT))
)

/** 新原语默认实例（添加原语选择器用）。 */
private fun defaultPrimitive(type: String): PrimitiveNode? = when (type) {
    "row" -> RowNode(); "column" -> ColumnNode(); "box" -> BoxNode(); "spacer" -> SpacerNode()
    "text" -> TextNode(value = "文本 \$key"); "badge" -> BadgeNode(text = "\$key")
    "icon" -> IconNode(); "progress" -> ProgressNode(); "sparkline" -> SparklineNode(); "divider" -> DividerNode
    "kv" -> KvNode(keys = listOf("温度", "湿度")); "list" -> ListNode(key = "hist")
    "toggle" -> ToggleNode(label = "开关", stateKey = "sw"); "slider" -> SliderNode(label = "滑条")
    "segmented" -> SegmentedNode(label = "档位", options = listOf("A", "B"))
    "select" -> SelectNode(label = "下拉", options = listOf("A", "B"))
    "link" -> LinkNode(label = "打开", url = "https://")
    "button" -> ButtonNode(label = "执行")
    "actionrow" -> ActionRowNode(); "gauge" -> GaugeNode(key = "value")
    "image" -> ImageNode(); "textfield" -> TextFieldNode(label = "输入"); "stepper" -> StepperNode(label = "步进")
    else -> null
}

private val PRIM_PICKER_TYPES = listOf(
    "text", "badge", "icon", "progress", "sparkline", "kv", "list", "divider", "spacer",
    "toggle", "slider", "segmented", "select", "button", "actionrow", "gauge", "image", "textfield", "stepper", "link",
    "row", "column", "box"
)

/** 节点 → JsonObject（字段级编辑的中间表示；含 type 判别字段）。 */
private fun nodeToJsonObj(node: PrimitiveNode): MutableMap<String, kotlinx.serialization.json.JsonElement> =
    PanelStore.json.encodeToJsonElement(PrimitiveNode.serializer(), node).jsonObject.toMutableMap()

private fun nodeFromJsonObj(obj: Map<String, kotlinx.serialization.json.JsonElement>): PrimitiveNode? =
    runCatching {
        PanelStore.json.decodeFromJsonElement(PrimitiveNode.serializer(), kotlinx.serialization.json.JsonObject(obj))
    }.getOrNull()

/** R2 原语树列表编辑器：节点行（摘要 + 上移/下移/删除）+ 展开字段表单；容器可展开编辑子层（深度 ≤3）。 */
@Composable
private fun TreeNodesEditor(
    nodes: List<PrimitiveNode>,
    scriptDir: String,
    depth: Int,
    onChange: (List<PrimitiveNode>) -> Unit
) {
    var pickerOpen by remember { mutableStateOf(false) }
    nodes.forEachIndexed { idx, node ->
        val obj = remember(node) { nodeToJsonObj(node) }
        val type = (obj["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "?"
        val fields = PRIM_FIELDS[type] ?: emptyList()
        var expanded by remember(depth, idx) { mutableStateOf(false) }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "${primLabel(type)} · ${primitiveSummary(node)}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { expanded = !expanded }
                        .padding(vertical = 6.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text("↑", color = if (idx > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.clickable(enabled = idx > 0) {
                        onChange(nodes.toMutableList().apply { add(idx - 1, removeAt(idx)) })
                    }.padding(horizontal = 4.dp))
                Text("↓", color = if (idx < nodes.lastIndex) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.clickable(enabled = idx < nodes.lastIndex) {
                        onChange(nodes.toMutableList().apply { add(idx + 1, removeAt(idx)) })
                    }.padding(horizontal = 4.dp))
                Text("🗑", modifier = Modifier.clickable {
                    onChange(nodes.toMutableList().apply { removeAt(idx) })
                }.padding(horizontal = 4.dp))
            }
            if (expanded) {
                fields.forEach { f ->
                    val cur = (obj[f.key] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                    val setField: (String) -> Unit = { raw ->
                        val v = when (f.kind) {
                            PrimFieldSpec.INT -> kotlinx.serialization.json.JsonPrimitive(raw.toIntOrNull() ?: 0)
                            PrimFieldSpec.FLOAT -> kotlinx.serialization.json.JsonPrimitive(raw.toFloatOrNull() ?: 0f)
                            PrimFieldSpec.BOOL -> kotlinx.serialization.json.JsonPrimitive(raw == "true")
                            else -> kotlinx.serialization.json.JsonPrimitive(raw)
                        }
                        val updated = nodeFromJsonObj(nodeToJsonObj(node).apply { put(f.key, v) })
                        if (updated != null) {
                            onChange(nodes.toMutableList().apply { set(idx, updated) })
                        }
                    }
                    when (f.kind) {
                        PrimFieldSpec.BOOL -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(f.label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                            Switch(checked = cur == "true", onCheckedChange = { on -> setField(on.toString()) })
                        }
                        PrimFieldSpec.INT, PrimFieldSpec.FLOAT -> {
                            // 数字字段保留输入中间态（"1."、""、"-"不被立即钳成 0）；能解析才提交
                            var rawText by remember(node, f.key) { mutableStateOf(cur) }
                            OutlinedTextField(
                                value = rawText,
                                onValueChange = { t ->
                                    rawText = t
                                    val ok = if (f.kind == PrimFieldSpec.INT) t.toIntOrNull() != null
                                    else t.toFloatOrNull() != null
                                    if (ok) setField(t)
                                },
                                label = { Text(fieldLabel(f)) },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                            )
                        }
                        else -> OutlinedTextField(
                            value = cur,
                            onValueChange = setField,
                            label = { Text(fieldLabel(f)) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        )
                    }
                }
                // R2 尾巴：actionrow 子项编辑（icon/label/script + 新增/删除；fixed 走高级 JSON）
                if (type == "actionrow") {
                    val actions = (obj["actions"] as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject } ?: emptyList()
                    Text("动作（${actions.size}）", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
                    actions.forEachIndexed { ai, ao ->
                        fun actStr(key: String): String =
                            (ao[key] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                        fun setAct(key: String, v: String) {
                            val mutable = ao.toMutableMap()
                            mutable[key] = kotlinx.serialization.json.JsonPrimitive(v)
                            val arr = kotlinx.serialization.json.JsonArray(
                                actions.toMutableList().apply { set(ai, kotlinx.serialization.json.JsonObject(mutable)) }
                            )
                            val updated = nodeFromJsonObj(nodeToJsonObj(node).apply { put("actions", arr) })
                            if (updated != null) onChange(nodes.toMutableList().apply { set(idx, updated) })
                        }
                        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("动作 ${ai + 1}", style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.weight(1f))
                                Text("🗑", modifier = Modifier.clickable {
                                    val arr = kotlinx.serialization.json.JsonArray(
                                        actions.toMutableList().apply { removeAt(ai) }
                                    )
                                    val updated = nodeFromJsonObj(nodeToJsonObj(node).apply { put("actions", arr) })
                                    if (updated != null) onChange(nodes.toMutableList().apply { set(idx, updated) })
                                }.padding(horizontal = 4.dp))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                OutlinedTextField(value = actStr("icon"), onValueChange = { setAct("icon", it) },
                                    label = { Text("图标") }, singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f))
                                OutlinedTextField(value = actStr("label"), onValueChange = { setAct("label", it) },
                                    label = { Text("标签") }, singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f))
                            }
                            OutlinedTextField(value = actStr("script"), onValueChange = { setAct("script", it) },
                                label = { Text("脚本（面板目录文件名或 @库引用）") }, singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
                        }
                    }
                    TextButton(onClick = {
                        val arr = kotlinx.serialization.json.JsonArray(
                            actions + kotlinx.serialization.json.JsonObject(
                                mapOf("label" to kotlinx.serialization.json.JsonPrimitive("动作"))
                            )
                        )
                        val updated = nodeFromJsonObj(nodeToJsonObj(node).apply { put("actions", arr) })
                        if (updated != null) onChange(nodes.toMutableList().apply { set(idx, updated) })
                    }) { Text("＋ 动作") }
                }
                // 容器：子层编辑（深度 ≤3）
                if (type in setOf("row", "column", "box") && depth < 3) {
                    val children = (obj["children"] as? kotlinx.serialization.json.JsonArray)
                        ?.map { PanelStore.json.decodeFromJsonElement(PrimitiveNode.serializer(), it) } ?: emptyList()
                    Text("子节点（${children.size}）", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
                    TreeNodesEditor(
                        nodes = children, scriptDir = scriptDir, depth = depth + 1,
                        onChange = { newChildren ->
                            val arr = kotlinx.serialization.json.JsonArray(newChildren.map {
                                PanelStore.json.encodeToJsonElement(PrimitiveNode.serializer(), it)
                            })
                            val updated = nodeFromJsonObj(nodeToJsonObj(node).apply { put("children", arr) })
                            if (updated != null) onChange(nodes.toMutableList().apply { set(idx, updated) })
                        }
                    )
                }
            }
        }
    }
    TextButton(onClick = { pickerOpen = true }) { Text("＋ 添加原语") }
    if (pickerOpen) {
        GlassDialog(
            onDismissRequest = { pickerOpen = false },
            title = { Text("添加原语") },
            text = {
                Column {
                    PRIM_PICKER_TYPES.forEach { t ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                pickerOpen = false
                                defaultPrimitive(t)?.let { onChange(nodes + it) }
                            }.padding(vertical = 8.dp)
                        ) {
                            Text(primLabel(t), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            Text(t, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = {}
        )
    }
}

private fun fieldLabel(f: PrimFieldSpec): String = when (f.kind) {
    PrimFieldSpec.TOKEN -> if (f.options.isNotEmpty()) "${f.label}（${f.options.joinToString("/")}）" else "${f.label}（语义 token）"
    PrimFieldSpec.KEY -> "${f.label}（面板状态键）"
    PrimFieldSpec.LIST -> "${f.label}（逗号分隔）"
    else -> f.label
}

/** 节点一行摘要：类型 + 首个有意义的字段值。 */
private fun primitiveSummary(node: PrimitiveNode): String = when (node) {
        is TextNode -> node.value.take(24)
        is BadgeNode -> node.text.take(24)
        is IconNode -> node.name
        is ToggleNode -> node.label.ifBlank { node.stateKey }
        is SliderNode -> node.label.ifBlank { node.binding }
        is SegmentedNode -> node.options.joinToString("/").take(24)
        is SelectNode -> node.options.joinToString("/").take(24)
        is LinkNode -> node.label.ifBlank { node.url.ifBlank { node.panel } }.take(24)
        is ButtonNode -> node.label
        is GaugeNode -> node.key
        is SparklineNode -> node.key
        is KvNode -> node.keys.joinToString("/")
        is ListNode -> node.key
        is ProgressNode -> node.key
        is StepperNode -> node.key
        is TextFieldNode -> node.label
        is ImageNode -> node.src
        is RowNode -> "容器（${node.children.size} 子节点）"
        is ColumnNode -> "容器（${node.children.size} 子节点）"
        is BoxNode -> "容器（${node.children.size} 子节点）"
        is SpacerNode -> ""
        is DividerNode -> ""
        is ActionRowNode -> "${node.actions.size} 个动作"
    }

