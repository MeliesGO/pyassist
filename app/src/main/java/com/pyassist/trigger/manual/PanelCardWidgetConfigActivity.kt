package com.pyassist.trigger.manual

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.theme.PyAssistTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 面板 4.0 R4 卡级小组件配置页：两步选择——先选面板，再选面板里的一张卡；
 * 选定即绑定（panel 路径 + 卡 id）并刷新小组件返回 launcher。
 */
class PanelCardWidgetConfigActivity : ComponentActivity() {

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)
        appWidgetId = intent?.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        setContent {
            PyAssistTheme {
                PanelCardConfigScreen(
                    onPicked = { panelFile, cardId ->
                        PanelCardWidgetProvider.bind(this, appWidgetId, panelFile.absolutePath, cardId)
                        // 绑定后刷新本实例（内部切 IO，不走 onUpdate 主线程路径）
                        PanelCardWidgetProvider.refreshOne(this, appWidgetId)
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        )
                        finish()
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PanelCardConfigScreen(onPicked: (File, String) -> Unit) {
    var selectedPanel by remember { mutableStateOf<Pair<String, File>?>(null) }  // (名, panel.json)
    val appCtx = androidx.compose.ui.platform.LocalContext.current.applicationContext

    // 面板清单（与列表页同一扫描入口：`<ws>/panels` 新根 + 旧根合并）；读盘，切 IO 线程
    val panels = produceState(initialValue = emptyList<Triple<String, String, File>>()) {
        value = withContext(Dispatchers.IO) {
            try {
                com.pyassist.ui.panel.PanelDirs.scan(appCtx)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    // 选定面板后的卡清单；PanelStore.load 读盘，切 IO 线程
    val cards = produceState(
        initialValue = emptyList<Pair<String, String>>(),
        selectedPanel
    ) {
        val f = selectedPanel?.second ?: return@produceState
        value = withContext(Dispatchers.IO) {
            try {
                PanelStore.load(f).sections.asSequence()
                    .flatMap { s -> s.cards.asSequence() }
                    .mapNotNull { cr -> cr.card?.let { it.id to (it.label.ifBlank { it.id }) } }
                    .filter { it.first.isNotBlank() }
                    .toList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    Scaffold(topBar = {
        com.pyassist.ui.theme.LiquidTopBar(
            title = if (selectedPanel == null) "选择面板" else "选择卡片"
        )
    }) { padding ->
        if (panels.value.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("还没有面板，请先创建", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            if (selectedPanel != null) {
                item {
                    Text(
                        "← 返回重选面板（点顶部标题）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
            }
            if (selectedPanel == null) {
                items(panels.value, key = { it.third.absolutePath }) { (name, icon, file) ->
                    ListItem(
                        headlineContent = { Text(name) },
                        supportingContent = { Text(file.parentFile?.name ?: "") },
                        modifier = Modifier.fillMaxWidth().clickable {
                            selectedPanel = name to file
                        }
                    )
                }
            } else {
                item {
                    Row(
                        Modifier.fillMaxWidth().clickable { selectedPanel = null }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("「${selectedPanel!!.first}」", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.size(6.dp))
                        Text("（点此重选面板）", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val seen = mutableSetOf<String>()
                items(cards.value.filter { seen.add(it.first) }, key = { it.first }) { (cid, label) ->
                    ListItem(
                        headlineContent = { Text(label) },
                        supportingContent = { Text("id: $cid") },
                        modifier = Modifier.fillMaxWidth().clickable {
                            onPicked(selectedPanel!!.second, cid)
                        }
                    )
                }
                if (cards.value.isEmpty()) {
                    item {
                        Text("该面板没有带 id 的卡片", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp))
                    }
                }
            }
        }
    }
}
