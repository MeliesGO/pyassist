package com.pyassist.ui.ai

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import com.pyassist.R
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassDropdownMenu
import com.pyassist.ui.theme.StatusColors
import com.pyassist.ui.theme.contentCardMaterial
import com.pyassist.ui.theme.LiquidTokens

/**
 * AI 聊天页消息渲染件（AiChatScreen 拆分件）：用户气泡 / 助手消息项（含思维链/正文/富卡/反馈行）/
 * 确认门卡片 / 结果条 / 空态建议（含体状态卡）/ 建议收件箱弹窗。
 */

/** 品牌渐变（与主题令牌一致的助手标识色）。 */
private val BrandGradient = LiquidTokens.AccentGradient

/** 操作行小件：矢量图标 + 文字（统一替代 emoji 按钮，图标规范要求全 SVG）。 */
@Composable
internal fun ActionChip(
    icon: @Composable () -> Unit,
    label: String,
    color: Color,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        icon()
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            modifier = Modifier.padding(start = 4.dp)
        )
    }
}

/** 助手头像（消息列表用）：与顶栏/空态同一人格头像组件 PersonaAvatar，数据源 = ViewModel persona 流。 */
@Composable
internal fun AssistantAvatar(avatar: String, size: androidx.compose.ui.unit.Dp) {
    PersonaAvatar(avatar, size)
}

