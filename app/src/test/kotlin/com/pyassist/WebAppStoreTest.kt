package com.pyassist

import com.pyassist.webapp.WebAppLoader
import com.pyassist.webapp.WebAppPerms
import com.pyassist.webapp.WebAppStore
import kotlinx.serialization.json.int
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebApp 容器体系 P1 单测：manifest 解析、壳组装（importmap/babel 分支）、权限映射、包名缓存消毒。 */
class WebAppStoreTest {

    @Test
    fun `manifest 解析容忍未知字段且读全声明`() {
        val dir = createTempDir()
        File(dir, "manifest.json").writeText(
            """{"name":"天气大屏","icon":"🌦","entry":"main.jsx","compat":"babel",
               "deps":{"echarts":"5.5.0"},"pip_deps":["requests"],"permissions":["run_script","state"],
               "future_field":{"x":1}}"""
        )
        val m = WebAppStore.readManifest(dir)
        assertEquals("天气大屏", m.name)
        assertEquals("main.jsx", m.entry)
        assertEquals("babel", m.compat)
        assertEquals(mapOf("echarts" to "5.5.0"), m.deps)
        assertEquals(listOf("requests"), m.pipDeps)
        assertEquals(listOf("run_script", "state"), m.permissions)
    }

    @Test
    fun `manifest 缺省值 = htm 模式无依赖无权限`() {
        val dir = createTempDir()
        File(dir, "manifest.json").writeText("""{"name":"空白"}""")
        val m = WebAppStore.readManifest(dir)
        assertEquals("index.js", m.entry)
        assertEquals("htm", m.compat)
        assertTrue(m.deps.isEmpty())
        assertTrue(m.permissions.isEmpty())
    }

