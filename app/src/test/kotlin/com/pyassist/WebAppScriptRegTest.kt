package com.pyassist

import com.pyassist.data.ScriptParamExtractor
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.webapp.WebAppScriptSync
import com.pyassist.webapp.WebAppStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebApp 容器脚本登记进脚本库的纯逻辑用例：正文定位/上下文 extras/容器扫描/同步计划幂等/JS 参数轨道。 */
class WebAppScriptRegTest {

    // ─── fileOf：customPath 优先 ───

    @Test
    fun `正文定位 customPath 优先 空则磁盘推断 js 再 py`() {
        val dir = createTempDir()
        val outside = File(createTempDir(), "logic/a.js").apply { parentFile?.mkdirs(); writeText("//") }
        // 登记行：直返容器绝对路径（即使 scripts/{id}.py 也存在）
        File(dir, "7.py").writeText("print(1)")
        assertEquals(outside, ScriptRepository.resolveBody(dir, 7L, outside.absolutePath))
        // 普通脚本：.js 存在即 JS，否则 .py（既有契约不变）
        File(dir, "8.js").writeText("//")
        File(dir, "8.py").writeText("")
        assertEquals(File(dir, "8.js"), ScriptRepository.resolveBody(dir, 8L, ""))
        assertEquals(File(dir, "9.py"), ScriptRepository.resolveBody(dir, 9L, ""))
    }

    // ─── 执行上下文三件套（与 WebAppBridge.runScript 注入同键同值） ───

    @Test
    fun `登记脚本 extras 注入键值与桥注入契约一致`() {
        val filesDir = createTempDir()
        val extras = WebAppStore.contextExtrasIn(
            File(filesDir, "webapps/天气"), File(filesDir, "panel_state"), "天气"
        )
        // 键集合必须等于 WebAppBridge.runScript 注入的三件套（改一边即破 panel.set 状态回流）
        assertEquals(setOf("__panel_id", "__panel_state_dir", "__webapp_dir"), extras.keys)
        assertEquals("webapp_天气", extras["__panel_id"])
        assertEquals(File(filesDir, "panel_state").absolutePath, extras["__panel_state_dir"])
        assertEquals(File(filesDir, "webapps/天气").absolutePath, extras["__webapp_dir"])
        // 覆盖语义（ExecutionBus：contextExtras + 调用方 extras）：调用方已给的键优先
        val merged = extras + mapOf("__panel_id" to "panel_custom")
        assertEquals("panel_custom", merged["__panel_id"])
        assertEquals(extras["__webapp_dir"], merged["__webapp_dir"])
    }

    // ─── 容器扫描 ───

    @Test
    fun `容器扫描只收 py 与 js 跳过 node_modules 与隐藏目录`() {
        val dir = createTempDir()
        File(dir, "index.js").writeText("//")
        File(dir, "py/hello.py").apply { parentFile?.mkdirs(); writeText("print(1)") }
        File(dir, "logic/util.js").apply { parentFile?.mkdirs(); writeText("//") }
        File(dir, "node_modules/pkg/x.js").apply { parentFile?.mkdirs(); writeText("//") }
        File(dir, ".git/y.py").apply { parentFile?.mkdirs(); writeText("") }
        File(dir, "assets/z.py").apply { parentFile?.mkdirs(); writeText("") }   // 非常规目录里的脚本也收
        File(dir, "manifest.json").writeText("{}")
        File(dir, "note.jsx").writeText("")                                       // 非 .py/.js 不收（.jsx 会被误送 :py）
        val files = WebAppScriptSync.scanContainerScripts(dir)
        assertEquals(listOf("assets/z.py", "index.js", "logic/util.js", "py/hello.py"), files.keys.toList())
    }

    // ─── 同步计划（幂等核心） ───

    private fun regRow(appId: String, rel: String, customPath: String): ScriptEntity =
        ScriptEntity(
            id = 1, name = "n", createdAt = 0, updatedAt = 0,
            uuid = WebAppScriptSync.uuidOf(appId, rel),
            language = if (rel.endsWith(".js")) ScriptRepository.LANG_JS else ScriptRepository.LANG_PYTHON,
            webappId = appId, customPath = customPath
        )

    @Test
    fun `首次同步插入登记行且字段契约稳定`() {
        val dir = createTempDir()
        val f = File(dir, "py/hello.py")
        val plan = WebAppScriptSync.planRegistrations(
            appId = "天气", appName = "天气大屏",
            files = mapOf("py/hello.py" to f),
            existing = emptyList(), suppressed = emptySet(), now = 123L
        )
        assertEquals(1, plan.inserts.size)
        assertTrue(plan.updates.isEmpty() && plan.stale.isEmpty())
        val row = plan.inserts[0]
        assertEquals("天气大屏/py/hello.py", row.name)
        assertEquals("webapp:天气大屏", row.folder)
        assertEquals("webapp:天气:py/hello.py", row.uuid)
        assertEquals("天气", row.webappId)
        assertEquals(f.absolutePath, row.customPath)
        assertEquals(ScriptRepository.LANG_PYTHON, row.language)
        assertEquals(123L, row.createdAt)
        assertTrue(row.description.contains("天气大屏"))
        assertTrue(row.exposeName.isEmpty() && !row.starred)   // 默认不暴露不收藏，用户后开
    }

