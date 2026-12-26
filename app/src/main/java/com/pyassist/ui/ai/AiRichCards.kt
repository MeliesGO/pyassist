package com.pyassist.ui.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.R
import com.pyassist.ui.theme.contentCardMaterial

/**
 * AI 页富交互卡片（docs/AI页交互重构研究.md）：
 * 行动卡片 / 状态卡片 / 建议卡片 / 快捷动作链。
 * 让「体」的行动看得见——不再只是干巴巴的文字。
 */

// ─── 行动卡片（它做了什么）────────────────────────────

/** 按工具名前缀归族选图标：执行=bolt / 读写=edit / 查询=search / 通知=bell（未识别归执行）。 */
@Composable
private fun toolFamilyIcon(toolName: String): Painter = when {
    toolName.startsWith("notify") || toolName.contains("remind") || toolName.contains("notice")
        -> painterResource(R.drawable.ic_pan_bell)
    toolName.startsWith("search") || toolName.startsWith("query") || toolName.startsWith("find")
        || toolName.startsWith("list") || toolName.startsWith("get") || toolName.startsWith("read")
        || toolName.contains("memory")
        -> rememberVectorPainter(Icons.Default.Search)
    toolName.startsWith("create_") || toolName.startsWith("edit_") || toolName.startsWith("write_")
        || toolName.startsWith("patch") || toolName.startsWith("scaffold") || toolName.contains("script")
        || toolName.contains("webapp") || toolName.contains("file")
        -> rememberVectorPainter(Icons.Default.Edit)
    else -> painterResource(R.drawable.ic_pan_bolt)
}

/**
 * 行动卡片：一轮任务里真实执行过的工具步（最多 3 条），状态图标 + 标签 + 一行结果摘要；
 * 尾部按工具族挂操作（试运行/查看日志，最多 2 个）。
 * @param steps TOOL 步列表（调用方已 takeLast(3) 裁剪；detail 即 agent.py _brief_result 富摘要）
 * @param actions 操作按钮 (label, onClick)
 */
@Composable
fun AiActionCard(
    steps: List<ChatStep>,
    actions: List<Pair<String, () -> Unit>> = emptyList()
) {
    if (steps.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .contentCardMaterial(RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                toolFamilyIcon(steps.last().toolName),
                contentDescription = null, modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                "执行了 ${steps.size} 个动作",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
        steps.forEach { step ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.Top
            ) {
                when (step.status) {
                    ChatStepStatus.RUNNING -> CircularProgressIndicator(
                        modifier = Modifier.size(13.dp), strokeWidth = 2.dp
                    )
                    ChatStepStatus.DONE -> Icon(
                        Icons.Filled.CheckCircle, contentDescription = null,
                        tint = com.pyassist.ui.theme.StatusColors.success, modifier = Modifier.size(13.dp)
                    )
                    ChatStepStatus.FAILED -> Icon(
                        Icons.Filled.Close, contentDescription = null,
                        tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(13.dp)
                    )
                }
                Column(modifier = Modifier.padding(start = 8.dp).weight(1f)) {
                    Text(
                        step.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (step.status == ChatStepStatus.FAILED) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (step.detail.isNotBlank()) {
                        Text(
                            step.detail,
                            style = MaterialTheme.typography.bodySmall,
                            // ✗ 失败的富摘要用 error 色；成功摘要弱化
                            color = if (step.status == ChatStepStatus.FAILED) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        if (actions.isNotEmpty()) {
            Row(modifier = Modifier.padding(top = 8.dp)) {
                actions.take(2).forEach { (label, onClick) ->
                    TextButton(onClick = onClick) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

// ─── 建议卡片（它建议你做什么）────────────────────────

/**
 * 建议卡片：提案/发现/建议，带采纳/忽略/改天按钮；右上角可挂「全部 N 条 ›」跳收件箱。
 * @param title 建议标题
 * @param detail 建议详情
 * @param createdAt 创建时间戳（epoch 毫秒；>0 时详情区附创建日期行）
 * @param moreCount 收件箱内其余提案数（>0 时右上角出「全部 N 条 ›」）
 * @param onMore 「全部 N 条 ›」点击（跳建议收件箱）
 * @param onAccept 采纳
 * @param onIgnore 忽略
 * @param onLater 改天再说
 */
@Composable
fun AiProposalCard(
    title: String,
    detail: String = "",
    createdAt: Long = 0L,
    moreCount: Int = 0,
    onMore: () -> Unit = {},
    onAccept: () -> Unit = {},
    onIgnore: () -> Unit = {},
    onLater: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .contentCardMaterial(RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(R.drawable.ic_pan_bulb),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary
            )
                Spacer(modifier = Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (moreCount > 0) {
                Text(
                    "全部 $moreCount 条 ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onMore)
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                )
            }
        }
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            if (createdAt > 0L) {
                Text(
                    "创建于 " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                        .format(java.util.Date(createdAt)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Row(modifier = Modifier.padding(top = 10.dp)) {
                TextButton(onClick = onAccept) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("采纳", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(onClick = onIgnore) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("忽略", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(onClick = onLater) {
                    Text("改天再说", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
}

// ─── 快捷动作链（下一步做什么）────────────────────────

/**
 * 快捷动作链：消息下方的一键行动按钮。
 * @param chips 动作 (label, onClick)
 */
@Composable
fun AiActionChips(
    chips: List<Pair<String, () -> Unit>>
) {
    if (chips.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        chips.forEach { (label, onClick) ->
            Box(
                modifier = Modifier
                    .padding(end = 6.dp)
                    .clickable(onClick = onClick)
                    .contentCardMaterial(RoundedCornerShape(16.dp))
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}
