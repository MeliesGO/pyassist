package com.pyassist.ui.common

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.pyassist.ui.theme.StatusChip
import com.pyassist.ui.theme.StatusColors

/** 运行状态英文枚举 → 中文标签（脚本/工作流共用，纯函数可单测）。 */
internal fun runStatusLabel(status: String): String = when (status) {
    "RUNNING" -> "运行中"
    "SUCCESS" -> "成功"
    "FAILED" -> "失败"
    "KILLED" -> "已停止"
    "CANCELED" -> "已停止"
    "TIMEOUT" -> "超时"
    else -> status
}

/** 触发器类型英文枚举 → 中文标签（运行日志/Today 共用）。 */
internal fun triggerTypeLabel(type: String): String = when (type) {
    "MANUAL_RUN" -> "手动运行"
    "MANUAL_SHORTCUT" -> "快捷方式"
    "MANUAL_WIDGET" -> "小组件"
    "MANUAL_TILE" -> "磁贴"
    "MANUAL_SHARE" -> "分享"
    "MANUAL_FLOATING" -> "悬浮球"
    "MANUAL_INTENT" -> "意图"
    "SCHEDULE" -> "定时"
    "EVENT" -> "事件"
    "PY_EVENT" -> "Python 事件"
    "NOTIFICATION" -> "通知"
    "SCENE" -> "场景"
    "HTTP" -> "HTTP"
    "VOICE" -> "语音"
    "TIMEMACHINE" -> "时光机"
    "PROACTIVE" -> "主动"
    "BUTLER" -> "管家"
    "COMPANION" -> "陪伴"
    "FORESIGHT" -> "预见"
    "PURSUIT" -> "追求"
    "REFLECTION" -> "反思"
    "GOAL" -> "目标推进"
    "NIGHTOPS" -> "夜循环"
    "MEMDISTILL" -> "记忆蒸馏"
    "PATTERN_MINING" -> "模式挖掘"
    "WATCHLIST" -> "常驻问答"
    "WATCH" -> "观察"
    "SITUATION" -> "情境"
    "MEMHOOK" -> "记忆钩子"
    "FEEDBACK" -> "反馈"
    "mcp" -> "MCP"
    "manual" -> "手动"
    else -> type
}

/** 运行状态徽标：语义色 StatusChip，全 App 脚本/工作流/日志状态标记统一用本件。 */
@Composable
fun RunStatusChip(status: String, modifier: Modifier = Modifier) {
    val color = when (status) {
        "RUNNING" -> MaterialTheme.colorScheme.primary
        "SUCCESS" -> StatusColors.success
        "FAILED" -> MaterialTheme.colorScheme.error
        else -> StatusColors.warning
    }
    StatusChip(runStatusLabel(status), color, modifier)
}
