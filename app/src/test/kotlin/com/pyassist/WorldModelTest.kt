package com.pyassist

import com.pyassist.data.WorldModel
import com.pyassist.data.WorldModel.Entity
import com.pyassist.data.WorldModel.Mention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 世界模型纯逻辑单测（空间·足迹·世界模型可视化）：解析/检索/分段/概览/趋势/共现边/弦图布局。 */
class WorldModelTest {

    private fun ent(
        id: String, type: String, name: String,
        state: Map<String, String> = emptyMap(),
        aliases: List<String> = emptyList(), lastSeen: Long = 0L
    ) = Entity(id, type, name, aliases, 0L, lastSeen, state)

    @Test
    fun `aliases 解析正常与坏行降级`() {
        assertEquals(listOf("家", "公司"), WorldModel.parseAliases("""["家","公司"]"""))
        assertEquals(emptyList<String>(), WorldModel.parseAliases("[]"))
        assertEquals(emptyList<String>(), WorldModel.parseAliases(null))
        assertEquals(emptyList<String>(), WorldModel.parseAliases("not json"))
        assertEquals(listOf("a"), WorldModel.parseAliases("""["a",""]"""))
    }

    @Test
    fun `核心指标按类型取主状态键`() {
        assertEquals("分钟" to 120L, WorldModel.primaryMetric(ent("a", "app", "抖音", mapOf("dur_s" to "7200"))))
        assertEquals("到访" to 90L, WorldModel.primaryMetric(ent("p", "place", "家", mapOf("visits" to "90"))))
        assertEquals("消息" to 1750L, WorldModel.primaryMetric(ent("c", "conversation", "LOL", mapOf("msg_count" to "1750"))))
        assertEquals("消息" to 0L, WorldModel.primaryMetric(ent("c", "conversation", "x")))
    }

    @Test
    fun `检索命中名称与别名忽略大小写`() {
        val es = listOf(
            ent("c1", "conversation", "LPL最后的希望"),
            ent("p1", "person", "王震宇", aliases = listOf("老王")),
            ent("a1", "app", "com.tencent.mm")
        )
        assertEquals(listOf("c1"), WorldModel.search(es, "lpl").map { it.id })
        assertEquals(listOf("p1"), WorldModel.search(es, "老王").map { it.id })
        assertEquals(es, WorldModel.search(es, "  "))
        assertTrue(WorldModel.search(es, "不存在").isEmpty())
    }

    @Test
    fun `分段按类型序段内指标降序`() {
        val es = listOf(
            ent("a1", "app", "抖音", mapOf("dur_s" to "600")),
            ent("c1", "conversation", "LOL", mapOf("msg_count" to "100")),
            ent("c2", "conversation", "owo", mapOf("msg_count" to "500")),
            ent("p1", "person", "王震宇", mapOf("msg_count" to "50"))
        )
        val groups = WorldModel.groupByType(es)
        assertEquals(listOf("conversation", "person", "app"), groups.map { it.first })
        assertEquals(listOf("c2", "c1"), groups.first().second.map { it.id })
    }

    @Test
    fun `概览计数与每类Top`() {
        val es = listOf(
            ent("c1", "conversation", "A", mapOf("msg_count" to "10")),
            ent("c2", "conversation", "B", mapOf("msg_count" to "20")),
            ent("c3", "conversation", "C", mapOf("msg_count" to "30")),
            ent("p1", "person", "P", mapOf("msg_count" to "5"))
        )
        val (counts, tops) = WorldModel.overview(es, 2)
        assertEquals(listOf("conversation" to 3, "person" to 1), counts)
        assertEquals(listOf("c3", "c2"), tops.first().second.map { it.id })
    }

    @Test
    fun `活跃趋势按日界桶含零天`() {
        val day = 86_400_000L
        val now = WorldModel.dayStartOf(1_797_900_000_000L) + 12 * 3_600_000L
        val today = WorldModel.dayStartOf(now)
        val ms = listOf(
            Mention("c1", "timeline", today + 1000, "x"),
            Mention("c1", "notify", today + 2000, "y"),
            Mention("p1", "timeline", today - day + 500, "z"),
            Mention("a1", "timeline", today - 10 * day, "old")
        )
        val trend = WorldModel.activityTrend(ms, 3, now)
        assertEquals(3, trend.size)
        assertEquals(today - 2 * day to 0, trend[0])
        assertEquals(today - day to 1, trend[1])
        assertEquals(today to 2, trend[2])
    }

    @Test
    fun `共现边只取社交子集同事件两两聚合`() {
        val es = mapOf(
            "c1" to ent("c1", "conversation", "歌剧院"),
            "p1" to ent("p1", "person", "王震宇"),
            "a1" to ent("a1", "app", "微信"),
            "o1" to ent("o1", "org", "腾讯")
        )
        val ms = listOf(
            // 事件1：会话+人物+应用（应用不进图）
            Mention("c1", "notify", 100L, ""), Mention("p1", "notify", 100L, ""), Mention("a1", "notify", 100L, ""),
            // 事件2：会话+人物（同对再+1）
            Mention("c1", "notify", 200L, ""), Mention("p1", "notify", 200L, ""),
            // 事件3：会话+组织
            Mention("c1", "timeline", 300L, ""), Mention("o1", "timeline", 300L, ""),
            // 事件4：单实体（无边）
            Mention("p1", "timeline", 400L, "")
        )
        val edges = WorldModel.coMentionEdges(ms, es)
        assertEquals(2, edges.size)
        assertEquals("c1" to "p1", edges[0].a to edges[0].b)
        assertEquals(2, edges[0].weight)
        assertEquals(1, edges[1].weight)
    }

    @Test
    fun `弦图布局取度数Top并过滤边到入选节点`() {
        val es = mapOf(
            "c1" to ent("c1", "conversation", "歌剧院"),
            "p1" to ent("p1", "person", "王震宇"),
            "p2" to ent("p2", "person", "路人")
        )
        val edges = listOf(
            WorldModel.GraphEdge("c1", "p1", 5),
            WorldModel.GraphEdge("c1", "p2", 1)
        )
        val g = WorldModel.layoutGraph(edges, es, 2)
        assertEquals(2, g.nodes.size)
        // c1 度数6 最高、p1 度数5 次之 → 入选 c1/p1，p2 落选
        assertEquals(setOf("c1", "p1"), g.nodes.map { it.id }.toSet())
        assertEquals(1, g.edges.size)
        assertEquals("c1" to "p1", g.edges[0].a to g.edges[0].b)
        // 单位圆坐标 ∈[-1,1]
        g.nodes.forEach { assertTrue(it.x in -1f..1f && it.y in -1f..1f) }
    }

    @Test
    fun `空输入布局降级空图`() {
        assertTrue(WorldModel.layoutGraph(emptyList(), emptyMap(), 10).nodes.isEmpty())
        assertTrue(WorldModel.layoutGraph(listOf(WorldModel.GraphEdge("a", "b", 1)), emptyMap(), 0).nodes.isEmpty())
    }
}