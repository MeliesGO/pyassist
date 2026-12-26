package com.pyassist.data

import org.json.JSONArray
import java.util.Calendar

/**
 * 世界模型纯逻辑（空间·足迹·世界模型可视化）：world.db entities/entity_state/entity_mentions
 * 三表解析 + 概览聚合 + 检索 + 共现关系图推导 + 弦图布局。全部纯函数（JVM 单测直测）；
 * IO（world.db 只读 + 重命名短写在 WorldViewModel）。schema 真相源 = pyext/world.py。
 */
object WorldModel {

    const val TYPE_APP = "app"
    const val TYPE_PLACE = "place"
    const val TYPE_CONVERSATION = "conversation"
    const val TYPE_PERSON = "person"
    const val TYPE_ORG = "org"

    /** 社交子集：共现关系图只画这三类（person/conversation/org），app/place 不进图。 */
    val SOCIAL_TYPES = setOf(TYPE_CONVERSATION, TYPE_PERSON, TYPE_ORG)

    /** 目录/概览分段顺序（社交在前，应用/地点在后）。 */
    val TYPE_ORDER = listOf(TYPE_CONVERSATION, TYPE_PERSON, TYPE_ORG, TYPE_APP, TYPE_PLACE)

    /** 类型可读名。 */
    fun typeLabel(type: String): String = when (type) {
        TYPE_CONVERSATION -> "会话"
        TYPE_PERSON -> "人物"
        TYPE_ORG -> "组织"
        TYPE_APP -> "应用"
        TYPE_PLACE -> "地点"
        else -> type
    }

    /** 一个实体（state 为 entity_state 键值镜像）。 */
    data class Entity(
        val id: String, val type: String, val name: String,
        val aliases: List<String>, val firstSeen: Long, val lastSeen: Long,
        val state: Map<String, String>
    )

    /** 一条提及（entity_mentions 行）。 */
    data class Mention(val entityId: String, val space: String, val ts: Long, val brief: String)

    /** aliases JSON 数组解析（坏行/空降级空表）。 */
    fun parseAliases(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /** 核心指标（按类型取主状态键）：返回 (单位, 值)，供目录行/概览 Top 排序展示。 */
    fun primaryMetric(e: Entity): Pair<String, Long> = when (e.type) {
        TYPE_APP -> "分钟" to (e.state["dur_s"]?.toLongOrNull() ?: 0L) / 60
        TYPE_PLACE -> "到访" to (e.state["visits"]?.toLongOrNull() ?: 0L)
        else -> "消息" to (e.state["msg_count"]?.toLongOrNull() ?: 0L)
    }

    /** 检索：名称/别名包含 query（忽略大小写）；空 query 返回全部，保持入参顺序。 */
    fun search(entities: List<Entity>, query: String): List<Entity> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entities
        return entities.filter { e ->
            e.name.lowercase().contains(q) || e.aliases.any { it.lowercase().contains(q) }
        }
    }

    /** 按类型分段（TYPE_ORDER 顺序，缺类型不出段；段内按核心指标降序、同值按最近活跃降序）。 */
    fun groupByType(entities: List<Entity>): List<Pair<String, List<Entity>>> =
        TYPE_ORDER.mapNotNull { type ->
            val rows = entities.filter { it.type == type }
                .sortedWith(
                    compareByDescending<Entity> { primaryMetric(it).second }
                        .thenByDescending { it.lastSeen }
                )
            if (rows.isEmpty()) null else type to rows
        }

    /** 概览：类型计数（TYPE_ORDER 顺序）+ 每类 Top N（核心指标降序）。 */
    fun overview(entities: List<Entity>, topN: Int): Pair<List<Pair<String, Int>>, List<Pair<String, List<Entity>>>> {
        val counts = TYPE_ORDER.mapNotNull { type ->
            val n = entities.count { it.type == type }
            if (n == 0) null else type to n
        }
        val tops = groupByType(entities).map { (type, rows) -> type to rows.take(topN) }
        return counts to tops
    }

