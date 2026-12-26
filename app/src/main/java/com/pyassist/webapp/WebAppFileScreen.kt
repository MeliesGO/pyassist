package com.pyassist.webapp

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.pyassist.ui.theme.LiquidTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import io.github.rosemoe.sora.widget.CodeEditor
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * WebApp 容器文件编辑器：编辑容器内任意文本文件（index.js/manifest.json/py\/js/…）。
 * 与库脚本编辑器（EditorScreen）解耦——那只绑 Room 脚本；这里按绝对路径直读写，保存即生效。
 * 语法高亮：TextMate（python/javascript），其余扩展名纯文本。
 */

/** TextMate 全局初始化（幂等；与 EditorScreen 的 ensureTextMate 同一份注册表，重复加载会抛，故各自守卫）。 */
private object TextMateOnce {
    @Volatile
    private var done = false

    @Synchronized
    fun ensure(context: android.content.Context) {
        if (done) return
        done = true
        // 与 EditorScreen.ensureTextMate 共用全局注册表：对方已初始化时重复加载会抛，吞掉即可
        try {
            val resolver = AssetsFileResolver(context.assets)
            io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry.getInstance()
                .addFileProvider(resolver)
            ThemeRegistry.getInstance().apply {
                loadTheme(
                    ThemeModel(
                        org.eclipse.tm4e.core.registry.IThemeSource.fromInputStream(
                            io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry.getInstance()
                                .tryGetInputStream("textmate/darcula.json"),
                            "textmate/darcula.json",
                            null
                        ),
                        "darcula"
                    ).apply { isDark = true }
                )
                setTheme("darcula")
            }
            GrammarRegistry.getInstance().loadGrammars("textmate/languages.json")
        } catch (_: Exception) {
        }
    }
}

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebAppFileScreen(appId: String, relPath: String, onBack: () -> Unit) {
    val context = LocalContext.current
    var editor by remember { mutableStateOf<CodeEditor?>(null) }
    var dirty by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    val file = remember(appId, relPath) {
        File(WebAppStore.appDir(context, appId), relPath)
    }

    fun save(): Boolean {
        val ed = editor ?: return true
        return try {
            file.writeText(ed.text.toString())
            dirty = false
            true
        } catch (e: Exception) {
            false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LiquidTopBar(
            title = "$appId / $relPath",
            onBack = { if (save()) onBack() },
            actions = {
                IconButton(onClick = { save() }) {
                    Icon(
                        Icons.Default.Done, contentDescription = "保存",
                        tint = if (dirty) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
        if (loadError != null) {
            Text(
                loadError!!, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp)
            )
            return@Column
        }
        AndroidView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { ctx ->
                TextMateOnce.ensure(ctx)
                CodeEditor(ctx).apply {
                    colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
                    setTextSize(14f)
                    val scope = when (relPath.substringAfterLast('.', "")) {
                        "py" -> "source.python"
                        "js", "jsx", "mjs" -> "source.js"
                        else -> null
                    }
                    if (scope != null) {
                        try {
                            setEditorLanguage(TextMateLanguage.create(scope, true))
                        } catch (_: Exception) {
                        }
                    }
                    if (!file.isFile) {
                        loadError = "文件不存在：$relPath"
                    } else {
                        setText(file.readText())
                    }
                    subscribeEvent(io.github.rosemoe.sora.event.ContentChangeEvent::class.java) { _, _ ->
                        dirty = true
                    }
                }.also { editor = it }
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose { save() }
    }
}

/** 列出容器内可编辑的文本文件（相对路径，排序；跳过二进制与大文件）。 */
fun listEditableFiles(appDir: File): List<String> {
    val textExts = setOf("js", "jsx", "mjs", "py", "json", "html", "css", "md", "txt")
    return appDir.walkTopDown()
        .filter { it.isFile && it.extension.lowercase() in textExts && it.length() < 512 * 1024 }
        .map { it.relativeTo(appDir).path }
        .sorted()
        .toList()
}
