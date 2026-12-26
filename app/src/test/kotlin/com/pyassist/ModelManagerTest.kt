package com.pyassist

import com.pyassist.data.ModelManifest
import com.pyassist.data.ModelQuota
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 小模型舰队军港（M1）纯函数契约：
 * assets/models.json 清单解析（schema/重复 id/未知族名校验）+ 6GB LRU 配额选择策略。
 */
class ModelManagerTest {

    /** 读真实打包的 assets/models.json（单测工作目录 = 模块目录；两种布局兜底，同 TextMateAssetsTest）。 */
    private fun loadManifestText(): String {
        val root = File("src/main/assets").takeIf { it.isDirectory }
            ?: File("app/src/main/assets")
        assertTrue("找不到 assets 目录", root.isDirectory)
        return File(root, "models.json").readText()
    }

    // ─── 清单解析 ───

    @Test
    fun manifest_parsesShippedAssets() {
        val entries = ModelManifest.parse(loadManifestText())
        assertEquals(7, entries.size)
        val families = entries.groupBy { it.family }.mapValues { it.value.size }
        assertEquals(2, families["tts"])
        assertEquals(2, families["asr"])
        assertEquals(2, families["llm"])
        assertEquals(1, families["vlm"])
    }

    @Test
    fun manifest_wiredEntriesHaveDelegatesAndFiles() {
        val entries = ModelManifest.parse(loadManifestText())
        val wired = entries.filter { it.wired }
        assertEquals(4, wired.size)
        wired.forEach { entry ->
            assertTrue("${entry.id} 缺 delegate", entry.delegate.isNotBlank())
            assertTrue("${entry.id} 缺 files", entry.files.isNotEmpty())
            assertTrue("${entry.id} 体积未登记", entry.sizeBytes > 0)
        }
        // 默认 TTS 委派 voice:tts（VoiceModelManager 管辖）
        val tts = entries.first { it.id == "vits-melo-tts-zh_en" }
        assertEquals("voice:tts", tts.delegate)
        // LLM 两条走 llamacpp 预设（fileName 对 LlamaCppCore.MODEL_PRESETS）
        entries.filter { it.family == "llm" }.forEach { entry ->
            assertEquals("llamacpp", entry.delegate)
            assertEquals(1, entry.files.size)
            assertTrue(entry.files[0].path.endsWith(".gguf"))
        }
    }

    @Test
    fun manifest_unwiredEntriesArePlaceholders() {
        val entries = ModelManifest.parse(loadManifestText())
        val unwired = entries.filter { !it.wired }
        assertEquals(3, unwired.size)
        unwired.forEach { entry ->
            assertTrue(entry.files.isEmpty())
            assertEquals("", entry.delegate)
        }
    }

    @Test
    fun manifest_llmSizesMatchLlamaPresets() {
        val entries = ModelManifest.parse(loadManifestText())
        val qwen3 = entries.first { it.id == "qwen3-4b-q4_k_m" }
        val qwen25 = entries.first { it.id == "qwen2.5-3b-instruct-q4_k_m" }
        assertEquals(2497280256L, qwen3.sizeBytes)
        assertEquals(2104932768L, qwen25.sizeBytes)
        // 与 LlamaCppCore 预设表的精确大小一致（下载校验依赖这个数）
        val presets = com.pyassist.data.LlamaCppCore.MODEL_PRESETS.associateBy { it.fileName }
        assertEquals(qwen3.sizeBytes, presets.getValue(qwen3.files[0].path).size)
        assertEquals(qwen25.sizeBytes, presets.getValue(qwen25.files[0].path).size)
    }

    @Test
    fun manifest_duplicateIdRejected() {
        val text = """{"version":1,"models":[
            {"id":"a","family":"tts","display":"A"},
            {"id":"a","family":"asr","display":"B"}]}"""
        assertThrowsIllegalArgument { ModelManifest.parse(text) }
    }

    @Test
    fun manifest_unknownFamilyRejected() {
        val text = """{"version":1,"models":[{"id":"a","family":"embedding","display":"A"}]}"""
        assertThrowsIllegalArgument { ModelManifest.parse(text) }
    }

    @Test
    fun manifest_badJsonRejected() {
        assertThrowsIllegalArgument { ModelManifest.parse("{not json") }
    }

    // ─── 6GB LRU 配额 ───

    @Test
    fun quota_fitsWithinQuota_noEviction() {
        val installed = listOf(
            ModelQuota.Accounted("a", 1L shl 30, 100L),
            ModelQuota.Accounted("b", 1L shl 30, 200L)
        )
        assertFalse(ModelQuota.willExceed(installed.sumOf { it.bytes }, 1L shl 30))
        assertTrue(ModelQuota.evictionCandidates(installed, 1L shl 30).isEmpty())
    }

    @Test
    fun quota_exactFit_noEviction() {
        // 恰好顶到配额线不算超
        val installed = listOf(ModelQuota.Accounted("a", 3L shl 30, 100L))
        assertFalse(ModelQuota.willExceed(3L shl 30, ModelQuota.QUOTA_BYTES - (3L shl 30)))
        assertTrue(ModelQuota.evictionCandidates(installed, ModelQuota.QUOTA_BYTES - (3L shl 30)).isEmpty())
    }

    @Test
    fun quota_exceed_evictsLeastRecentlyUsedFirst() {
        val gb = 1L shl 30
        val installed = listOf(
            ModelQuota.Accounted("new", gb, 300L),
            ModelQuota.Accounted("old", gb, 50L),
            ModelQuota.Accounted("mid", gb, 200L)
        )
        // 再进 5GB：已装 3GB + 5GB = 8GB，需腾出 2GB → 删最旧的 old + mid
        val candidates = ModelQuota.evictionCandidates(installed, 5L * gb)
        assertEquals(listOf("old", "mid"), candidates.map { it.id })
    }

    @Test
    fun quota_exceed_evictsMinimalSet() {
        val gb = 1L shl 30
        val installed = listOf(
            ModelQuota.Accounted("a", 2 * gb, 100L),
            ModelQuota.Accounted("b", gb, 200L),
            ModelQuota.Accounted("c", gb, 300L)
        )
        // 进 3GB：4+3=7GB 超 1GB → 只删一个最旧的 a 就够（2GB ≥ 1GB）
        val candidates = ModelQuota.evictionCandidates(installed, 3L * gb)
        assertEquals(listOf("a"), candidates.map { it.id })
    }

    @Test
    fun quota_neverUsed_isEvictedBeforeUsed() {
        val gb = 1L shl 30
        val installed = listOf(
            ModelQuota.Accounted("used", gb, 500L),
            ModelQuota.Accounted("never", gb, 0L)
        )
        val candidates = ModelQuota.evictionCandidates(installed, 6L * gb)
        assertEquals("never", candidates.first().id)
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("应当抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // 预期
        }
    }
}
