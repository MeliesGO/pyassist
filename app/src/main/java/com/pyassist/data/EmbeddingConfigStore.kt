package com.pyassist.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 云端 embedding 配置（P4）：唯一存储 = filesDir/state.db（domain=embedding_config；:py 侧
 * pyext/embedder 与 Kotlin 侧本类同库读写；旧 filesDir/embedding_config.json 首次读取时幂等导入一次）。
 * 开启后 webapp:/shared: 空间写入/召回路由到语义库（维度=dims）；agent/script: 永远本地哈希。
 */
object EmbeddingConfigStore {
    private const val DEFAULT_DIMS = 1024

    data class Config(
        val enabled: Boolean = false,
        val url: String = "",
        val key: String = "",
        val model: String = "",
        val dims: Int = DEFAULT_DIMS
    ) {
        val valid: Boolean get() = url.isNotBlank() && model.isNotBlank() && dims > 0
    }

    fun load(ctx: Context): Config = runCatching {
        val raw = StateStore.get(ctx).getJson(
            StateStore.domainEmbeddingConfig(), StateStore.embeddingConfigFile(ctx), "{}"
        )
        val o = JSONObject(raw)
        Config(
            enabled = o.optBoolean("enabled"),
            url = o.optString("url").trim(),
            key = o.optString("key"),
            model = o.optString("model").trim(),
            dims = o.optInt("dims", DEFAULT_DIMS).let { if (it > 0) it else DEFAULT_DIMS }
        )
    }.getOrDefault(Config())

    fun save(ctx: Context, cfg: Config) {
        val json = JSONObject()
            .put("enabled", cfg.enabled)
            .put("url", cfg.url)
            .put("key", cfg.key)
            .put("model", cfg.model)
            .put("dims", cfg.dims)
            .toString()
        StateStore.get(ctx).putJson(StateStore.domainEmbeddingConfig(), json)
    }

    /**
     * 测试连接：POST {url}/embeddings 嵌入一条短文本，校验返回并回读真实维度。
     * @return 成功 = Result.success(实际维度)；失败 = 异常（message 带服务端错误摘要）
     */
    suspend fun testConnection(cfg: Config): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = URL(cfg.url.trim().trimEnd('/') + "/embeddings").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("Content-Type", "application/json")
                if (cfg.key.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer " + cfg.key)
                conn.doOutput = true
                val payload = JSONObject().put("model", cfg.model).put("input", org.json.JSONArray().put("测试")).toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.decodeToString() ?: ""
                check(code in 200..299) { "HTTP $code：${body.take(200)}" }
                val data = JSONObject(body).optJSONArray("data")
                val vec = data?.optJSONObject(0)?.optJSONArray("embedding")
                check(vec != null && vec.length() > 0) { "响应缺少 data[0].embedding：${body.take(200)}" }
                vec.length()
            } finally {
                conn.disconnect()
            }
        }
    }
}

/**
 * embedding 后端路由键（pyext.store "embedding_backend" = cloud|local|auto）的 Kotlin 侧读写。
 * 唯一存储 = 工作区根 pyext_store.json（:py 侧 pyext.store 直读；rootOf 与 Python cwd 同源，
 * SAF 兜底根时两侧都回落 files/workspace，天然对齐）。读改写保留其它键，.tmp→rename 原子落盘。
 */
object EmbeddingBackendStore {
    const val KEY = "embedding_backend"
    const val AUTO = "auto"
    const val LOCAL = "local"
    const val CLOUD = "cloud"

    private fun file(ctx: Context): File = File(WorkspaceManager.rootOf(ctx), "pyext_store.json")

    /** 当前后端（非法/缺失 → auto）。 */
    fun load(ctx: Context): String = runCatching {
        when (JSONObject(file(ctx).readText()).optString(KEY)) {
            LOCAL -> LOCAL
            CLOUD -> CLOUD
            else -> AUTO
        }
    }.getOrDefault(AUTO)

    fun save(ctx: Context, backend: String) {
        val f = file(ctx)
        val o = runCatching { JSONObject(f.readText()) }.getOrDefault(JSONObject())
        o.put(KEY, backend)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }
}
