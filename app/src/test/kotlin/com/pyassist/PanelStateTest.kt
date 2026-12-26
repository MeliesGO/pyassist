package com.pyassist

import com.pyassist.ui.panel.BoxNode
import com.pyassist.ui.panel.ButtonNode
import com.pyassist.ui.panel.ColumnNode
import com.pyassist.ui.panel.CompositeCard2
import com.pyassist.ui.panel.CompositeCardValidator
import com.pyassist.ui.panel.PanelScripts
import com.pyassist.ui.panel.PanelSpec2
import com.pyassist.ui.panel.PanelState
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.panel.SectionSpec2
import com.pyassist.ui.panel.StepperNode
import com.pyassist.ui.panel.TextFieldNode
import com.pyassist.ui.panel.ToggleCard2
import com.pyassist.ui.panel.ToggleNode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 面板状态契约与持久化回归（B1/B9/B10/B12 病灶）：
 * isOn 词表、keyOf fallback 优先级、numStr 整数格式、primaryKey/ownsKey、save 坏卡保留。
 */
class PanelStateTest {

    @Test
    fun isOn_acceptsSynonyms() {
        listOf("true", "on", "1", "yes", "TRUE", " On ").forEach {
            assertTrue("「$it」应视为开", PanelState.isOn(it))
        }
        listOf(null, "", "false", "off", "0", "no", "2").forEach {
            assertFalse("「$it」不应视为开", PanelState.isOn(it))
        }
    }

    @Test
    fun keyOf_priority() {
        assertEquals("sk", PanelState.keyOf("sk", "bd", "id"))
        assertEquals("bd", PanelState.keyOf("", "bd", "id"))
        assertEquals("id", PanelState.keyOf(null, " ", "id"))
        assertEquals("", PanelState.keyOf(null, null, null))
    }

    @Test
    fun numStr_integersHaveNoDot() {
        assertEquals("41", PanelState.numStr(41.0f))
        assertEquals("0", PanelState.numStr(0f))
        assertEquals("41.5", PanelState.numStr(41.5f))
    }

    @Test
    fun primaryKey_toggleFollowsUnifiedChain() {
        // B10：stateKey → binding → id（此前 App 内 toggle 用 stateKey→id，widget 用 stateKey→binding→id）
        assertEquals("b", PanelState.primaryKey(ToggleCard2(id = "i", binding = "b")))
        assertEquals("i", PanelState.primaryKey(ToggleCard2(id = "i")))
        assertEquals("s", PanelState.primaryKey(ToggleCard2(id = "i", binding = "b", stateKey = "s")))
    }

    @Test
    fun ownsKey_walksCompositeTree() {
        val card = CompositeCard2(
            id = "c",
            tree = listOf(ColumnNode(children = listOf(ToggleNode(binding = "lamp"))))
        )
        assertTrue(PanelState.ownsKey(card, "lamp"))
        assertFalse(PanelState.ownsKey(card, "other"))
        assertTrue(PanelState.ownsKey(ToggleCard2(id = "t"), "t"))
    }