    @Test
    fun `壳组装 htm 模式含内核映射与依赖映射`() {
        val html = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t", deps = mapOf("echarts" to "5.5.0")),
            mapOf("echarts" to "echarts@5.5.0.mjs")
        )
        assertTrue(html.contains(""""preact":"/shell/preact.js""""))
        assertTrue(html.contains(""""react":"/shell/preact-compat.js""""))
        // WebApp 2.0 内核映射：应用骨架 appkit + 组件库 ui（/shell/ 拦截器服务子目录，见 WebAppScreen）
        assertTrue(html.contains(""""appkit":"/shell/appkit.js""""))
        assertTrue(html.contains(""""ui":"/shell/ui/index.js""""))
        assertTrue(html.contains(""""echarts":"/pkg/echarts@5.5.0.mjs""""))
        assertTrue(html.contains("import './index.js'"))
        assertFalse(html.contains("text/babel"))
    }

    @Test
    fun `壳组装 babel 模式挂编译器与自定义入口`() {
        val html = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t", entry = "main.jsx", compat = "babel"),
            emptyMap()
        )
        assertTrue(html.contains("text/babel"))
        assertTrue(html.contains("data-presets=\"react\""))
        assertTrue(html.contains("babel-standalone@${WebAppLoader.BABEL_VERSION}.min.js"))
        assertTrue(html.contains("""src="./main.jsx""""))
    }

    @Test
    fun `桥 helper 与页面地址契约稳定`() {
        val html = WebAppLoader.buildShell(WebAppStore.Manifest(name = "t"), emptyMap())
        // 壳 JS 与 WebAppBridge 的方法表契约：改一边必须改另一边
        for (m in listOf("run_script", "get_state", "set_state", "toast", "notify", "get_manifest")) {
            assertTrue("壳 JS 缺方法 $m", html.contains("'$m'"))
        }
        assertEquals("https://webapp.local/app/%E5%A4%A9%E6%B0%94/index.html", WebAppLoader.pageUrl("天气"))
    }

    @Test
    fun `GUI 授权自动补 manifest 声明（幂等且拒收未知权限）`() {
        val dir = createTempDir()
        File(dir, "manifest.json").writeText("""{"name":"t","permissions":["state"]}""")
        assertTrue(WebAppStore.declarePermIn(dir, "toast"))                     // 新增声明
        assertFalse(WebAppStore.declarePermIn(dir, "toast"))                    // 幂等
        assertFalse(WebAppStore.declarePermIn(dir, "exec_shell"))               // 未知权限拒收
        val m = WebAppStore.readManifest(dir)
        assertEquals(listOf("state", "toast"), m.permissions)
        assertEquals("t", m.name)                                               // 其他字段不动
        assertFalse(WebAppStore.declarePermIn(createTempDir(), "state"))        // 无 manifest 零操作
    }

    @Test
    fun `网络白名单匹配语义（未设全禁 星号全放 后缀白名单）`() {
        assertFalse(WebAppStore.hostAllowed("a.com", null))                     // 未声明 = 全禁
        assertTrue(WebAppStore.hostAllowed("a.com", listOf("*")))               // * = 全放行
        assertTrue(WebAppStore.hostAllowed("api.x.com", listOf("x.com")))       // 后缀覆盖子域
        assertTrue(WebAppStore.hostAllowed("x.com", listOf("x.com")))
        assertFalse(WebAppStore.hostAllowed("evilx.com", listOf("x.com")))      // 后缀必须带点防拼接绕过
        assertFalse(WebAppStore.hostAllowed("y.com", listOf("x.com")))
        assertFalse(WebAppStore.hostAllowed("a.com", emptyList()))              // 空表 = 全禁
    }

    @Test
    fun `net_allow 字段 manifest 往返`() {
        val dir = createTempDir()
        WebAppStore.writeManifest(dir, WebAppStore.Manifest(name = "t", netAllow = listOf("api.x.com")))
        assertEquals(listOf("api.x.com"), WebAppStore.readManifest(dir).netAllow)
        WebAppStore.writeManifest(dir, WebAppStore.Manifest(name = "t"))
        assertNull(WebAppStore.readManifest(dir).netAllow)
    }

    @Test
    fun `net_hosts 字段 manifest 往返与缺省空表`() {
        val dir = createTempDir()
        WebAppStore.writeManifest(dir, WebAppStore.Manifest(name = "t", netHosts = listOf("api.x.com", "*.cdn.net")))
        assertEquals(listOf("api.x.com", "*.cdn.net"), WebAppStore.readManifest(dir).netHosts)
        WebAppStore.writeManifest(dir, WebAppStore.Manifest(name = "t"))
        assertTrue(WebAppStore.readManifest(dir).netHosts.isEmpty())   // 缺省 = 空表 = fetch 全拒
    }

    @Test
    fun `fetch polyfill 注入开关（net 批准才注入 白名单烘进页面）`() {
        val m = WebAppStore.Manifest(name = "t")
        // 未批准（netHosts=null）= 不注入：壳里没有 polyfill 痕迹
        val off = WebAppLoader.buildShell(m, emptyMap(), netHosts = null)
        assertFalse(off.contains("__PYASSIST_NET_HOSTS"))
        // 已批准：白名单烘进页面 + window.fetch 包装 + 桥方法存在
        val on = WebAppLoader.buildShell(m, emptyMap(), netHosts = listOf("api.x.com", "*.cdn.net"))
        assertTrue(on.contains("__PYASSIST_NET_HOSTS"))
        assertTrue(on.contains("\\\"api.x.com\\\"") || on.contains("\"api.x.com\""))
        assertTrue(on.contains("window.fetch = function"))
        assertTrue(on.contains("'fetch'"))   // BRIDGE_JS 的 PyAssist.fetch 方法映射（桥契约）
        // 白名单字符消毒：manifest 手写怪字符不许破 script 标签逃逸
        val evil = WebAppLoader.buildShell(m, emptyMap(), netHosts = listOf("</script><script>alert(1)</script>"))
        assertFalse(evil.contains("alert(1)"))
    }

    @Test
    fun `npm 完整性锁 TOFU（登记后校验过 篡改被检出 无锁放行）`() {
        val pkgs = createTempDir()
        val f = File(pkgs, "three@0.180.0.mjs")
        f.writeText("content-a")
        assertTrue(WebAppLoader.PkgLock.verify(pkgs, f.name))                   // 无锁记录 → 放行
        WebAppLoader.PkgLock.record(pkgs, f.name)
        assertTrue(WebAppLoader.PkgLock.verify(pkgs, f.name))                   // 登记后一致 → 放行
        f.writeText("content-b-tampered")
        assertFalse(WebAppLoader.PkgLock.verify(pkgs, f.name))                  // 篡改 → 检出
        assertTrue(WebAppLoader.PkgLock.verify(pkgs, "missing@9.9.9.mjs"))      // 文件不存在 → 放行（下载兜）
    }

    @Test
    fun `npm 依赖下载地址（普通+esm 与子路径直取）`() {
        assertEquals(
            "https://cdn.jsdelivr.net/npm/three@0.180.0/+esm",
            WebAppLoader.depUrl("three", "0.180.0")
        )
        assertEquals(
            "https://cdn.jsdelivr.net/npm/echarts@5.6.0/dist/echarts.esm.min.js",
            WebAppLoader.depUrl("echarts/dist/echarts.esm.min.js", "5.6.0")
        )
        assertEquals(
            "https://cdn.jsdelivr.net/npm/@scope/pkg@1.0.0/dist/x.js",
            WebAppLoader.depUrl("@scope/pkg/dist/x.js", "1.0.0")
        )
    }

    @Test
    fun `npm 二级依赖缓存文件名映射`() {
        assertEquals(
            "zrender@5.6.1__lib__core__WeakMap.js__+esm",
            WebAppLoader.transitiveFileName("/npm/zrender@5.6.1/lib/core/WeakMap.js/+esm")
        )
        assertEquals(
            "echarts@5.6.0__+esm",
            WebAppLoader.transitiveFileName("/npm/echarts@5.6.0/+esm")
        )
    }

    @Test
    fun `置顶标记往返（幂等 坏文件兜底 排序稳定）`() {
        val root = createTempDir()
        assertTrue(WebAppStore.pinnedSetOf(root).isEmpty())                 // 无文件 → 空集
        assertTrue(WebAppStore.setPinnedIn(root, "天气", true))              // 新置顶
        assertFalse(WebAppStore.setPinnedIn(root, "天气", true))             // 幂等
        assertTrue(WebAppStore.setPinnedIn(root, "记账", true))
        assertEquals(setOf("天气", "记账"), WebAppStore.pinnedSetOf(root))
        assertTrue(WebAppStore.setPinnedIn(root, "天气", false))             // 取消
        assertEquals(setOf("记账"), WebAppStore.pinnedSetOf(root))
        File(root, ".pins.json").writeText("{broken")                        // 坏文件 → 空集不炸
        assertTrue(WebAppStore.pinnedSetOf(root).isEmpty())
    }

    @Test
    fun `重命名只改展示名（空名与无容器拒收）`() {
        val dir = createTempDir()
        assertFalse(WebAppStore.renameIn(dir, "x"))                          // 无 manifest 零操作
        WebAppStore.writeManifest(dir, WebAppStore.Manifest(name = "旧名", entry = "index.js"))
        assertFalse(WebAppStore.renameIn(dir, "  "))                         // 空名拒收
        assertFalse(WebAppStore.renameIn(dir, "旧名"))                       // 同名幂等
        assertTrue(WebAppStore.renameIn(dir, "新名"))
        val m = WebAppStore.readManifest(dir)
        assertEquals("新名", m.name)
        assertEquals("index.js", m.entry)                                    // 其他字段不动
    }

    @Test
    fun `result 结构化返回约定（输出末行提取）`() {
        val lines = listOf("普通输出\n", "更多输出\n", "{\"result\": {\"a\": 1}}\n")
        val v = com.pyassist.webapp.WebAppBridge.parseResultLine(lines)!!
        assertEquals(
            1,
            (v as kotlinx.serialization.json.JsonObject)["a"]
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).int }
        )
        // 无约定行 / 坏 JSON / 多行取最后一个
        assertNull(com.pyassist.webapp.WebAppBridge.parseResultLine(listOf("没有约定行")))
        assertNull(com.pyassist.webapp.WebAppBridge.parseResultLine(listOf("{\"result\": 坏json")))
        val multi = listOf("{\"result\": \"first\"}", "x", "{\"result\": \"last\"}")
        assertEquals(
            "last",
            (com.pyassist.webapp.WebAppBridge.parseResultLine(multi)
                    as kotlinx.serialization.json.JsonPrimitive).content
        )
    }

    @Test
    fun `npm 缓存文件名消毒与权限映射`() {        assertEquals("echarts@5.5.0.mjs", WebAppLoader.pkgFileName("echarts", "5.5.0"))
        assertEquals("scope__pkg@1.0.0.mjs", WebAppLoader.pkgFileName("@scope/pkg", "1.0.0"))
        assertEquals(WebAppPerms.RUN_SCRIPT, WebAppPerms.permFor("run_script"))
        assertEquals(WebAppPerms.STATE, WebAppPerms.permFor("get_state"))
        assertEquals(WebAppPerms.STATE, WebAppPerms.permFor("set_state"))
        assertNull(WebAppPerms.permFor("exec_shell"))   // 未知方法 = 无权限映射 = 一律拒绝
        assertTrue(WebAppPerms.ALL.containsAll(listOf("run_script", "state", "notify", "toast")))
        // vdb 权限组：四个方法全映射到 vdb；ALL 含 vdb（授权弹窗/管理 GUI 靠枚举 ALL 自动出现）
        listOf("vdb_remember", "vdb_recall", "vdb_forget", "vdb_stats", "vdb_scan").forEach {
            assertEquals(WebAppPerms.VDB, WebAppPerms.permFor(it))
        }
        assertTrue(WebAppPerms.ALL.contains(WebAppPerms.VDB))
        assertTrue(WebAppPerms.label(WebAppPerms.VDB).isNotBlank())
        // net 权限组：fetch 映射到 net；ALL 含 net（授权弹窗/管理 GUI 靠枚举 ALL 自动出现）
        assertEquals(WebAppPerms.NET, WebAppPerms.permFor("fetch"))
        assertTrue(WebAppPerms.ALL.contains(WebAppPerms.NET))
        assertTrue(WebAppPerms.label(WebAppPerms.NET).isNotBlank())
    }

    // ─── UIKit v2：manifest.theme 声明与壳页主题注入 ───

    @Test
    fun `theme 归一化非法值回落且色相钳位`() {
        val t = WebAppStore.Manifest.Theme(preset = "neon", mode = "always-dark", hue = 999).sanitized()
        assertEquals("glass-dark", t.preset)
        assertEquals("auto", t.mode)
        assertEquals(359, t.hue)
        assertEquals(0, WebAppStore.Manifest.Theme(hue = -5).sanitized().hue)
    }

    @Test
    fun `壳按 theme 注入属性与色相且默认主题不注入`() {
        // 默认（无 theme）：无主题属性，viewport 含键盘收缩参数
        val plain = WebAppLoader.buildShell(WebAppStore.Manifest(name = "t"), emptyMap())
        assertFalse(plain.contains("data-lg-theme"))
        assertTrue(plain.contains("interactive-widget=resizes-content"))
        // glass-dark 也是默认观感：不写属性（:root 即该主题）
        val dark = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t", theme = WebAppStore.Manifest.Theme()),
            emptyMap()
        )
        assertFalse(dark.contains("data-lg-theme"))
        // plain + 钉死深色 + 换品牌色：全量注入
        val themed = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t", theme = WebAppStore.Manifest.Theme(preset = "plain", mode = "dark", hue = 24)),
            emptyMap()
        )
        assertTrue(themed.contains("data-lg-theme=\"plain\""))
        assertTrue(themed.contains("data-lg-mode=\"dark\""))
        assertTrue(themed.contains("--lg-hue:24"))
        // hue=222 缺省不注入色相覆盖；mode=auto 不注入深浅钉死
        val minimal = WebAppLoader.buildShell(
            WebAppStore.Manifest(name = "t", theme = WebAppStore.Manifest.Theme(preset = "warm")),
            emptyMap()
        )
        assertTrue(minimal.contains("data-lg-theme=\"warm\""))
        assertFalse(minimal.contains("data-lg-mode"))
        assertFalse(minimal.contains("--lg-hue:"))
        // manifest 解析容忍 theme 字段
        val dir = createTempDir()
        File(dir, "manifest.json").writeText(
            """{"name":"t","theme":{"preset":"plain","mode":"dark","hue":24}}"""
        )
        val m = WebAppStore.readManifest(dir)
        assertEquals("plain", m.theme?.preset)
        assertEquals(24, m.theme?.hue)
    }
}
