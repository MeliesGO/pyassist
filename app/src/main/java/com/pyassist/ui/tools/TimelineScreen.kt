package com.pyassist.ui.tools

import android.content.Intent
import android.provider.Settings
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
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
 * 时间线页（全量记忆 T）：今天/昨天/前天的数字足迹——App 使用会话、位置轨迹点、通知计数，
 * 按小时分组展示。权限缺口（使用统计/定位）给引导卡；采集器每 15 分钟自动跑，也可手动补采。
 */
@Composable
fun TimelineScreen(
    onBack: () -> Unit,
    viewModel: TimelineViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val dayOffset by viewModel.dayOffset.collectAsState()
    val day by viewModel.day.collectAsState()
    val collecting by viewModel.collecting.collectAsState()

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "时间线",
                onBack = onBack,
                actions = {
                    if (collecting) {
                        CircularProgressIndicator(modifier = Modifier.padding(12.dp).size(22.dp))
                    } else {
                        GlassIconButton(onClick = { viewModel.collectNow() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "立即采集",
                                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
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
            // ─── 权限引导 ───
            if (!viewModel.usageGranted || !viewModel.locationGranted) {
                item {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("让时间线更完整", style = MaterialTheme.typography.titleSmall)
                            if (!viewModel.usageGranted) {
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("· 使用统计：未授权，App 使用会话采不到",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        context.startActivity(
                                            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }) { Text("去授权") }
                                }
                            }
                            if (!viewModel.locationGranted) {
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("· 定位：未授权，轨迹点采不到",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        context.startActivity(
                                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                                .setData(android.net.Uri.parse("package:${context.packageName}"))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }) { Text("去授权") }
                                }
                            }
                        }
                    }
                }
            }

            // ─── 日切换 + 当日概览 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        LiquidSegmented(
                            options = listOf("今天", "昨天", "前天"),
                            selectedIndex = dayOffset.coerceIn(0, 2),
                            onSelect = { viewModel.setOffset(it) }
                        )
                        day?.let { d ->
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "${d.label}：手机使用 ${d.usageMin / 60}h${d.usageMin % 60}m · 通知 ${d.notifyCount} 条 · 轨迹 ${d.locPoints} 点",
                                style = MaterialTheme.typography.titleSmall
                            )
                            if (d.topApps.isNotEmpty()) {
                                Text(
                                    "前三：" + d.topApps.joinToString("、") { "${it.first} ${it.second}min" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // ─── 按小时分组的时间线 ───
            val hours = day?.byHour ?: emptyList()
            if (hours.isEmpty()) {
                item {
                    Text(
                        if (dayOffset == 0) "今天还没有采集到足迹（采集器每 15 分钟跑一轮，可点右上角立即采集）"
                        else "这一天没有足迹记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
            hours.forEach { (hour, entries) ->
                item(key = "h$hour") {
                    Text("%02d:00".format(hour), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp))
                }
                items(entries, key = { "${it.type}_${it.ts}_${it.label}" }) { e ->
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (e.type == "loc") Icons.Default.Place else Icons.Default.Phone,
                                contentDescription = null,
                                tint = if (e.type == "loc") MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(e.label, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(e.detail, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