    @Test
    fun rewriteRefs_walksBoxAndInputNodes() {
        // 组合卡原语树重写回归：box 容器子节点、textfield/stepper 的 script 都要被重写（此前漏掉）
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                BoxNode(children = listOf(ButtonNode(label = "b", script = "s1"))),
                TextFieldNode(label = "t", script = "s2"),
                StepperNode(label = "st", key = "k", script = "s3")
            )
        )
        val spec = PanelSpec2(sections = listOf(SectionSpec2("s", listOf(card))))
        val out = PanelScripts.rewriteRefs(spec, mapOf("s1" to "@u1", "s2" to "@u2", "s3" to "@u3"))
        val tree = (out.sections[0].cards[0] as CompositeCard2).tree
        assertEquals("@u1", ((tree[0] as BoxNode).children[0] as ButtonNode).script)
        assertEquals("@u2", (tree[1] as TextFieldNode).script)
        assertEquals("@u3", (tree[2] as StepperNode).script)
    }

    @Test
    fun compositeValidator_scriptExistenceIsWarningNotError() {
        // 输入中间态回归：脚本不存在 = 软警告（不阻断保存）；空 script 才是硬错误
        val dir = java.nio.file.Files.createTempDirectory("panel-test").toFile()
        try {
            val soft = CompositeCardValidator.check(
                CompositeCard2(id = "c", tree = listOf(ButtonNode(label = "b", script = "不存在.py"))),
                dir.absolutePath
            )
            assertTrue("存在性不得进硬错误", soft.errors.isEmpty())
            assertEquals(1, soft.warnings.size)
            val hard = CompositeCardValidator.check(
                CompositeCard2(id = "c", tree = listOf(ButtonNode(label = "b"))),
                dir.absolutePath
            )
            assertTrue(hard.errors.any { it.contains("缺 script") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun save_preservesBadCards() {
        // B9：persist 全量重写时解析失败的卡原始 JSON 必须插回（按分区名，孤儿进首个分区）
        val spec = PanelSpec2(
            name = "p", icon = "home", columns = 2,
            sections = listOf(SectionSpec2("灯", listOf(ToggleCard2(id = "ok"))))
        )
        val bad = JsonObject(mapOf("type" to JsonPrimitive("future_card"), "id" to JsonPrimitive("x1")))
        val orphan = JsonObject(mapOf("type" to JsonPrimitive("future_card"), "id" to JsonPrimitive("x2")))
        val f = java.io.File.createTempFile("panel", ".json")
        try {
            PanelStore.save(f, spec, mapOf("灯" to listOf(bad), "已删除分区" to listOf(orphan)))
            val text = f.readText()
            assertTrue("坏卡应插回原分区", text.contains("\"x1\""))
            assertTrue("孤儿坏卡应进首个分区", text.contains("\"x2\""))
            assertTrue(text.contains("\"ok\""))
            // 回读：坏卡被宽松解析拦下但好卡仍在
            val loaded = PanelStore.load(f)
            assertEquals(1, loaded.spec.sections[0].cards.size)
        } finally {
            f.delete()
        }
    }

    @Test
    fun compositeValidator_libNamesSuppressFalseWarning() {
        // resolve 兜底对齐回归：裸名命中库脚本不再误报「脚本不存在」
        val dir = java.nio.file.Files.createTempDirectory("panel-test").toFile()
        try {
            val chk = CompositeCardValidator.check(
                CompositeCard2(id = "c", tree = listOf(ButtonNode(label = "b", script = "签到"))),
                dir.absolutePath, libNames = setOf("签到")
            )
            assertTrue(chk.errors.isEmpty())
            assertTrue("库名命中不得警告", chk.warnings.isEmpty())
            // .py 后缀裸名命中库（去后缀匹配）也不警告
            val chk2 = CompositeCardValidator.check(
                CompositeCard2(id = "c", tree = listOf(ButtonNode(label = "b", script = "签到.py"))),
                dir.absolutePath, libNames = setOf("签到")
            )
            assertTrue(chk2.warnings.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun compositeValidator_rangeCrashGuards() {
        // 崩溃级配置拦截：slider min>=max / stepper min>=max / gauge max<=0 / progress max<=0 都是硬错误
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.SliderNode(label = "s", binding = "b", min = 10f, max = 5f),
                com.pyassist.ui.panel.StepperNode(label = "st", key = "k", min = 1f, max = 0f),
                com.pyassist.ui.panel.GaugeNode(key = "g", max = 0f),
                com.pyassist.ui.panel.ProgressNode(key = "p", max = 0f)
            )
        )
        val errs = CompositeCardValidator.check(card).errors
        assertTrue(errs.any { it.contains("slider min") })
        assertTrue(errs.any { it.contains("stepper min") })
        assertTrue(errs.any { it.contains("gauge max") })
        assertTrue(errs.any { it.contains("progress max") })
    }

    @Test
    fun sameBool_synonymEquivalence() {
        // 乐观确认匹配回归：脚本写 Python True（str 后 "True"）/ "on" / "1" 都算确认命中
        assertTrue(PanelState.sameBool("True", "true"))
        assertTrue(PanelState.sameBool("on", "1"))
        assertTrue(PanelState.sameBool("OFF", "false"))
        assertFalse(PanelState.sameBool("true", "false"))
        assertFalse("非布尔词不做语义等价", PanelState.sameBool("42", "42 "))
        assertFalse(PanelState.sameBool("42", "true"))
    }

    @Test
    fun parseNum_rejectsNaN() {
        assertEquals(1.5f, PanelState.parseNum("1.5")!!, 0.001f)
        assertEquals(null, PanelState.parseNum("NaN"))
        assertEquals(null, PanelState.parseNum("abc"))
        assertEquals(null, PanelState.parseNum(null))
    }

    @Test
    fun rewriteRefs_rewritesSources() {
        // 数据源脚本引用重写回归（此前漏掉：迁移删本地 .py 后轮询源静默失效）
        val spec = PanelSpec2(
            sections = listOf(SectionSpec2("s", listOf(ToggleCard2(id = "t", script = "a.py")))),
            sources = listOf(com.pyassist.ui.panel.PanelSource3(id = "src", script = "poll.py"))
        )
        val out = PanelScripts.rewriteRefs(spec, mapOf("a.py" to "@u1", "poll.py" to "@u2"))
        assertEquals("@u1", (out.sections[0].cards[0] as ToggleCard2).script)
        assertEquals("@u2", out.sources[0].script)
    }

    @Test
    fun save_preservesExtraRootFields() {
        // 前向兼容回归：模型不认识的根字段 persist 后仍在
        val spec = PanelSpec2(name = "p", sections = listOf(SectionSpec2("s", listOf(ToggleCard2(id = "ok")))))
        val f = java.io.File.createTempFile("panel", ".json")
        try {
            PanelStore.save(f, spec, extraRoot = mapOf("future_field" to JsonPrimitive("keepme")))
            assertTrue(f.readText().contains("keepme"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun compositeValidator_newPrimitives() {
        // 新原语校验：select 缺 options / link url与panel 双空·双填·缺 scheme / textfield 数字模式 min>max 均为硬错误
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.SelectNode(label = "s", binding = "b"),
                com.pyassist.ui.panel.LinkNode(label = "l1"),
                com.pyassist.ui.panel.LinkNode(label = "l2", url = "https://a", panel = "p"),
                com.pyassist.ui.panel.LinkNode(label = "l3", url = "notaurl"),
                com.pyassist.ui.panel.LinkNode(label = "l4", panel = "../escape"),
                TextFieldNode(label = "t", binding = "b", numeric = true, min = 10f, max = 5f)
            )
        )
        val errs = CompositeCardValidator.check(card).errors
        assertTrue(errs.any { it.contains("select 缺 options") })
        assertTrue(errs.any { it.contains("link 缺 url 或 panel") })
        assertTrue(errs.any { it.contains("只能填一个") })
        assertTrue(errs.any { it.contains("合法链接") })
        assertTrue(errs.any { it.contains("路径分隔符") })
        assertTrue(errs.any { it.contains("textfield min") })
        // 合法形态零硬错误（image src 用 $key 引用不得误报缺 src）
        val ok = CompositeCardValidator.check(
            CompositeCard2(
                id = "c2",
                tree = listOf(
                    com.pyassist.ui.panel.SelectNode(label = "s", binding = "b", options = listOf("A", "B")),
                    com.pyassist.ui.panel.LinkNode(label = "l", url = "https://example.com"),
                    com.pyassist.ui.panel.LinkNode(label = "l2", panel = "smart_home"),
                    com.pyassist.ui.panel.ImageNode(src = "\$snap"),
                    TextFieldNode(label = "t", binding = "b", numeric = true, min = 0f, max = 100f)
                )
            )
        )
        assertTrue("合法新原语不应有硬错误: ${ok.errors}", ok.errors.isEmpty())
    }

    @Test
    fun newPrimitives_stateKeyAndRewriteCovered() {
        // select 的状态键要参与 ownsKey（乐观标错/小组件主键）；select/image 的 script 要参与引用重写
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.SelectNode(binding = "mode", options = listOf("A"), script = "s1"),
                com.pyassist.ui.panel.ImageNode(src = "a.png", script = "s2")
            )
        )
        assertTrue(PanelState.ownsKey(card, "mode"))
        assertFalse(PanelState.ownsKey(card, "other"))
        val spec = PanelSpec2(sections = listOf(SectionSpec2("s", listOf(card))))
        val out = PanelScripts.rewriteRefs(spec, mapOf("s1" to "@u1", "s2" to "@u2"))
        val tree = (out.sections[0].cards[0] as CompositeCard2).tree
        assertEquals("@u1", (tree[0] as com.pyassist.ui.panel.SelectNode).script)
        assertEquals("@u2", (tree[1] as com.pyassist.ui.panel.ImageNode).script)
    }

    @Test
    fun newPrimitives_jsonRoundTrip() {
        // sealed 多态序列化回归：新判别字段 select/link 与 image/textfield 新字段编解码不丢
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.SelectNode(label = "s", options = listOf("A", "B"), stateKey = "m"),
                com.pyassist.ui.panel.LinkNode(label = "l", url = "https://x"),
                com.pyassist.ui.panel.ImageNode(src = "\$snap", script = "cap.py", fixed = mapOf("k" to "v")),
                TextFieldNode(label = "t", numeric = true, min = 1f, max = 9f, unit = "°C")
            )
        )
        val text = PanelStore.json.encodeToString(CompositeCard2.serializer(), card)
        assertTrue(text.contains("\"select\""))
        assertTrue(text.contains("\"link\""))
        val back = PanelStore.json.decodeFromString(CompositeCard2.serializer(), text)
        assertEquals(card, back)
    }

    @Test
    fun compositeValidator_kvListAndSparkline() {
        // kv 缺 keys / list 缺 key / list max<=0 均为硬错误；sparkline key2==key 只出警告
        val bad = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.KvNode(),
                com.pyassist.ui.panel.ListNode(),
                com.pyassist.ui.panel.ListNode(key = "hist", max = 0)
            )
        )
        val errs = CompositeCardValidator.check(bad).errors
        assertTrue(errs.any { it.contains("kv 缺 keys") })
        assertTrue(errs.any { it.contains("list 缺 key") })
        assertTrue(errs.any { it.contains("list max") })
        // 合法 kv+list 零硬错误零警告
        val ok = CompositeCardValidator.check(
            CompositeCard2(
                id = "c2",
                tree = listOf(
                    com.pyassist.ui.panel.KvNode(keys = listOf("温度", "湿度")),
                    com.pyassist.ui.panel.ListNode(key = "hist", max = 5)
                )
            )
        )
        assertTrue("合法 kv/list 不应有硬错误: ${ok.errors}", ok.errors.isEmpty())
        // sparkline key2 与 key 重复 → 警告不阻断
        val dup = CompositeCardValidator.check(
            CompositeCard2(id = "c3", tree = listOf(com.pyassist.ui.panel.SparklineNode(key = "h", key2 = "h")))
        )
        assertTrue(dup.errors.isEmpty())
        assertTrue(dup.warnings.any { it.contains("key2 与 key 重复") })
    }

    @Test
    fun kvListSparkline_jsonRoundTrip() {
        // sealed 多态序列化回归：kv/list 新判别字段与 sparkline 新字段（key2/threshold/labels）编解码不丢
        val card = CompositeCard2(
            id = "c",
            tree = listOf(
                com.pyassist.ui.panel.KvNode(keys = listOf("温度", "湿度")),
                com.pyassist.ui.panel.ListNode(key = "hist", max = 7, empty = "没有记录"),
                com.pyassist.ui.panel.SparklineNode(
                    key = "h", height = 48, color = "secondary",
                    key2 = "h2", threshold = 30f, labels = true
                )
            )
        )
        val text = PanelStore.json.encodeToString(CompositeCard2.serializer(), card)
        assertTrue(text.contains("\"kv\""))
        assertTrue(text.contains("\"list\""))
        assertTrue(text.contains("\"threshold\""))
        val back = PanelStore.json.decodeFromString(CompositeCard2.serializer(), text)
        assertEquals(card, back)
    }

    @Test
    fun webCard_jsonRoundTrip() {
        // web 卡（第三批封闭卡型）：sealed 判别字段 web + url/height 编解码不丢；注册表可识别
        val card = com.pyassist.ui.panel.WebCard2(id = "dash", label = "仪表盘", icon = "globe", url = "http://192.168.1.10:8123", height = 300)
        val spec = PanelSpec2(name = "p", sections = listOf(SectionSpec2("s", listOf(card))))
        val text = PanelStore.json.encodeToString(PanelSpec2.serializer(), spec)
        assertTrue(text.contains("\"web\""))
        val back = PanelStore.json.decodeFromString(PanelSpec2.serializer(), text)
        assertEquals(spec, back)
        assertEquals("web", com.pyassist.ui.panel.CardRegistry.typeOf(back.sections[0].cards[0]))
    }
}