    /** 本地当日 0 点。 */
    fun dayStartOf(ms: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** 活跃趋势：近 days 天 mentions 按本地日界桶计数（含零天，dayStart 升序）。 */
    fun activityTrend(mentions: List<Mention>, days: Int, now: Long): List<Pair<Long, Int>> {
        if (days <= 0) return emptyList()
        val today = dayStartOf(now)
        val start = today - (days - 1) * 86_400_000L
        val buckets = HashMap<Long, Int>()
        for (m in mentions) {
            val d = dayStartOf(m.ts)
            if (d in start..today) buckets[d] = (buckets[d] ?: 0) + 1
        }
        return (0 until days).map { i ->
            val d = start + i * 86_400_000L
            d to (buckets[d] ?: 0)
        }
    }

    // ─── 共现关系图（社交子集；边=同 (space,ts) 事件共现，权重=共现次数）───

    /** 图节点（x,y 为单位圆坐标 ∈[-1,1]，绘制时按画布半径缩放）。 */
    data class GraphNode(
        val id: String, val type: String, val name: String,
        val degree: Int, val x: Float, val y: Float
    )

    /** 图边（无序对 a<b，weight=共现次数）。 */
    data class GraphEdge(val a: String, val b: String, val weight: Int)

    data class Graph(val nodes: List<GraphNode>, val edges: List<GraphEdge>)

    /**
     * 共现边推导：同 (space,ts) 出现 ≥2 个社交实体 → 两两无序对 weight+1，跨事件聚合。
     * mentions 无 event_id，(space,ts) 即 backfill 单事件写入键（world.py _mention 同 ts）。
     */
    fun coMentionEdges(mentions: List<Mention>, entities: Map<String, Entity>): List<GraphEdge> {
        val weights = HashMap<Pair<String, String>, Int>()
        mentions.groupBy { it.space to it.ts }.forEach { (_, rows) ->
            val ids = rows.map { it.entityId }.distinct()
                .filter { entities[it]?.type in SOCIAL_TYPES }
            if (ids.size < 2) return@forEach
            for (i in ids.indices) for (j in i + 1 until ids.size) {
                val a = ids[i]; val b = ids[j]
                val key = if (a < b) a to b else b to a
                weights[key] = (weights[key] ?: 0) + 1
            }
        }
        return weights.map { (k, w) -> GraphEdge(k.first, k.second, w) }
            .sortedByDescending { it.weight }
    }

    /**
     * 弦图布局：取加权度数 Top maxNodes 社交实体，按 (类型序, 度数降序) 排列后均匀布在单位圆上
     * （同类型聚簇成扇区）；边过滤到入选节点。确定性布局，无随机/无力模拟，手机轻量。
     */
    fun layoutGraph(edges: List<GraphEdge>, entities: Map<String, Entity>, maxNodes: Int): Graph {
        if (maxNodes <= 0 || edges.isEmpty()) return Graph(emptyList(), emptyList())
        val degree = HashMap<String, Int>()
        for (e in edges) {
            degree[e.a] = (degree[e.a] ?: 0) + e.weight
            degree[e.b] = (degree[e.b] ?: 0) + e.weight
        }
        val typeRank = TYPE_ORDER.withIndex().associate { (i, t) -> t to i }
        val chosen = degree.keys
            .filter { entities[it]?.type in SOCIAL_TYPES }
            .sortedWith(
                compareByDescending<String> { degree[it] ?: 0 }
                    .thenBy { typeRank[entities[it]?.type] ?: 99 }
            )
            .take(maxNodes)
        // 按类型扇区重排（同类型相邻），再均匀布圆
        val ordered = chosen.sortedWith(
            compareBy<String> { typeRank[entities[it]?.type] ?: 99 }
                .thenByDescending { degree[it] ?: 0 }
        )
        val n = ordered.size
        val nodes = ordered.mapIndexed { i, id ->
            val e = entities[id]
            val angle = 2.0 * Math.PI * i / n - Math.PI / 2
            GraphNode(
                id = id, type = e?.type ?: "", name = e?.name ?: id,
                degree = degree[id] ?: 0,
                x = Math.cos(angle).toFloat(), y = Math.sin(angle).toFloat()
            )
        }
        val chosenSet = chosen.toSet()
        val kept = edges.filter { it.a in chosenSet && it.b in chosenSet }
        return Graph(nodes, kept)
    }
}