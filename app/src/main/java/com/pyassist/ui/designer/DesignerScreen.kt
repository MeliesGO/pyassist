package com.pyassist.ui.designer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import com.pyassist.ui.theme.GlassDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.ui.panel.CardActions
import com.pyassist.ui.panel.CompositeCard2
import com.pyassist.ui.panel.CompositeCardView
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.panel.PrimitiveNode
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 低代码画板（App 功能页，非 WebApp）：可视化编辑组合卡原语树（IR），
 * 画布 = 面板同款 PrimitiveRenderer 真渲染（所见即所得），点选节点出属性表单。
 * 产出：存组件库 / 写入面板组合卡（过校验器）/ 导出 JSON 到剪贴板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesignerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var tree by remember { mutableStateOf<List<PrimitiveNode>>(emptyList()) }
    var sel by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("点原语块添加；点画布节点编辑") }
    var preview by remember { mutableStateOf(sampleState()) }

    // 返回优先级（统一审计 P3）：画布有选中节点先取消选中，否则退页面
    // （组件/存面板弹窗由系统 dismissOnBackPress 默认处理）
    androidx.activity.compose.BackHandler(enabled = sel.isNotEmpty()) { sel = "" }
    var showComponents by remember { mutableStateOf(false) }
    var showSavePanel by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    // 「写入面板」覆盖确认的暂存（非空 = 弹确认框）
    var pendingOverwrite by remember { mutableStateOf<PanelOverwrite?>(null) }
    var compName by remember { mutableStateOf("") }
    var cardId by remember { mutableStateOf("card_1") }
    var cardLabel by remember { mutableStateOf("画板卡片") }

    // 画布动作拦截：不真实执行，toast 提示；状态写进预览态（乐观回显）
    val act = remember {
        CardActions(
            run = { _, script, extras, _ ->
                android.widget.Toast.makeText(
                    context, "将执行：${script.ifBlank { "（未绑脚本）" }} ${extras}", android.widget.Toast.LENGTH_SHORT
                ).show()
            },
            setState = { k, v -> preview = preview + (k to v) },
            hint = {},
        )
    }

    val selNode = TreeEdit.nodeAt(tree, sel)
    val selFields = selNode?.let { TreeEdit.FIELD_DEFS[TreeEdit.typeOf(it)] } ?: emptyList()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "画板 · 低代码",
                onBack = onBack,
                actions = {
                    TextButton(onClick = { showComponents = true }) { Text("组件库") }
                    TextButton(onClick = { showSavePanel = true }) { Text("写入面板") }
                    TextButton(onClick = {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("tree", TreeEdit.treeToJson(tree)))
                        msg = "JSON 已复制"
                    }) { Text("导出") }
                    TextButton(onClick = { showClearConfirm = true }) { Text("清空") }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 原语块清单（点选放置：选中容器放入其内，否则追加根级）
            Row(
                modifier = Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TreeEdit.PALETTE.forEach { (label, _, template) ->
                    AssistChip_(label) {
                        val (t, s) = TreeEdit.addNode(tree, sel, template.copyForPalette())
                        tree = t; sel = s
                    }
                }
            }

            // 画布（真渲染）
            ContentCard(
                modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
                shape = RoundedCornerShape(10.dp),
                // 白底奶块清扫：画布走纯玻璃（surfaceContainerLow 是不透明浅底）
                containerColor = androidx.compose.ui.graphics.Color.Transparent
            ) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp)) {
                    if (tree.isEmpty()) {
                        Text(
                            "空画布 · 点上方原语块开始",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    } else {
                        CompositeCardView(
                            card = CompositeCard2(id = "designer", tree = tree),
                            state = preview, errors = emptyList(), act = act,
                            editor = com.pyassist.ui.panel.PrimitiveEditorHooks(sel) { sel = it }
                        )
                    }
                }
            }
            Text(
                msg, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )

            // 选中节点属性表单
            if (selNode != null) {
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .weight(1f)
                        .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            TreeEdit.typeOf(selNode), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            val (t, s) = TreeEdit.moveNode(tree, sel, -1); tree = t; sel = s
                        }) { Text("上移") }
                        TextButton(onClick = {
                            val (t, s) = TreeEdit.moveNode(tree, sel, 1); tree = t; sel = s
                        }) { Text("下移") }
                        TextButton(onClick = { tree = TreeEdit.dupNode(tree, sel) }) { Text("复制") }
                        TextButton(onClick = { tree = TreeEdit.deleteNode(tree, sel); sel = "" }) {
                            Text("删除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (TreeEdit.CONTAINER_TYPES.contains(TreeEdit.typeOf(selNode))) {
                        Text(
                            "容器节点：再点原语块会放进它里面",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    selFields.forEach { f ->
                        OutlinedTextField(
                            value = fieldRaw(selNode, f),
                            onValueChange = { raw -> tree = TreeEdit.patchNode(tree, sel, f.key, raw, f.kind) },
                            label = { Text(f.label, style = MaterialTheme.typography.labelSmall) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                        )
                    }
                }
            }
        }
    }

    // 组件库对话框
    if (showComponents) {
        val components = remember { TreeEdit.listComponents(context) }
        GlassDialog(
            onDismissRequest = { showComponents = false },
            title = { Text("组件库") },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = compName, onValueChange = { compName = it },
                            label = { Text("组件名") }, singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            TreeEdit.saveComponent(context, compName, tree)
                            msg = "已存组件「$compName」"
                            showComponents = false
                        }) { Text("存当前画布") }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (components.isEmpty()) {
                        Text("空 · 画布摆好后存一个", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    components.forEach { name ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(name, modifier = Modifier.weight(1f))
                            TextButton(onClick = {
                                TreeEdit.readComponent(context, name)?.let { tree = it; sel = "" }
                                showComponents = false
                                msg = "已载入「$name」"
                            }) { Text("载入") }
                            TextButton(onClick = {
                                TreeEdit.deleteComponent(context, name)
                                showComponents = false
                            }) { Text("删", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showComponents = false }) { Text("关闭") } }
        )
    }

    // 写入面板对话框
    if (showSavePanel) {
        val panels = remember {
            com.pyassist.ui.panel.PanelDirs.scan(context)
        }
        GlassDialog(
            onDismissRequest = { showSavePanel = false },
            title = { Text("写入面板（组合卡 upsert 首分区）") },
            text = {
                Column {
                    Row {
                        OutlinedTextField(
                            value = cardId, onValueChange = { cardId = it },
                            label = { Text("卡片 id") }, singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.weight(0.1f))
                        OutlinedTextField(
                            value = cardLabel, onValueChange = { cardLabel = it },
                            label = { Text("卡片名") }, singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    if (panels.isEmpty()) Text("没有面板，先去面板页建一个")
                    panels.forEach { (name, icon, f) ->
                        Text(
                            "$icon $name",
                            modifier = Modifier.fillMaxWidth()
                                .clickable {
                                    val card = CompositeCard2(id = cardId, label = cardLabel, tree = tree)
                                    // 目标面板首分区已有同 id 组合卡 → 先弹覆盖确认，确认后才真正写入
                                    val old = TreeEdit.findPanelCard(f.absolutePath, cardId)
                                    if (old != null) {
                                        pendingOverwrite = PanelOverwrite(name, f.absolutePath, card, old)
                                    } else {
                                        val errs = TreeEdit.writeCardToPanel(f.absolutePath, card)
                                        msg = if (errs.isEmpty()) "已写入面板「$name」" else "校验未通过：" + errs.first()
                                        showSavePanel = false
                                    }
                                }
                                .padding(vertical = 10.dp)
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSavePanel = false }) { Text("取消") } }
        )
    }

    // 清空画布确认（不可恢复，无 undo）
    if (showClearConfirm) {
        GlassDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空画布？") },
            text = { Text("将移除画布上的全部节点，此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    tree = emptyList(); sel = ""
                    msg = "画布已清空"
                    showClearConfirm = false
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("取消") } }
        )
    }

    // 写入面板覆盖确认（目标面板已有同 id 组合卡时）
    pendingOverwrite?.let { ow ->
        GlassDialog(
            onDismissRequest = { pendingOverwrite = null },
            title = { Text("替换已有卡片？") },
            text = {
                Text(
                    "面板「${ow.panelName}」已存在同 id（${ow.card.id}）的卡片" +
                        "「${ow.oldCard.label.ifBlank { ow.oldCard.id }}」，写入将替换它，此操作不可恢复。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val errs = TreeEdit.writeCardToPanel(ow.panelPath, ow.card)
                    msg = if (errs.isEmpty()) "已写入面板「${ow.panelName}」" else "校验未通过：" + errs.first()
                    pendingOverwrite = null
                    showSavePanel = false
                }) { Text("替换", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingOverwrite = null }) { Text("取消") } }
        )
    }
}

