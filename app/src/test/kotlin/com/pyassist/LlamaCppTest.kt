package com.pyassist

import com.pyassist.data.LlamaCppCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地 LLM 托管（llama.cpp）纯逻辑用例：下载常量护栏 / 预设表 / 服务命令拼装 / 状态机。 */
class LlamaCppTest {

    @Test
    fun `二进制常量 钉死 GitHub API 实证值`() {
        // 2026-09-17 实证：最新含 ubuntu arm64 资产的 release = b11011，格式 tar.gz（非 zip），13,476,791 字节
        assertEquals(
            "https://github.com/ggml-org/llama.cpp/releases/download/b11011/llama-b11011-bin-ubuntu-arm64.tar.gz",
            LlamaCppCore.BINARY_URL
        )
        assertEquals("llama-b11011-bin-ubuntu-arm64.tar.gz", LlamaCppCore.BINARY_FILE_NAME)
        assertEquals(13476791L, LlamaCppCore.BINARY_SIZE)
        assertEquals("usr/local/llama/llama-server", LlamaCppCore.SERVER_BIN_REL)
        // 安装命令：libstdc++ 兜底（NEEDED 实证）+ 剥顶层目录解压 + 版本自检
        assertTrue(LlamaCppCore.INSTALL_CMD.contains("apt-get install -y libstdc++6"))
        assertTrue(LlamaCppCore.INSTALL_CMD.contains("--strip-components=1"))
        assertTrue(LlamaCppCore.INSTALL_CMD.contains("llama-server --version"))
    }

    @Test
    fun `模型预设表 四档 hf-mirror 实证大小`() {
        val presets = LlamaCppCore.MODEL_PRESETS
        assertEquals(4, presets.size)
        // 2026-09-17 x-linked-size 实证；0.6B 为 2026-10-02 tree API 实证
        assertEquals(
            listOf(639446688L, 2104932768L, 2497280256L, 1117320736L),
            presets.map { it.size }
        )
        assertEquals(
            listOf(
                "Qwen3-0.6B-Q8_0.gguf",
                "qwen2.5-3b-instruct-q4_k_m.gguf",
                "Qwen3-4B-Q4_K_M.gguf",
                "qwen2.5-1.5b-instruct-q4_k_m.gguf"
            ),
            presets.map { it.fileName }
        )
        presets.forEach {
            assertTrue(it.url.startsWith("https://hf-mirror.com/Qwen/"))
            assertTrue(it.url.endsWith("/" + it.fileName))
            assertTrue(it.hint.isNotBlank())
        }
    }

    @Test
    fun `服务命令拼装 端口线程上下文钉死 限回环 KV量化与FlashAttention`() {
        val cmd = LlamaCppCore.serverCommand("qwen2.5-3b-instruct-q4_k_m.gguf")
        assertEquals(
            "/usr/local/llama/llama-server --host 127.0.0.1 --port 11435 " +
                "-m /root/models/llm/qwen2.5-3b-instruct-q4_k_m.gguf -t 6 -c 4096 " +
                "-fa on -ctk q4_0 -ctv q4_0",
            cmd
        )
        // 上下文件位参数化：显式档位进 -c，量化旗标恒在 -c 之后
        assertEquals(
            "-c 8192 -fa on -ctk q4_0 -ctv q4_0",
            LlamaCppCore.serverCommand("m.gguf", 8192).substringAfter("-t 6 ")
        )
        assertEquals("http://127.0.0.1:11435/health", LlamaCppCore.HEALTH_URL)
        assertEquals("http://127.0.0.1:11435/v1", LlamaCppCore.OPENAI_BASE_URL)
        assertEquals(120_000L, LlamaCppCore.HEALTH_BUDGET_MS)   // 2GB 模型加载预算
        assertEquals("oa_local_llamacpp", LlamaCppCore.LOCAL_PROFILE_ID)
    }

    @Test
    fun `上下文件位 sanitize 非法值回落默认档`() {
        assertEquals(listOf(4096, 6144, 8192), LlamaCppCore.CTX_CHOICES)
        assertEquals(4096, LlamaCppCore.DEFAULT_CTX_SIZE)
        assertEquals(4096, LlamaCppCore.sanitizeCtxSize(4096))
        assertEquals(6144, LlamaCppCore.sanitizeCtxSize(6144))
        assertEquals(8192, LlamaCppCore.sanitizeCtxSize(8192))
        // 非法值（含 0/负/未在档位的值）一律回落 4096
        assertEquals(4096, LlamaCppCore.sanitizeCtxSize(0))
        assertEquals(4096, LlamaCppCore.sanitizeCtxSize(2048))
        assertEquals(4096, LlamaCppCore.sanitizeCtxSize(12288))
    }

    @Test
    fun `上下文件位 lowerCtxSize 降档链与最低档null`() {
        assertEquals(6144, LlamaCppCore.lowerCtxSize(8192))
        assertEquals(4096, LlamaCppCore.lowerCtxSize(6144))
        assertEquals(null, LlamaCppCore.lowerCtxSize(4096))   // 无可降空间，如实报错
    }

    @Test
    fun `状态机 四态优先级`() {
        assertEquals(
            LlamaCppCore.LlamaState.NO_BINARY,
            LlamaCppCore.stateOf(binaryInstalled = false, currentModel = "m.gguf", healthy = true)
        )
        assertEquals(
            LlamaCppCore.LlamaState.NO_MODEL,
            LlamaCppCore.stateOf(binaryInstalled = true, currentModel = null, healthy = false)
        )
        assertEquals(
            LlamaCppCore.LlamaState.STOPPED,
            LlamaCppCore.stateOf(binaryInstalled = true, currentModel = "m.gguf", healthy = false)
        )
        assertEquals(
            LlamaCppCore.LlamaState.RUNNING,
            LlamaCppCore.stateOf(binaryInstalled = true, currentModel = "m.gguf", healthy = true)
        )
        // healthy 但无模型不算运行（探活命中的是别的实例/残留，状态语义以选择为准）
        assertEquals(
            LlamaCppCore.LlamaState.NO_MODEL,
            LlamaCppCore.stateOf(binaryInstalled = true, currentModel = null, healthy = true)
        )
    }

    @Test
    fun `状态机覆盖 未装二进制时健康也报 NO_BINARY`() {
        assertFalse(LlamaCppCore.stateOf(false, null, false) == LlamaCppCore.LlamaState.RUNNING)
        assertEquals(LlamaCppCore.LlamaState.NO_BINARY, LlamaCppCore.stateOf(false, null, false))
    }
}
