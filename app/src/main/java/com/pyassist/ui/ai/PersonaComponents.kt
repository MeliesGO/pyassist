package com.pyassist.ui.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.data.Persona
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTokens

/**
 * 人格卡 UI 组件（Character AI 式）：顶栏头像 / 选择弹层 / 编辑器。
 * 数据契约归 com.pyassist.data.PersonaStore，这里只做渲染与表单，不直接碰存储。
 */

/** 编辑器头像候选（自定义输入一格之外的快捷选择）。 */
private val AVATAR_CHOICES = listOf(
    "🌸", "⚡", "📚", "🤖", "🦊", "🐱", "🐼", "🦉",
    "🌙", "⭐", "🔥", "🍀", "🎧", "🛠️", "💡", "🧠"
)

/** 人格头像：单个 emoji/glyph 字符圆形渲染（品牌渐变底，顶栏 32dp / 列表 40dp / 空态 64dp 共用）。 */
@Composable
fun PersonaAvatar(avatar: String, size: Dp, onClick: (() -> Unit)? = null) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(LiquidTokens.AccentGradient, CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Text(
            avatar.ifBlank { "🌸" },
            fontSize = (size.value * 0.52f).sp
        )
    }
}

/** 人格选择弹层：卡列表（avatar + 名称 + tagline 单行 + 当前卡高亮勾），点按切换；行尾编辑钮，底部新建入口。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun PersonaPickerDialog(
    personas: List<Persona>,
    currentId: Long,
    onSelect: (Long) -> Unit,
    onNew: () -> Unit,
    onEdit: (Persona) -> Unit,
    onDismiss: () -> Unit
) {
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择人格") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(personas, key = { it.id }) { p ->
                    val selected = p.id == currentId
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.secondaryContainer
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .combinedClickable(
                                onClick = { onSelect(p.id) },
                                onLongClick = { onEdit(p) }
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        PersonaAvatar(p.avatar, 40.dp)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                p.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (p.tagline.isNotBlank()) {
                                Text(
                                    p.tagline,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (selected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = "当前人格",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(onClick = { onEdit(p) }) {
                            Icon(
                                Icons.Filled.Edit,
                                contentDescription = "编辑 ${p.name}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onNew) { Text("新建人格") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

/**
 * 人格编辑器：名称 / avatar（候选 emoji 一排 + 自定义一格）/ tagline / personality（多行）/
 * greeting（多行）/ ttsVoice（折叠高级项）。名称与人格描述必填；内置卡可改不可删（删除钮禁用并说明）。
 * initial = null 表示新建。
 */
@Composable
fun PersonaEditorDialog(
    initial: Persona?,
    onSave: (Persona) -> Unit,
    onDelete: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var avatar by remember { mutableStateOf(initial?.avatar ?: "🙂") }
    var tagline by remember { mutableStateOf(initial?.tagline ?: "") }
    var personality by remember { mutableStateOf(initial?.personality ?: "") }
    var greeting by remember { mutableStateOf(initial?.greeting ?: "") }
    var ttsVoice by remember { mutableStateOf(initial?.ttsVoice ?: "") }
    var showAdvanced by remember { mutableStateOf(false) }
    // 删除二段确认（首次点按变为「确认删除？」，防误触）
    var confirmDelete by remember { mutableStateOf(false) }
    val valid = name.isNotBlank() && personality.isNotBlank()
    val builtin = initial?.builtin == true

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建人格" else "编辑人格") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // avatar：候选一排 + 自定义一格
                Text("头像", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 6.dp)
                ) {
                    AVATAR_CHOICES.forEach { choice ->
                        val selected = avatar == choice
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) MaterialTheme.colorScheme.secondaryContainer
                                    else androidx.compose.ui.graphics.Color.Transparent,
                                    CircleShape
                                )
                                .border(
                                    width = if (selected) 1.2.dp else 0.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                    else androidx.compose.ui.graphics.Color.Transparent,
                                    shape = CircleShape
                                )
                                .clickable { avatar = choice },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(choice, fontSize = 18.sp)
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp)
                ) {
                    PersonaAvatar(avatar, 40.dp)
                    OutlinedTextField(
                        value = avatar,
                        onValueChange = { avatar = it },
                        label = { Text("自定义（单个字符）") },
                        singleLine = true,
                        modifier = Modifier.padding(start = 12.dp).width(160.dp)
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称 *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                )
                OutlinedTextField(
                    value = tagline,
                    onValueChange = { tagline = it },
                    label = { Text("一句话简介") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = personality,
                    onValueChange = { personality = it },
                    label = { Text("人格描述 *（注入助手人设）") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = greeting,
                    onValueChange = { greeting = it },
                    label = { Text("开场白（新会话首条消息，可空）") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                // 折叠高级项：TTS 音色描述
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 6.dp)
                ) {
                    Text(
                        "TTS 音色描述（高级）",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        if (showAdvanced) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (showAdvanced) "收起" else "展开",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                AnimatedVisibility(visible = showAdvanced) {
                    OutlinedTextField(
                        value = ttsVoice,
                        onValueChange = { ttsVoice = it },
                        label = { Text("音色描述（voice design prompt，空=默认）") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                }
                Text(
                    if (builtin) "* 名称与人格描述必填；内置人格可修改内容，不可删除"
                    else "* 名称与人格描述必填",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    onSave(
                        Persona(
                            id = initial?.id ?: 0L,
                            name = name.trim(),
                            avatar = avatar.trim().ifBlank { "🙂" },
                            tagline = tagline.trim(),
                            personality = personality.trim(),
                            greeting = greeting.trim(),
                            ttsVoice = ttsVoice.trim(),
                            // builtin 帽以库为准（save 侧同样强制），这里仅满足构造参数
                            builtin = builtin
                        )
                    )
                }
            ) { Text("保存") }
        },
        dismissButton = {
            Row {
                if (initial != null) {
                    TextButton(
                        enabled = !builtin,
                        onClick = {
                            if (confirmDelete) onDelete(initial.id) else confirmDelete = true
                        }
                    ) {
                        Text(
                            if (confirmDelete) "确认删除？" else "删除",
                            color = if (builtin) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            else MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