/** 「写入面板」覆盖确认的暂存（目标面板 + 待写卡 + 被替换的现有卡）。 */
private data class PanelOverwrite(
    val panelName: String,
    val panelPath: String,
    val card: CompositeCard2,
    val oldCard: CompositeCard2,
)

/** 调色板小按钮。 */
@Composable
private fun AssistChip_(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

/** 预览样例状态（画布演示数据）。 */
private fun sampleState() = mapOf(
    "flag" to "true", "level" to "60", "mode" to "A", "count" to "3", "percent" to "72",
    "progress" to "45", "series" to "3,5,4,7,6,9,8", "records" to "[\"示例记录一\",\"示例记录二\"]",
    "键1" to "值1", "键2" to "值2", "input" to ""
)

/** 选中节点字段的当前值 → 表单字符串。 */
private fun fieldRaw(node: PrimitiveNode, f: TreeEdit.FieldDef): String {
    val obj = PanelStore.json.encodeToJsonElement(
        com.pyassist.ui.panel.PrimitiveNode.serializer(), node
    ) as? kotlinx.serialization.json.JsonObject ?: return ""
    val v = obj[f.key] ?: return ""
    return when (f.kind) {
        TreeEdit.Kind.TEXT -> (v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: v.toString()
        TreeEdit.Kind.NUM -> v.toString().removeSuffix(".0")
        TreeEdit.Kind.BOOL -> ((v as? kotlinx.serialization.json.JsonPrimitive)?.content == "true").toString()
        TreeEdit.Kind.CSV -> (v as? kotlinx.serialization.json.JsonArray)
            ?.joinToString(",") { (it as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "" } ?: ""
        TreeEdit.Kind.JSON -> v.toString()
    }
}

/** PALETTE 模板是共享实例——放树前深拷贝，防同类型多节点串改（kotlinx 往返）。 */
private fun PrimitiveNode.copyForPalette(): PrimitiveNode =
    TreeEdit.treeFromJson("[${TreeEdit.treeToJson(listOf(this)).removePrefix("[").removeSuffix("]")}]")!!.first()
