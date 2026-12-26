package com.pyassist

import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import java.io.File
import java.io.FileInputStream
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TextMate 语法资产防线：languages.json 登记的 scope 必须与语法文件内 scopeName 一致。
 * 曾因此不一致（source.javascript vs 文件内 source.js）导致编辑器一打开就
 * IllegalStateException 闪退；本用例在 JVM 上直读真实 assets，同一条崩溃路径提前到 CI 拦截。
 */
class TextMateAssetsTest {

    @Test
    fun `languagesjson 登记的语法全部可加载且 scope 匹配`() {
        // 单测工作目录 = 模块目录（app/）；两种布局兜底
        val root = File("src/main/assets").takeIf { it.isDirectory }
            ?: File("app/src/main/assets")
        assertTrue("找不到 assets 目录", root.isDirectory)
        FileProviderRegistry.getInstance().addFileProvider { path ->
            try {
                FileInputStream(File(root, path))
            } catch (_: Exception) {
                null
            }
        }
        // scope 不一致在这一步直接抛（线上即闪退路径）
        GrammarRegistry.getInstance().loadGrammars("textmate/languages.json")
        assertNotNull(GrammarRegistry.getInstance().findGrammar("source.python"))
        assertNotNull(GrammarRegistry.getInstance().findGrammar("source.js"))
    }
}