/** 空状态：人格化问候（头像 + 「我是{人格名}」+ tagline 淡化行）+ 建议词条（点击直接发送，对齐 ChatGPT 首屏行为）。 */
@Composable
internal fun EmptyState(
    persona: com.pyassist.data.Persona,
    onSuggestion: (String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        PersonaAvatar(persona.avatar, 64.dp)
        Text(
            "我是${persona.name}",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 16.dp)
        )
        Text(
            persona.tagline.ifBlank { "写脚本、跑脚本、答问题，直接吩咐" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 24.dp)
        )
        listOf(
            "用浏览器帮我盯一个商品降价",
            "录一遍操作，帮我做成自动化脚本",
            "我上周在微信里看过的那个地址，帮我找找",
            "每晚九点把今天的新闻要点整理给我"
        ).forEach { hint ->
            com.pyassist.ui.theme.GlassChip(
                onClick = { onSuggestion(hint) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 4.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Text(
                    hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 时间戳格式化（HH:mm；0=旧历史无记录不显示）。 */
private fun formatTs(ts: Long): String = if (ts <= 0L) "" else
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))

/** 用户消息：右侧渐变气泡 + 气泡外右侧时间戳。
 *  B7：长按菜单（复制全文 / 删除本条——删除走 VM deleteMessage，单条可承受无确认）。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun UserBubble(msg: ChatMessage, onDelete: (Long) -> Unit = {}) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var showMenu by remember(msg.id) { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
        Box {
            Box(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .background(BrandGradient, RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                    .combinedClickable(onClick = {}, onLongClick = { showMenu = true })
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    // 多模态输入：附件预览（图片缩略图 / 文件名行），文字描述照常
                    msg.attachments.forEach { a ->
                        if (a.isImage) {
                            coil.compose.AsyncImage(
                                model = java.io.File(a.path),
                                contentDescription = a.name,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 200.dp)
                                    .clip(RoundedCornerShape(10.dp)),
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop
                            )
                            Spacer(Modifier.height(6.dp))
                        } else {
                            Text(
                                "附件 · ${a.name}",
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                    if (msg.text.isNotBlank()) {
                        Text(
                            msg.text,
                            color = Color.White,
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            }
            GlassDropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false }
            ) {
                DropdownMenuItem(
                    text = { Text("复制全文") },
                    onClick = {
                        showMenu = false
                        clipboard.setText(AnnotatedString(msg.text))
                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                    }
                )
                DropdownMenuItem(
                    text = { Text("删除本条", color = MaterialTheme.colorScheme.error) },
                    onClick = { showMenu = false; onDelete(msg.id) }
                )
            }
        }
        if (msg.ts > 0L) {
            Text(
                formatTs(msg.ts),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.align(Alignment.Bottom).padding(start = 6.dp, bottom = 2.dp)
            )
        }
    }
}

/** 助手消息：头像 + 全宽内容（步骤摘要 / 流式回复 / 结果条 / 试运行与反馈行），无气泡底色。
 * @param personaAvatar 当前人格卡 avatar（与顶栏同一数据源：ViewModel persona 流）。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun AssistantMessage(
    msg: ChatMessage,
    personaAvatar: String,
    onTryRun: (Long) -> Unit = {},
    onOpenScriptLog: (Long) -> Unit = {},
    onFeedback: (Long, Int) -> Unit = { _, _ -> },
    onRetry: (Long) -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onQuickAction: (String) -> Unit = {},
    busy: Boolean = false
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current    // 步骤区展开态：进行中强制展开，完成后自动折叠为摘要行。
    // 初始值必须取 msg.running——旧实现恒 true 再靠 LaunchedEffect 改回，历史消息进视口必播
    // 一次"展开→收起"动画（滚动浏览时到处抽搐的来源之一）。
    var stepsExpanded by remember(msg.id) { mutableStateOf(msg.running) }
    LaunchedEffect(msg.running) { stepsExpanded = msg.running }
    // 消息操作长按菜单（P1-1 收敛：复制/重新生成/试运行/查看日志进菜单，行内只留赞踩）
    var showActions by remember(msg.id) { mutableStateOf(false) }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        AssistantAvatar(personaAvatar, 28.dp)
        Column(modifier = Modifier.padding(start = 10.dp).weight(1f)) {
            // 状态行（运行中）：当前活动的 spinner 行（Kimi CLI 同款），思维链在其下展开
            if (msg.running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        msg.statusText ?: "正在处理…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 8.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            // 思维链：运行中全量展示；完成后折叠为「已完成 N 步」可展开摘要
            if (msg.steps.isNotEmpty()) {
                StepsBlock(
                    steps = msg.steps,
                    running = msg.running,
                    expanded = stepsExpanded,
                    onToggle = { stepsExpanded = !stepsExpanded }
                )
            }

            // 回复正文（完整 Markdown）；流式光标走渲染层叠加（不拼进文本，防污染未闭合标记的解析）；失败标红
            // P1-1：长按开操作菜单（复制/重新生成/试运行/查看日志）——正文不再单独挂长按复制，双手势已合一
            if (msg.text.isNotEmpty()) {
                Box {
                    MarkdownText(
                        text = msg.text,
                        baseColor = if (msg.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        streaming = msg.running,
                        onLongCopy = null,
                        modifier = Modifier
                            .padding(top = if (msg.steps.isNotEmpty()) 8.dp else 2.dp)
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { if (!msg.running) showActions = true }
                            )
                    )
                    GlassDropdownMenu(
                        expanded = showActions,
                        onDismissRequest = { showActions = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("复制全文") },
                            onClick = {
                                showActions = false
                                clipboard.setText(AnnotatedString(msg.text))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            }
                        )
                        if (msg.kind == ChatMsgKind.NORMAL) {
                            DropdownMenuItem(
                                text = { Text("重新生成") },
                                enabled = !busy,
                                onClick = { showActions = false; onRetry(msg.id) }
                            )
                        }
                        msg.scriptId?.let { sid ->
                            DropdownMenuItem(
                                text = { Text("试运行脚本") },
                                enabled = !busy,
                                onClick = { showActions = false; onTryRun(sid) }
                            )
                        }
                        if (msg.error) {
                            DropdownMenuItem(
                                text = { Text("查看日志") },
                                onClick = { showActions = false; onOpenLogs() }
                            )
                        }
                    }
                }
            }

            // 富交互卡片：行动（最近 3 个 TOOL 步=真实行动，状态图标+标签+一行富摘要；按工具族挂操作）
            if (!msg.running) {
                val toolSteps = msg.steps.filter { it.kind == ChatStepKind.TOOL }.takeLast(3)
                if (toolSteps.isNotEmpty()) {
                    val sid = msg.scriptId
                    val actions = buildList<Pair<String, () -> Unit>> {
                        // 创建/脚手架类产物 → 试运行；执行类（run_script/run_workflow）→ 查看该脚本最新运行日志
                        if (sid != null) {
                            val names = toolSteps.map { it.toolName }.toSet()
                            if (names.any { it.startsWith("create_") || it.startsWith("scaffold") }) {
                                add("试运行" to { onTryRun(sid) })
                            }
                            if (names.any { it.startsWith("run_") }) {
                                add("查看日志" to { onOpenScriptLog(sid) })
                            }
                        }
                    }
                    AiActionCard(steps = toolSteps, actions = actions)
                }
            }

            // 富交互卡片：快捷动作链（根据消息内容智能推荐）
            // 降噪规则：无实质内容的短回复（纯问候/纯确认，<30 字）不出 chips；实质回复最多 2 个，
            // 结构化触发优先级：msg.scriptId 非空 → 试运行；result 含「已启动/运行中」→ 查看日志；
            // 再叠加关键词命中的内容项在前，「设个提醒/换个方式」通用项只作补位
            if (!msg.running && msg.kind == ChatMsgKind.NORMAL && msg.text.isNotBlank()
                && msg.text.trim().length >= 30) {
                val hasGoal = msg.text.contains("目标") || msg.text.contains("推进") || msg.text.contains("计划")
                val hasAction = msg.text.contains("脚本") || msg.text.contains("触发") || msg.text.contains("完成")
                val chips = buildList {
                    msg.scriptId?.let { sid -> add("试运行" to { onTryRun(sid) }) }
                    if (msg.result?.contains("已启动") == true || msg.result?.contains("运行中") == true) {
                        add("查看日志" to { onOpenLogs() })
                    }
                    if (hasGoal) add("继续推进" to { onQuickAction("继续推进") })
                    if (hasAction) add("查看结果" to { onQuickAction("查看结果") })
                    add("设个提醒" to { onQuickAction("设个提醒") })
                    add("换个方式" to { onQuickAction("换个方式") })
                }.take(2)
                if (chips.isNotEmpty()) {
                    AiActionChips(chips = chips)
                }
            }

            // 动作结果条（与正文重复时不显示）
            msg.result?.takeIf { it.trim() != msg.text.trim() }?.let { result ->
                ResultChip(result, error = msg.error)
            }

            // 反馈行（定稿后展示）：赞/踩 + 失败时「查看日志」+ 时间戳；
            // 复制/重新生成/试运行收敛到正文长按菜单（P1-1），行内保持轻量
            if (!msg.running && msg.text.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    if (msg.text.isNotEmpty()) {
                        // 赞/踩：矢量拇指图标（禁 emoji），再点一次同值=取消
                        ActionChip(
                            icon = {
                                Icon(
                                    if (msg.feedback == 1) Icons.Default.ThumbUp else Icons.Default.ThumbUp,
                                    contentDescription = null, modifier = Modifier.size(13.dp),
                                    tint = if (msg.feedback == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            label = if (msg.feedback == 1) "已赞" else "赞",
                            color = if (msg.feedback == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = { onFeedback(msg.id, if (msg.feedback == 1) 0 else 1) }
                        )
                        ActionChip(
                            icon = {
                                // icons-core 无 ThumbDown：ThumbUp 旋转 180° 即踩
                                Icon(
                                    Icons.Default.ThumbUp, contentDescription = null,
                                    modifier = Modifier.size(13.dp).graphicsLayer(rotationZ = 180f),
                                    tint = if (msg.feedback == -1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            label = if (msg.feedback == -1) "已踩" else "踩",
                            color = if (msg.feedback == -1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = { onFeedback(msg.id, if (msg.feedback == -1) 0 else -1) }
                        )
                        // 失败消息：给「查看日志」出口，定位助手脚本/链路问题
                        if (msg.error) {
                            Text(
                                "查看日志 ›",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(onClick = onOpenLogs)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        // 时间戳（操作行末尾，弱化的视觉层级）
                        if (msg.ts > 0L) {
                            Text(
                                formatTs(msg.ts),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 思维链块（Kimi CLI 风）：运行中全量展示思考/计划/工具条目；完成后折叠为一行摘要，点击展开回看。 */
@Composable
internal fun StepsBlock(
    steps: List<ChatStep>,
    running: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    if (!running) {
        val failed = steps.count { it.status == ChatStepStatus.FAILED }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle)
                .padding(vertical = 2.dp)
        ) {
            Icon(
                if (failed > 0) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = if (failed > 0) MaterialTheme.colorScheme.error else StatusColors.success,
                modifier = Modifier.size(15.dp)
            )
            Text(
                "已完成 ${steps.size} 步" + if (failed > 0) " · $failed 失败" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp)
            )
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (expanded) "收起过程" else "展开过程",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
    AnimatedVisibility(
        visible = running || expanded,
        enter = expandVertically(),
        exit = shrinkVertically()
    ) {
        Column(modifier = Modifier.padding(top = 4.dp)) {
            steps.forEach { StepRow(it) }
        }
    }
}

/** 思维链单条目：按种类渲染——思考（弱化引用条）/计划（清单块）/工具（状态图标+摘要）/旧阶段行。 */
@Composable
internal fun StepRow(step: ChatStep) {
    when (step.kind) {
        ChatStepKind.THINK -> Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top
        ) {
            // 左侧引用条 + 弱化斜体，视觉上明确是「思考」而非结论
            Box(
                modifier = Modifier
                    .padding(top = 3.dp)
                    .size(width = 2.dp, height = 14.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f))
            )
            Text(
                step.label,
                style = MaterialTheme.typography.bodySmall,
                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
        ChatStepKind.PLAN -> Surface(
            // 内容层内嵌卡：实底内容卡材质（ContentCard 一族，零光学）
            color = Color.Transparent,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                .contentCardMaterial(RoundedCornerShape(10.dp))
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(
                    "计划",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                step.detail.split("\n").filter { it.isNotBlank() }.forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (line.startsWith("→")) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }
        }
        else -> Row(  // TOOL / STATUS（旧数据）：状态图标 + 标签 + 一行结果摘要
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (step.status) {
                ChatStepStatus.RUNNING -> CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 2.dp
                )
                ChatStepStatus.DONE -> Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = StatusColors.success,
                    modifier = Modifier.size(13.dp)
                )
                ChatStepStatus.FAILED -> Icon(
                    Icons.Filled.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(13.dp)
                )
            }
            Text(
                step.label,
                style = MaterialTheme.typography.bodySmall,
                color = when (step.status) {
                    ChatStepStatus.RUNNING -> MaterialTheme.colorScheme.primary
                    ChatStepStatus.FAILED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp)
            )
            if (step.detail.isNotEmpty()) {
                // 摘要与标签纯重复（"✓ 查看脚本列表" vs "查看脚本列表"）时不显示，只保留有信息量的（计数/输出/错误）
                val informative = step.detail.removePrefix("✓ ").removePrefix("✗ ").trim() != step.label.trim()
                if (informative) {
                    Text(
                        step.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        }
    }
}

/** 确认门卡片：LLM 匹配名与指令原文不重合时的误匹配拦截。按钮等效打「确认/取消」（走既有裁决链路，对话留痕）。 */
@Composable
internal fun ConfirmGateCard(
    targetName: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        // 内容层内嵌卡：实底内容卡材质（ContentCard 一族，零光学）
        color = Color.Transparent,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().contentCardMaterial(RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    "你是要运行《$targetName》吗？",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)
            ) {
                Text(
                    "确认执行",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.primary)
                        .clickable(onClick = onConfirm)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
                Text(
                    "取消",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(start = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
                Text(
                    "${com.pyassist.trigger.voice.VoiceCommandDispatcher.CONFIRM_TTL_MS / 60000} 分钟内有效",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.padding(start = 10.dp)
                )
            }
        }
    }
}

/** 动作结果条：成功绿勾 / 失败警示图标 + 摘要文本。 */
@Composable
internal fun ResultChip(result: String, error: Boolean) {
    Surface(
        // 内容层内嵌卡：实底内容卡材质（ContentCard 一族，零光学）
        color = Color.Transparent,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            .contentCardMaterial(RoundedCornerShape(10.dp))
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Icon(
                if (error) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = if (error) MaterialTheme.colorScheme.error else StatusColors.success,
                modifier = Modifier.size(15.dp)
            )
            Text(
                result,
                style = MaterialTheme.typography.bodySmall,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}

/** 建议收件箱对话框：逐条采纳（task 变成聊天指令执行）/忽略；支持立即反思。 */
@Composable
internal fun ProposalInboxDialog(
    proposals: List<com.pyassist.data.db.ProposalEntity>,
    personaName: String,
    onAccept: (com.pyassist.data.db.ProposalEntity) -> Unit,
    onIgnore: (com.pyassist.data.db.ProposalEntity) -> Unit,
    onReflectNow: () -> Unit,
    onDismiss: () -> Unit
) {
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("建议收件箱（${proposals.size}）") },
        text = {
            if (proposals.isEmpty()) {
                Text(
                    "暂无待处理建议\n每日 21:00 ${personaName}会自动反思一次",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                    items(proposals, key = { it.id }) { p ->
                        ContentCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(p.title, style = MaterialTheme.typography.titleSmall)
                                if (p.detail.isNotBlank()) {
                                    Text(
                                        p.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(onClick = { onIgnore(p) }) { Text("忽略") }
                                    TextButton(onClick = { onAccept(p) }) { Text("采纳并执行") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onReflectNow) { Text("立即反思") }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    )
}
