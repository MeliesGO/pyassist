package com.pyassist.trigger.manual

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.theme.PyAssistTheme
import dagger.hilt.android.EntryPointAccessors

/**
 * 添加小组件时的配置页：列出全部脚本，点选后绑定该小组件并返回结果给 launcher。
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class WidgetConfigActivity : ComponentActivity() {

    private lateinit var scriptRepository: ScriptRepository

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scriptRepository = EntryPointAccessors
            .fromApplication(applicationContext, AppEntryPoint::class.java)
            .scriptRepository()
        // 默认结果为取消；用户未选脚本直接退出时 launcher 不放置小组件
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
                WidgetConfigScreen(
                    scriptRepository = scriptRepository,
                    onPick = { script -> onScriptPicked(script) }
                )
            }
        }
    }

    /** 绑定 → 刷新小组件 → RESULT_OK 带回 appWidgetId → 关闭。 */
    private fun onScriptPicked(script: ScriptEntity) {
        ShortcutBindingStore.bindWidget(this, appWidgetId, script.id)
        val mgr = AppWidgetManager.getInstance(this)
        ScriptWidgetProvider.updateAppWidget(this, mgr, appWidgetId)
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        )
        finish()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetConfigScreen(
    scriptRepository: ScriptRepository,
    onPick: (ScriptEntity) -> Unit
) {
    val scripts by produceState(initialValue = emptyList<ScriptEntity>()) {
        scriptRepository.observeAll().collect { value = it }
    }
    Scaffold(
        topBar = { com.pyassist.ui.theme.LiquidTopBar(title = "选择小组件要运行的脚本") }
    ) { padding ->
        if (scripts.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("还没有脚本，请先在 PyAssist 里新建", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
                items(scripts, key = { it.id }) { script ->
                    ListItem(
                        headlineContent = { Text(script.name) },
                        supportingContent = { Text("运行 ${script.runCount} 次") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(script) }
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
