package com.pyassist.ui.settings

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.pyassist.data.LlamaCppCore
import com.pyassist.data.ModelRoutingConfig
import com.pyassist.data.StateStore
import com.pyassist.data.LlamaCppManager
import dagger.hilt.android.EntryPointAccessors
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 算力路由仪表盘数据层（R2 完整版）：把散在四处的运行事实聚合成一张快照——
 * 引擎状态（LlamaCppManager）/ 微模型卡（pymodels/registry.json）/ 实验账（state.db state_kv[experiments]
 * + lab_signals.jsonl）/ 消化健康（state.db state_kv[mind_state,mind_now] + mind_digests.jsonl）/ 路由埋点聚合
 * （dataspace.db routing 空间）/ 生效档位（workspace routing.json）。
 * 全部 best-effort：任一文件缺失/损坏 → 对应区块空态，不拖垮整页。
 * 纯解析函数（parseXxx）宿主可测；snapshot 只做文件读取与组装。
 */
object RoutingDashboard {

    private const val DAY_MS = 86_400_000L

    // ─── 数据模型 ───

    data class FnAgg(val calls: Int, val okRate: Double?, val lastTs: Long)

    data class FnStat(val key: String, val label: String, val tier: String, val isOverride: Boolean,
                      val calls7d: Int, val okRate7d: Double?, val lastTs: Long?)

    data class ModelCard(val name: String, val version: Int, val f1: Double, val accuracy: Double,
                         val nSamples: Int, val trainedAt: Long, val dims: Int)

    data class ExpView(val id: String, val param: String, val status: String,
                       val armA: String, val armB: String, val endsAt: Long,
                       val signalsA: Int, val signalsB: Int,
                       val winner: String?, val conclusion: String, val adoptedValue: String?)

    data class MindHealth(val lastBatch: Long, val lastVia: String?, val llmCoverage: Double?,
                          val badRate: Double?, val quietBatches: Int, val lastDistill: Long,
                          val attentionTop: List<String>)

    data class Snapshot(
        val llamaState: LlamaCppCore.LlamaState?, val llamaModel: String?, val llamaHealthy: Boolean,
        val models: List<ModelCard>,
        val experiments: List<ExpView>,
        val mind: MindHealth?,
        val fns: List<FnStat>
    )

    // ─── 生效档位（workspace routing.json overrides + 屏内基线表） ───

    fun tierOf(overrides: Map<String, String>, key: String, default: String): Pair<String, Boolean> {
        val v = overrides[key]
        return if (v != null) (v to true) else (default to false)
    }

    fun parseOverrides(file: File?): Map<String, String> =
        ModelRoutingConfig.parseOverrides(file)

    // ─── 路由埋点聚合（dataspace.db routing 空间，近 N 天） ───

    data class RawCall(val fn: String, val ts: Long, val ok: Boolean)

    fun aggregateRows(rows: List<RawCall>): Map<String, FnAgg> {
        val calls = HashMap<String, Int>()
        val oks = HashMap<String, Int>()
        val last = HashMap<String, Long>()
        rows.forEach { r ->
            if (r.fn.isEmpty()) return@forEach
            calls[r.fn] = (calls[r.fn] ?: 0) + 1
            if (r.ok) oks[r.fn] = (oks[r.fn] ?: 0) + 1
            if (r.ts >= (last[r.fn] ?: 0)) last[r.fn] = r.ts
        }
        return calls.mapValues { (fn, n) ->
            val okN = oks[fn] ?: 0
            FnAgg(calls = n, okRate = okN.toDouble() / n, lastTs = last[fn] ?: 0L)
        }
    }

    fun aggregateRouting(dbFile: File?, sinceMs: Long): Map<String, FnAgg> {
        if (dbFile == null || !dbFile.isFile) return emptyMap()
        return runCatching {
            val rows = ArrayList<RawCall>()
            val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            db.use {
                val cur = db.rawQuery(
                    "SELECT data, ts FROM entries WHERE space = ? AND ts >= ? ORDER BY ts ASC",
                    arrayOf("routing", sinceMs.toString())
                )
                while (cur.moveToNext()) {
                    val d = runCatching { JSONObject(cur.getString(0)) }.getOrNull() ?: continue
                    rows.add(RawCall(d.optString("fn"), cur.getLong(1), d.optBoolean("ok", true)))
                }
                cur.close()
            }
            aggregateRows(rows)
        }.getOrDefault(emptyMap())
    }

    // ─── 微模型卡（pymodels/registry.json） ───

    fun parseRegistry(file: File?): List<ModelCard> {
        if (file == null || !file.isFile) return emptyList()
        return runCatching {
            val reg = JSONObject(file.readText())
            val out = ArrayList<ModelCard>()
            reg.keys().forEach { name ->
                val m = reg.optJSONObject(name) ?: return@forEach
                val metrics = m.optJSONObject("metrics") ?: JSONObject()
                out.add(ModelCard(
                    name = name,
                    version = m.optInt("version"),
                    f1 = metrics.optDouble("f1", 0.0),
                    accuracy = metrics.optDouble("accuracy", 0.0),
                    nSamples = m.optInt("n_samples"),
                    trainedAt = m.optLong("trained_at"),
                    dims = m.optInt("dims")
                ))
            }
            out.sortedByDescending { it.trainedAt }
        }.getOrDefault(emptyList())
    }

    // ─── 实验账（experiments.json + lab_signals.jsonl 计数） ───

    fun parseExperiments(file: File?, signalsFile: File?): List<ExpView> {
        if (file == null || !file.isFile) return emptyList()
        return parseExperimentsJson(runCatching { file.readText() }.getOrNull(), signalsFile)
    }

