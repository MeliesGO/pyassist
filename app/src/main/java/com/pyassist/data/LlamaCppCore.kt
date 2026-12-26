package com.pyassist.data

/**
 * 本地 LLM 托管（llama.cpp 路线）纯逻辑层：二进制下载常量、GGUF 模型预设表、
 * 服务命令拼装、状态机判定。无 Android 依赖，JVM 单测直测。
 * 选 llama.cpp 不选 ollama：官方 arm64 包 1.6GB 太大；llama.cpp 预编译包 ~13MB 且
 * llama-server 自带 OpenAI 兼容端点（/v1），引擎自定义端点机制零改动接入。
 */
object LlamaCppCore {

    // ─── 二进制常量（2026-09-17 GitHub API 实证：最新含 ubuntu arm64 资产的 release = b11011） ───

    /** llama.cpp ubuntu arm64 预编译包（⚠️ 实证格式是 tar.gz 不是 zip；readelf 实证 RUNPATH=$ORIGIN，
     *  平级 .so 免 LD_LIBRARY_PATH；NEEDED libstdc++.so.6 → 安装命令前置 apt 补装）。 */
    const val BINARY_URL =
        "https://github.com/ggml-org/llama.cpp/releases/download/b11011/llama-b11011-bin-ubuntu-arm64.tar.gz"
    const val BINARY_FILE_NAME = "llama-b11011-bin-ubuntu-arm64.tar.gz"
    const val BINARY_SIZE = 13476791L

    /** 二进制落点（rootfs 相对）：55 项平级解压进独立目录（--strip-components=1 剥掉 llama-b11011/ 顶层）。 */
    const val BINARY_DIR_REL = "usr/local/llama"
    const val SERVER_BIN_REL = "$BINARY_DIR_REL/llama-server"

    /** 安装命令（proot 内）：libstdc++ 兜底 + tar 解压 + 清缓存 + 版本自检。 */
    const val INSTALL_CMD =
        "apt-get install -y libstdc++6 && " +
            "mkdir -p /usr/local/llama && " +
            "tar -xzf /tmp/$BINARY_FILE_NAME -C /usr/local/llama --strip-components=1 && " +
            "rm -f /tmp/$BINARY_FILE_NAME && " +
            "/usr/local/llama/llama-server --version"

    /** tar 包在 proot 内的暂存位（host 下载到 rootfs/tmp/ 后 proot 内同名可见）。 */
    const val BINARY_GUEST_TMP = "/tmp/$BINARY_FILE_NAME"

    // ─── 服务常量（CPU 推理：手机无可用 GPU 后端；-t 6 线程；上下文件位见下方设置化说明） ───

    const val SERVER_PORT = 11435
    const val THREADS = 6
    const val HEALTH_URL = "http://127.0.0.1:$SERVER_PORT/health"

    /** 上下文件位（llama-server -c）：prefs 键 [PREF_CTX_SIZE]，三档单选；[sanitizeCtxSize] 负责非法值回落。 */
    const val PREF_CTX_SIZE = "llama_ctx_size"
    const val DEFAULT_CTX_SIZE = 4096
    val CTX_CHOICES = listOf(4096, 6144, 8192)

    /** prefs 读出的原始值合法化：非 4096/6144/8192 一律回落 [DEFAULT_CTX_SIZE]。 */
    fun sanitizeCtxSize(raw: Int): Int = raw.takeIf { it in CTX_CHOICES } ?: DEFAULT_CTX_SIZE

    /** 健康检查失败时降一档（8192→6144→4096）；已在最低档返回 null（无可降空间，如实报错）。 */
    fun lowerCtxSize(cur: Int): Int? = CTX_CHOICES.filter { it < cur }.maxOrNull()

    /** OpenAI 兼容端点（「设为意图解析引擎」写入 OpenAiProfileStore 的 baseUrl）。 */
    const val OPENAI_BASE_URL = "http://127.0.0.1:$SERVER_PORT/v1"

    /** ensureServer 健康轮询预算：llama-server 在模型加载完才回 200（加载中 503 loading），2GB GGUF 给足 120s。 */
    const val HEALTH_BUDGET_MS = 120_000L

    /** 模型目录（rootfs 相对；proot 内 /root/models/llm/）。 */
    const val MODEL_DIR_REL = "root/models/llm"

    /** 「设为意图解析引擎」写入的平台档案固定 id（幂等覆盖，重复设置不堆条目）。 */
    const val LOCAL_PROFILE_ID = "oa_local_llamacpp"

    /** GGUF 模型预设：显示名 + 文件名 + hf-mirror 下载地址 + 精确大小（2026-09-17 x-linked-size 实证）+ 一句话定位。 */
    data class GgufPreset(
        val name: String,
        val fileName: String,
        val url: String,
        val size: Long,
        val hint: String
    )

    val MODEL_PRESETS = listOf(
        GgufPreset(
            "Qwen3 0.6B（轻量·小档）", "Qwen3-0.6B-Q8_0.gguf",
            "https://hf-mirror.com/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
            639446688L, "约 0.6GB · 本地小档常驻（审稿/判定级高频轻任务；2026-10-02 tree API 实证）"
        ),
        GgufPreset(
            "Qwen2.5 3B（均衡首选）", "qwen2.5-3b-instruct-q4_k_m.gguf",
            "https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            2104932768L, "约 2.0GB · 意图解析/对话够用"
        ),
        GgufPreset(
            "Qwen3 4B（更新一代）", "Qwen3-4B-Q4_K_M.gguf",
            "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            2497280256L, "约 2.3GB · 质量更好更吃内存"
        ),
        GgufPreset(
            "Qwen2.5 1.5B（轻量）", "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            1117320736L, "约 1.0GB · 老机/省内存"
        )
    )

    /**
     * 服务启动命令（proot 内，绝对路径二进制；--host 限回环——只给本机引擎/脚本用）。
     * 末尾固定挂 -fa on（FlashAttention，b11011 新 CLI 要求显式值——裸 -fa 会把 -ctk 当其参数）与 -ctk/-ctv q4_0（K/V 各量化到 4bit）：
     * KV q4_0 在 3B/4B 上每 4K 上下文省约 450MB（Qwen3-4B f16 KV≈600MB → q4≈150MB），
     * 这是 8192 档在手机上跑得住的前提；代价是轻微质量损失与长上下文注意力变慢（预期管理）。
     */
    fun serverCommand(modelFileName: String, ctxSize: Int = DEFAULT_CTX_SIZE): String =
        "/usr/local/llama/llama-server --host 127.0.0.1 --port $SERVER_PORT " +
            "-m /root/models/llm/$modelFileName -t $THREADS -c $ctxSize " +
            "-fa on -ctk q4_0 -ctv q4_0"

    /** 托管状态机：未装二进制 → 未选模型 → 已停止 → 运行中（healthy=一次实时探活）。 */
    enum class LlamaState { NO_BINARY, NO_MODEL, STOPPED, RUNNING }

    fun stateOf(binaryInstalled: Boolean, currentModel: String?, healthy: Boolean): LlamaState = when {
        !binaryInstalled -> LlamaState.NO_BINARY
        currentModel == null -> LlamaState.NO_MODEL
        healthy -> LlamaState.RUNNING
        else -> LlamaState.STOPPED
    }
}
