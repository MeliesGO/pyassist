package com.pyassist.trigger.manual

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.PyAssistTheme
import com.pyassist.ui.theme.ThemeMode
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import java.io.File

/**
 * PROCESS_TEXT 选中文本入口：任意 App 选中文字 → 浮动菜单「PyAssist 处理」→ 底部弹窗选脚本。
 * 脚本经 intent_extra() 拿 {trigger=share, type=text, text, readonly, source=process_text}；
 * 跑完读 result.text 产物（<工作区>/artifacts/outbox/{logId}/_result.txt，旧根兜底），可写（readonly=false）时
 * 「替换原文」经 setResult(RESULT_OK, EXTRA_PROCESS_TEXT) 回写，只读/无文本结果只展示 + 复制。
 * 触发类型复用 MANUAL_SHARE 同族（source 字段区分来源），不落 triggers 表。
 *
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class ProcessTextActivity : ComponentActivity() {

    /** 页面阶段：选脚本 → 运行中 → 出结果。 */
    private sealed interface Phase {
        data object Picking : Phase
        data class Running(val scriptName: String) : Phase
        data class Done(val resultText: String) : Phase
    }

    private lateinit var triggerManager: TriggerManager
    private lateinit var scriptRepository: ScriptRepository
    private lateinit var executionBus: ExecutionBus

    private var phase by mutableStateOf<Phase>(Phase.Picking)
    private var selectedText: String = ""
    private var readOnly: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent
            ?.takeIf { it.action == Intent.ACTION_PROCESS_TEXT }
            ?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (text.isNullOrEmpty()) {
            finish()
            return
        }
        selectedText = text
        readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        triggerManager = entryPoint.triggerManager()
        scriptRepository = entryPoint.scriptRepository()
        executionBus = entryPoint.executionBus()

        setContent {
            val themePrefs = remember {
                applicationContext.getSharedPreferences(ThemeMode.PREFS_NAME, MODE_PRIVATE)
            }
            val darkTheme = when (ThemeMode.fromPrefs(themePrefs)) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            // 透明宿主：不铺极光底，透出下层 App（玻璃组件走无采样层保底材质）
            PyAssistTheme(darkTheme = darkTheme, paintBackground = false) {
                val scripts by produceState(initialValue = emptyList<ScriptEntity>()) {
                    scriptRepository.observeAll().collect { value = it }
                }
                when (val p = phase) {
                    Phase.Picking -> ShareScriptPickerSheet(
                        summary = selectedText,
                        scripts = scripts,
                        onPick = { script -> runScript(script) },
                        onDismiss = { finish() },
                        title = "用脚本处理选中文字"
                    )
                    is Phase.Running -> GlassDialog(
                        onDismissRequest = { finish() },
                        title = { Text("正在运行：${p.scriptName}") },
                        text = {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator()
                                Text("脚本执行中，完成后可回写替换原文")
                            }
                        },
                        confirmButton = { TextButton(onClick = { finish() }) { Text("后台运行") } }
                    )
                    is Phase.Done -> ResultDialog(p.resultText)
                }
            }
        }
    }

    /** 结果对话框：可写时 [复制][关闭][替换原文]，只读时 [复制][关闭]。 */
    @Composable
    private fun ResultDialog(resultText: String) {
        val clipboard = LocalClipboardManager.current
        GlassDialog(
            onDismissRequest = { finish() },
            title = { Text("处理结果") },
            text = {
                Text(
                    resultText,
                    maxLines = 10,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                if (readOnly) {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(resultText))
                        toast("已复制")
                    }) { Text("复制") }
                } else {
                    TextButton(onClick = {
                        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, resultText))
                        finish()
                    }) { Text("替换原文") }
                }
            },
            dismissButton = {
                Row {
                    if (!readOnly) {
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(resultText))
                            toast("已复制")
                        }) { Text("复制") }
                    }
                    TextButton(onClick = { finish() }) { Text("关闭") }
                }
            }
        )
    }

    /**
     * 选定脚本后 fire 并等待终态：订阅 statusEvents 要先于 fire 启动（SharedFlow 无 replay），
     * seen 缓存防"事件先于 logId 回写到达"的竞态丢终态。取消对话框=放弃回写，脚本继续后台跑。
     */
    private fun runScript(script: ScriptEntity) {
        phase = Phase.Running(script.name)
        lifecycleScope.launch {
            val done = CompletableDeferred<String>()
            val seen = HashMap<Long, String>()
            var targetLogId = -1L
            val collector = lifecycleScope.launch {
                executionBus.statusEvents.collect { ev ->
                    seen[ev.logId] = ev.status
                    if (ev.logId == targetLogId) done.complete(ev.status)
                }
            }
            val logId = triggerManager.fire(
                applicationContext,
                script.id,
                TriggerManager.TYPE_MANUAL_SHARE,
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SHARE,
                    "type" to "text",
                    "text" to selectedText,
                    "source" to "process_text",
                    "readonly" to readOnly.toString()
                )
            )
            targetLogId = logId
            seen[logId]?.let { done.complete(it) }
            val status = done.await()
            collector.cancel()
            when (status) {
                LogRepository.STATUS_SUCCESS -> {
                    val resultText = readResultText(logId)
                    if (resultText.isBlank()) {
                        toast("已执行：${script.name}（无文本结果）")
                        finish()
                    } else {
                        phase = Phase.Done(resultText)
                    }
                }
                else -> {
                    toast("执行未成功：$status（详见运行日志）")
                    finish()
                }
            }
        }
    }

    /** 读本次运行的 result.text 产物（outbox/_result.txt，P2 根解析走 ArtifactRoots 新根+旧根兜底，按契约上限 4KB 截断）。 */
    private fun readResultText(logId: Long): String = try {
        val f = com.pyassist.data.ArtifactRoots.resolveFile(
            filesDir, com.pyassist.data.WorkspaceManager.rootOf(applicationContext), logId, "_result.txt"
        )
        if (f == null || !f.isFile) "" else f.readText().take(4096).trim()
    } catch (t: Throwable) {
        android.util.Log.w("ProcessTextActivity", "读取 result.text 失败", t)
        ""
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
}