    @Test
    fun `重复同步零写入 幂等`() {
        val dir = createTempDir()
        val f1 = File(dir, "a.py"); val f2 = File(dir, "b.js")
        val files = mapOf("a.py" to f1, "b.js" to f2)
        val first = WebAppScriptSync.planRegistrations("app", "应用", files, emptyList(), emptySet(), 1L)
        assertEquals(2, first.inserts.size)
        assertEquals(ScriptRepository.LANG_JS, first.inserts.first { it.name.endsWith("b.js") }.language)
        // 第二轮：第一轮产物作为 existing → 无插无改无摘
        val second = WebAppScriptSync.planRegistrations("app", "应用", files, first.inserts, emptySet(), 2L)
        assertTrue(second.inserts.isEmpty() && second.updates.isEmpty() && second.stale.isEmpty())
    }

    @Test
    fun `文件消失登记行进 stale 用户改名不被覆盖`() {
        val dir = createTempDir()
        val f = File(dir, "a.py")
        val existing = regRow("app", "a.py", f.absolutePath)
            .copy(name = "用户改的名", folder = "用户挪的夹")
        // 文件还在 → 不摘，且 name/folder 保留用户改动（无 update）
        val keep = WebAppScriptSync.planRegistrations("app", "应用", mapOf("a.py" to f), listOf(existing), emptySet(), 1L)
        assertTrue(keep.inserts.isEmpty() && keep.updates.isEmpty() && keep.stale.isEmpty())
        // 文件消失 → stale（摘登记，不删文件——文件已不在）
        val gone = WebAppScriptSync.planRegistrations("app", "应用", emptyMap(), listOf(existing), emptySet(), 1L)
        assertEquals(listOf(existing), gone.stale)
        // customPath 漂移（容器搬家）→ 纠偏 update，name 不动
        val moved = File(dir, "sub/a.py")
        val drift = WebAppScriptSync.planRegistrations("app", "应用", mapOf("a.py" to moved), listOf(existing), emptySet(), 1L)
        assertEquals(1, drift.updates.size)
        assertEquals(moved.absolutePath, drift.updates[0].customPath)
        assertEquals("用户改的名", drift.updates[0].name)
    }

    @Test
    fun `墓碑抑制插入 不抑制既有行纠偏`() {
        val dir = createTempDir()
        val f = File(dir, "a.py")
        // 用户删过登记行（墓碑=a.py）→ 不再插入
        val plan = WebAppScriptSync.planRegistrations("app", "应用", mapOf("a.py" to f), emptyList(), setOf("a.py"), 1L)
        assertTrue(plan.inserts.isEmpty())
        // 其他文件不受影响
        val g = File(dir, "b.js")
        val plan2 = WebAppScriptSync.planRegistrations("app", "应用",
            mapOf("a.py" to f, "b.js" to g), emptyList(), setOf("a.py"), 1L)
        assertEquals(listOf("应用/b.js"), plan2.inserts.map { it.name })
    }

    // ─── JS 参数轨道（pyassist.param） ───

    @Test
    fun `JS 取参调用提取 key 与默认值类型`() {
        val src = """
            |const city = pyassist.param("city");
            |const days = pyassist.param("days", 3);
            |const ratio = pyassist.param("ratio", 0.5);
            |const debug = pyassist.param("debug", false);
            |const unit = pyassist.param("unit", "C");
            |const dyn = pyassist.param("dyn", someVar);
        """.trimMargin()
        val params = ScriptParamExtractor.extract(src)
        assertEquals(listOf("city", "days", "ratio", "debug", "unit", "dyn"), params.map { it.key })
        fun of(k: String) = params.first { it.key == k }
        assertEquals("str" to null, of("city").type to of("city").default)
        assertEquals("int" to "3", of("days").type to of("days").default)
        assertEquals("float" to "0.5", of("ratio").type to of("ratio").default)
        assertEquals("bool" to "false", of("debug").type to of("debug").default)
        assertEquals("str" to "C", of("unit").type to of("unit").default)
        assertEquals("str" to null, of("dyn").type to of("dyn").default)   // 表达式默认降级
    }

    @Test
    fun `JS 轨道不干扰 Python 轨道 与标注轨道`() {
        val py = """
            |# @param city str label=城市
            |extras = intent_extra()
            |city = extras.get("city", "北京")
            |debug = intent_extra().get("debug", True)
        """.trimMargin()
        val params = ScriptParamExtractor.extract(py)
        assertEquals(2, params.size)
        val city = params.first { it.key == "city" }
        assertEquals("城市", city.label)          // 标注优先
        assertEquals("北京", city.default)        // 推断补 default
        assertEquals("bool" to "true", params.first { it.key == "debug" }.let { it.type to it.default })
        // JS 文件里的 # 行（如注释）不会被误认为标注——PARAM_LINE 要求类型关键字，普通注释自然跳过
        assertTrue(ScriptParamExtractor.extract("// pyassist.param 是取参 API\nprint(1)").isEmpty())
    }
}
