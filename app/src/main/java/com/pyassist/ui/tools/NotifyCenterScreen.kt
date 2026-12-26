package com.pyassist.ui.tools

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 通知中心页（F）：今日/近 7 天通知聚合（总量/已静音数）、AI 摘要、高频噪音一键静音、
 * 静音规则管理。数据来自通知监听镜像的 dspace「notify」空间。
 */
@Composable
fun NotifyCenterScreen(
    onBack: () -> Unit,
    viewModel: NotifyCenterViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val rangeDays by viewModel.rangeDays.collectAsState()
    val pkgStats by viewModel.pkgStats.collectAsState()
    val hotTitles by viewModel.hotTitles.collectAsState()
    val rules by viewModel.rules.collectAsState()
    val summary by viewModel.summary.collectAsState()
    val summarizing by viewModel.summarizing.collectAsState()
    val total by viewModel.total.collectAsState()
    val mutedTotal by viewModel.mutedTotal.collectAsState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "通知中心",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.reload() }) {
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
                bottom = 16.dp + com.pyassist.ui.theme.LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!viewModel.listenerEnabled) {
                item {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("通知监听未授权", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "授权后这里才能聚合通知。去 设置→权限 开启通知监听",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = {
                                context.startActivity(
                                    Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }) { Text("去授权") }
                        }
                    }
                }
            }

            // ─── 概览 + AI 摘要 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        LiquidSegmented(
                            options = listOf("今天", "近 7 天"),
                            selectedIndex = if (rangeDays == 1) 0 else 1,
                            onSelect = { viewModel.setRange(if (it == 0) 1 else 7) }
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "共 $total 条通知" + if (mutedTotal > 0) "，已静音拦截 $mutedTotal 条" else "",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(Modifier.height(8.dp))
                        if (summarizing) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("AI 正在读通知并写摘要（约一分钟）…", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            TextButton(onClick = { viewModel.summarize() }) {
                                Text(if (summary == null) "让 AI 总结这段时间的通知" else "重新总结")
                            }
                        }
                        summary?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            // ─── 高频噪音（一键静音） ───
            if (hotTitles.isNotEmpty()) {
                item {
                    Text("高频通知（≥3 次）", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp))
                }
                items(hotTitles, key = { it.pkg + it.title }) { hot ->
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(hot.title, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${hot.pkg} · ${hot.count} 次",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (hot.muted) {
                                Text("已静音", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            } else {
                                TextButton(onClick = { viewModel.mute(hot.pkg, hot.title) }) {
                                    Text("静音")
                                }
                            }
                        }
                    }
                }
            }

            // ─── 应用聚合 ───
            if (pkgStats.isNotEmpty()) {
                item {
                    Text("按应用", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp))
                }
                items(pkgStats, key = { it.pkg }) { stat ->
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stat.pkg, style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${stat.count} 条" + if (stat.mutedCount > 0) "（${stat.mutedCount} 已静音）" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            stat.topTitles.forEach { (title, count) ->
                                Text("$title ×$count", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            // ─── 静音规则 ───
            item {
                Text("静音规则", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 4.dp))
            }
            if (rules.isEmpty()) {
                item {
                    Text("暂无规则。命中规则的通知会被立即撤下（记录仍保留在这里可回溯）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp))
                }
            }
            items(rules, key = { it.id }) { rule ->
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.keyword.ifBlank { "（整包静音）" },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(rule.pkg, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Switch(
                            checked = rule.enabled,
                            onCheckedChange = { viewModel.toggleRule(rule.id, it) }
                        )
                        IconButton(onClick = { viewModel.removeRule(rule.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "删除规则",
                                tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
