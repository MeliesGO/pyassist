package com.pyassist.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * 算力路由配置读写入口（Kotlin 侧）：工作区 routing.json 的 {"overrides": {fn: tier}}。
 * 真相源=文件（用户可手改/随工作区搬），Kotlin 写面仅本类（跨进程锁 routing.json.lock +
 * 唯一临时名原子替换），Python 侧对应唯一写入口 pyext/routing.py；读方共享同一文件。
 */
object ModelRoutingConfig {

    val TIERS = setOf("auto", "cloud", "local_big", "local_small", "micro", "rule")

    /** Kotlin 消费方的基线（与 pyext/routing.DEFAULTS 对应子集——增删双端同步）。 */
    val DEFAULTS = mapOf(
        "reflection" to "local_big",
        "goal_push" to "local_big"
    )

    fun file(ctx: Context): File = File(
        EntryPointAccessorsBridge.root(ctx), "routing.json"
    )

    /** 读 overrides（纯逻辑，JVM 可测）：缺失/损坏 → 空表。 */
    fun parseOverrides(f: File?): Map<String, String> {
        if (f == null || !f.isFile) return emptyMap()
        return runCatching {
            val o = JSONObject(f.readText()).optJSONObject("overrides") ?: JSONObject()
            buildMap { o.keys().forEach { k -> put(k, o.optString(k)) } }
        }.getOrDefault(emptyMap())
    }

    fun tierFor(ctx: Context, fn: String): String {
        val default = DEFAULTS[fn] ?: "cloud"
        return runCatching {
            val overrides = JSONObject(file(ctx).readText()).optJSONObject("overrides") ?: JSONObject()
            val t = overrides.optString(fn)
            if (t in TIERS) t else default
        }.getOrDefault(default)
    }

    /** 写单键覆盖（tier==default 摘除覆盖）；保序读-改-写并保留文件内其它字段。 */
    fun setOverride(ctx: Context, fn: String, tier: String, defaultTier: String) {
        setOverrideIn(file(ctx), fn, tier, defaultTier)
    }

    /** 单写入口实现（纯逻辑，JVM 可测）：跨进程文件锁 + 唯一 tmp 原子替换。 */
    internal fun setOverrideIn(f: File, fn: String, tier: String, defaultTier: String) {
        f.parentFile?.mkdirs()
        val lockFile = File(f.parentFile, "${f.name}.lock")
        RandomAccessFile(lockFile, "rw").channel.use { ch ->
            ch.lock().use {
                val root = if (f.isFile) {
                    runCatching { JSONObject(f.readText()) }.getOrDefault(JSONObject())
                } else JSONObject()
                val overrides = root.optJSONObject("overrides") ?: JSONObject()
                if (tier == defaultTier) overrides.remove(fn) else overrides.put(fn, tier)
                root.put("overrides", overrides)
                val tmp = File(f.parentFile, "${f.name}.${System.nanoTime()}.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(f)) {
                    tmp.delete()
                    throw IllegalStateException("routing.json 替换失败")
                }
            }
        }
    }
}

/** 内部桥：避免 engine→data 反向 import；root 解析复用 WorkspaceManager.rootOf。 */
private object EntryPointAccessorsBridge {
    fun root(ctx: Context): File = com.pyassist.data.WorkspaceManager.rootOf(ctx)
}