    fun parseExperimentsJson(jsonText: String?, signalsFile: File?): List<ExpView> {
        if (jsonText == null) return emptyList()
        val sigCounts = HashMap<String, Pair<Int, Int>>()   // id → (a, b)
        runCatching {
            if (signalsFile != null && signalsFile.isFile) {
                signalsFile.readLines().forEach { line ->
                    runCatching {
                        val s = JSONObject(line)
                        val id = s.optString("id")
                        if (id.isNotEmpty()) {
                            val (a, b) = sigCounts[id] ?: (0 to 0)
                            sigCounts[id] = if (s.optString("arm") == "b") (a to b + 1) else (a + 1 to b)
                        }
                    }
                }
            }
        }
        return runCatching {
            val arr = JSONArray(jsonText)
            (0 until arr.length()).mapNotNull { i ->
                val e = arr.optJSONObject(i) ?: return@mapNotNull null
                val (sa, sb) = sigCounts[e.optString("id")] ?: (0 to 0)
                val result = e.optJSONObject("result")
                ExpView(
                    id = e.optString("id"), param = e.optString("param"),
                    status = e.optString("status"),
                    armA = formatArm(e, "a"), armB = formatArm(e, "b"),
                    endsAt = e.optLong("ends_at"),
                    signalsA = sa, signalsB = sb,
                    winner = result?.optString("winner")?.ifBlank { null },
                    conclusion = result?.optString("conclusion") ?: "",
                    adoptedValue = if (e.optString("status") == "adopted")
                        e.opt("adopted_value")?.toString() else null
                )
            }.sortedByDescending { it.endsAt }
        }.getOrDefault(emptyList())
    }

    private fun formatArm(e: JSONObject, arm: String): String {
        val arms = e.optJSONObject("arms") ?: return "?"
        return arms.opt(arm)?.toString() ?: "?"
    }

    // ─── 消化健康（state.db state_kv[mind_state,mind_now] + mind_digests.jsonl 近 10 批 via 分布） ───

    /** 旧位置文件解析（兼容测试/纯文件场景；现行快照走 state.db 经 [parseMindHealthJson]）。 */
    fun parseMindHealth(home: File): MindHealth? {
        val stateF = File(home, "mind_state.json")
        if (!stateF.isFile) return null
        val stateText = runCatching { stateF.readText() }.getOrNull() ?: return null
        val nowF = File(home, "mind_now.json")
        val nowText = if (nowF.isFile) runCatching { nowF.readText() }.getOrNull() else null
        return parseMindHealthJson(stateText, nowText, File(home, "mind_digests.jsonl"))
    }

    fun parseMindHealthJson(stateText: String?, nowText: String?, digestF: File?): MindHealth? {
        if (stateText == null) return null
        return runCatching {
            val state = JSONObject(stateText)
            val nowObj = if (nowText != null) runCatching { JSONObject(nowText) }.getOrNull() else null
            var llm = 0
            var rule = 0
            if (digestF != null && digestF.isFile) {
                digestF.readLines().takeLast(10).forEach { line ->
                    runCatching {
                        when (JSONObject(line).optString("via")) {
                            "llm" -> llm++
                            else -> rule++
                        }
                    }
                }
            }
            val health = state.optJSONObject("digest_health")
            val recent = health?.optJSONArray("recent")
            var badRate: Double? = null
            if (recent != null && recent.length() >= 4) {
                var bad = 0
                for (i in 0 until recent.length()) if (recent.optInt(i) == 0) bad++
                badRate = bad.toDouble() / recent.length()
            }
            val attention = nowObj?.optJSONArray("attention")
            MindHealth(
                lastBatch = state.optLong("last_batch"),
                lastVia = nowObj?.optString("digest_via"),
                llmCoverage = if (llm + rule > 0) llm.toDouble() / (llm + rule) else null,
                badRate = badRate,
                quietBatches = state.optInt("quiet_batches"),
                lastDistill = state.optLong("last_distill"),
                attentionTop = (1..(attention?.length() ?: 0)).map { attention!!.optString(it - 1) }.take(3)
            )
        }.getOrNull()
    }

    // ─── 快照组装 ───

    fun snapshot(
        llama: LlamaCppManager.LlamaStatus?, filesDir: File, routingFile: File?,
        functions: List<Triple<String, String, String>>
    ): Snapshot {
        val overrides = parseOverrides(routingFile)
        val agg = aggregateRouting(File(filesDir, "dataspace.db"),
            System.currentTimeMillis() - 7 * DAY_MS)
        val fns = functions.map { (key, label, default) ->
            val (tier, isOverride) = tierOf(overrides, key, default)
            val a = agg[key] ?: FnAgg(0, null, 0L)
            FnStat(key, label, tier, isOverride, a.calls, a.okRate, a.lastTs)
        }
        return Snapshot(
            llamaState = llama?.state, llamaModel = llama?.currentModel,
            llamaHealthy = llama?.healthy ?: false,
            models = parseRegistry(File(filesDir, "pymodels/registry.json")),
            experiments = parseExperimentsJson(runCatching {
                StateStore.open(File(filesDir, StateStore.DB_NAME)).getJson(
                    StateStore.domainExperiments(), File(filesDir, "experiments.json"), "[]"
                )
            }.getOrNull(), File(filesDir, "lab_signals.jsonl")),
            mind = runCatching {
                val store = StateStore.open(File(filesDir, StateStore.DB_NAME))
                parseMindHealthJson(
                    store.getJsonIfPresent(StateStore.domainMindState(), File(filesDir, "mind_state.json")),
                    store.getJsonIfPresent(StateStore.domainMindNow(), File(filesDir, "mind_now.json")),
                    File(filesDir, "mind_digests.jsonl")
                )
            }.getOrNull(),
            fns = fns
        )
    }
}
