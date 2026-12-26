package com.pyassist.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.AutonomyLedger
import com.pyassist.data.StateStore
import androidx.compose.ui.platform.LocalContext
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自主账本页（S4b）：agent 每一笔自主开销可对账。
 * 四段卡片：每晚 token 开销（近 7 天自绘柱条）/行为指标（近 30 天）/无头任务明细/提案采纳率/技能触发榜
 * （90 天零触发标灰「建议清理」，只标记不自动删）。
 */
@Composable
fun AutonomyLedgerScreen(
    onBack: () -> Unit,
    onOpenActionAudit: () -> Unit,
    viewModel: AutonomyLedgerViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "自主账本",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                ContentCard(onClick = onOpenActionAudit, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("行动审计", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "agent 逐笔写操作留痕 · 复核后一键撤销（停用/归档/回滚）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            "→",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            item { TokenTrendCard(state.days) }
            item { MetricsCard(state.metrics) }
            item { TaskLedgerCard(state.tasks) }
            item { ProposalCard(state.proposals) }
            item { SkillLedgerCard(state.skills) }
            item { EvolutionCard() }
        }
    }
}

// ─── ⑥ 自我进化账（Lab 采纳 + Forge 模型卡；experiments.json / pymodels 直读，best-effort） ───

@Composable
private fun EvolutionCard() {
    val context = LocalContext.current
    val data = remember {
        runCatching {
            val expJson = StateStore.get(context).getJson(
                StateStore.domainExperiments(), StateStore.experimentsFile(context), "[]"
            )
            val adopted = ArrayList<String>()
            val running = ArrayList<String>()
            val arr = org.json.JSONArray(expJson)
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val param = e.optString("param")
                val st = e.optString("status")
                if (st == "adopted") adopted.add("%s → %s（%s）".format(param, e.opt("adopted_value"), e.optString("conclusion")))
                else if (st == "running") running.add("%s：%s vs %s（信号 a%d/b%d）".format(param, e.optJSONObject("arms")?.opt("a"), e.optJSONObject("arms")?.opt("b"), e.optInt("_sa", 0), e.optInt("_sb", 0)))
            }
            val regF = java.io.File(context.filesDir, "pymodels/registry.json")
            val models = ArrayList<String>()
            if (regF.isFile) {
                val reg = org.json.JSONObject(regF.readText())
                reg.keys().forEach { name ->
                    val m = reg.optJSONObject(name) ?: return@forEach
                    models.add("%s v%d · F1 %s · %d 样本".format(name, m.optInt("version"), (m.optJSONObject("metrics") ?: org.json.JSONObject()).opt("f1"), m.optInt("n_samples")))
                }
            }
            Triple(adopted, running, models)
        }.getOrNull()
    }
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("自我进化账", style = MaterialTheme.typography.titleSmall)
            Text(
                "agent 用实验改自己的行为参数（采纳全程留痕可回滚）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            if (data == null || (data.first.isEmpty() && data.second.isEmpty() && data.third.isEmpty())) {
                Text("暂无记录（实验跑完 / 模型上岗后出现）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                data.first.forEach { Text("✓ 已采纳：$it", style = MaterialTheme.typography.bodySmall) }
                data.second.forEach { Text("⏳ 实验中：$it", style = MaterialTheme.typography.bodySmall) }
                data.third.forEach { Text("⚙ 自长模型：$it", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

// ─── ① 每晚 token 开销（近 7 天，Compose 自绘柱条，不引图表库） ───

@Composable
private fun TokenTrendCard(days: List<AutonomyLedger.DayBucket>) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("每晚 token 开销", style = MaterialTheme.typography.titleSmall)
            Text(
                "近 7 天全部 LLM 调用（意图解析/代码生成/agent）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            if (days.all { it.calls == 0 }) {
                EmptyHint("暂无用量记录（首次云端调用后自动统计）")
            } else {
                val maxTokens = remember(days) { days.maxOf { it.tokens }.coerceAtLeast(1L) }
                Row(
                    modifier = Modifier.fillMaxWidth().height(96.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    days.forEachIndexed { i, d ->
                        val isToday = i == days.lastIndex
                        Column(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                fmtTokens(d.tokens),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isToday) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                            Box(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentAlignment = Alignment.BottomCenter
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .fillMaxHeight((d.tokens.toFloat() / maxTokens).coerceIn(0.02f, 1f))
                                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                        .background(
                                            MaterialTheme.colorScheme.primary.copy(
                                                alpha = if (isToday) 1f else 0.55f
                                            )
                                        )
                                )
                            }
                            Text(
                                d.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isToday) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

// ─── ② 行为指标（近 30 天，纯查询计算） ───

@Composable
private fun MetricsCard(m: AutonomyLedger.BehaviorMetrics) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("行为指标", style = MaterialTheme.typography.titleSmall)
            Text(
                "近 30 天无头 + 交互任务（确认接受率为近似口径：白名单预授权不弹窗也计入）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell(
                    "任务完成率", fmtPct(m.completionRate),
                    "${m.tasksSucceeded}/${m.tasksTotal}", Modifier.weight(1f)
                )
                MetricCell(
                    "工具失败率", fmtPct(m.toolFailRate),
                    "${m.toolFail}/${m.toolCalls}", Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell(
                    "确认弹窗接受率", fmtPct(m.confirmAcceptRate),
                    "允${m.confirmAllowed} 拒${m.confirmDenied} 超时${m.confirmTimeout}",
                    Modifier.weight(1f)
                )
                MetricCell(
                    "平均轮次", if (m.avgRounds > 0) "%.1f".format(m.avgRounds) else "—",
                    "工具调用/任务", Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, sub: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.primary)
        Text(sub, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

// ─── ③ 无头任务明细（近 7 天；token 按运行时间窗归属） ───

@Composable
private fun TaskLedgerCard(tasks: List<AutonomyLedger.TaskEntry>) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("无头任务明细", style = MaterialTheme.typography.titleSmall)
            Text(
                "近 7 天反思/目标/定时/实时等自主运行；token 按运行时间窗归属",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            if (tasks.isEmpty()) {
                EmptyHint("近 7 天无自主运行")
            } else {
                tasks.forEach { t -> TaskRow(t) }
            }
        }
    }
}

@Composable
private fun TaskRow(t: AutonomyLedger.TaskEntry) {
    val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                t.sourceLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(8.dp))
            Text(
                timeFmt.format(Date(t.startedAt)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            Text(
                statusLabel(t.status),
                style = MaterialTheme.typography.labelMedium,
                color = if (t.status == "SUCCESS") MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error
            )
        }
        Text(
            "耗时 ${fmtDuration(t.durationMs)} · LLM ${t.llmCalls} 次 · ${fmtTokens(t.tokens)} tokens",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (t.summary.isNotBlank()) {
            Text(
                t.summary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ─── ④ 提案账（提交/采纳/采纳率） ───

@Composable
private fun ProposalCard(p: AutonomyLedger.ProposalLedger) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("提案账", style = MaterialTheme.typography.titleSmall)
            Text(
                "反思等 agent 提交到收件箱的建议（已处理保留近 200 条）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            if (p.submitted == 0) {
                EmptyHint("暂无提案")
            } else {
                Text(
                    "提交 ${p.submitted} · 采纳 ${p.adopted} · 忽略 ${p.ignored} · 待处理 ${p.pending}",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(p.adoptRate)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "采纳率 ${fmtPct(p.adoptRate)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

// ─── ⑤ 技能触发榜（90 天零触发标灰建议清理） ───

@Composable
private fun SkillLedgerCard(skills: List<AutonomyLedger.SkillEntry>) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("技能触发榜", style = MaterialTheme.typography.titleSmall)
            Text(
                "按累计触发次数排序；${AutonomyLedger.STALE_DAYS} 天零触发标灰，建议清理（只标记，不自动删）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            if (skills.isEmpty()) {
                EmptyHint("还没有技能（AI 页可沉淀任务流程为技能）")
            } else {
                skills.forEach { s -> SkillRow(s) }
            }
        }
    }
}

@Composable
private fun SkillRow(s: AutonomyLedger.SkillEntry) {
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .alpha(if (s.stale) 0.45f else 1f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                s.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                if (s.lastUsedAt > 0) "最近触发 ${dateFmt.format(Date(s.lastUsedAt))}" else "从未触发",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (s.stale) {
            Text(
                "建议清理",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            "${s.useCount} 次",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

// ─── 共用 ───

@Composable
private fun EmptyHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 6.dp)
    )
}

private fun fmtPct(v: Float): String = "%d%%".format((v * 100).toInt())

private fun fmtTokens(v: Long): String = when {
    v >= 10000 -> "%.1f万".format(v / 10000.0)
    else -> "$v"
}

private fun fmtDuration(ms: Long): String = when {
    ms >= 60_000 -> "%d分%02d秒".format(ms / 60_000, (ms % 60_000) / 1000)
    else -> "%d秒".format(ms / 1000)
}

private fun statusLabel(status: String): String = when (status) {
    "SUCCESS" -> "成功"
    "FAILED" -> "失败"
    "TIMEOUT" -> "超时"
    "KILLED" -> "被杀"
    "RUNNING" -> "运行中"
    else -> status
}
