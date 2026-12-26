package com.pyassist

import com.pyassist.data.DockerImageCore
import com.pyassist.data.PluginCore
import com.pyassist.data.ServiceSupervisorCore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * PluginCore（manifest 解析/权限枚举/命名前缀/版本比较/.pypack 打包/六面校验/登记表）用例。
 * 契约向量 tools/tests/vectors/plugin_manifest.json 同文件驱动——改动必须同步双端。
 */
class PluginCoreTest {

    private fun vec(): JSONObject {
        val f = File("../tools/tests/vectors/plugin_manifest.json")
        assertTrue("契约向量文件不存在：${f.absolutePath}", f.isFile)
        return JSONObject(f.readText())
    }

    // ─── pluginId 形态（向量） ───

    @Test
    fun idFormMatchesVector() {
        val cases = vec().getJSONArray("id_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val ok = c.getBoolean("ok")
            val err = PluginCore.validateId(id)
            if (ok) assertNull("id「$id」应合法（${c.optString("why")}）", err)
            else assertNotNull("id「$id」应非法（${c.optString("why")}）", err)
        }
    }

    // ─── 版本比较（向量） ───

    @Test
    fun versionCompareMatchesVector() {
        val cases = vec().getJSONArray("version_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val a = c.getString("a")
            val b = c.getString("b")
            val cmp = c.getInt("cmp")
            val actual = PluginCore.compareVersion(a, b).let { if (it < 0) -1 else if (it > 0) 1 else 0 }
            assertEquals("$a vs $b（${c.optString("why")}）", cmp, actual)
        }
    }

    @Test
    fun versionInvalidForms() {
        val arr = vec().getJSONArray("version_invalid")
        for (i in 0 until arr.length()) {
            val v = arr.getString(i)
            try {
                PluginCore.compareVersion(v, "0.0.0")
                fail("版本「$v」应非法")
            } catch (_: IllegalArgumentException) {
                // 预期
            }
        }
    }

    @Test
    fun isUpgradeSemantics() {
        assertTrue(PluginCore.isUpgrade("1.0.0", "1.0.1"))
        assertTrue(PluginCore.isUpgrade("1.9.9", "2.0.0"))
        assertFalse(PluginCore.isUpgrade("1.0.1", "1.0.1"))
        assertFalse(PluginCore.isUpgrade("2.0.0", "1.9.9"))
    }

    // ─── 命名前缀 ───

    @Test
    fun prefixMatchesVector() {
        val cases = vec().getJSONArray("prefix_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val pid = c.getString("pluginId")
            assertEquals(c.getString("qualified"), PluginCore.qualifiedName(pid, c.getString("base")))
            assertEquals(c.getBoolean("owned_other"), PluginCore.isOwnedName(pid, c.getString("other")))
        }
    }

    @Test
    fun serviceKeyNameIsNameRegexSafe() {
        // 服务名键不得含 `·`，且过 ServiceSupervisorCore.NAME_REGEX（≤32 位字母/数字/_/-）
        val k = PluginCore.serviceKeyName("n8n-board", "n8n")
        assertEquals("n8n-board-n8n", k)
        assertTrue(ServiceSupervisorCore.NAME_REGEX.matches(k))
        // 已带前缀不双写
        assertEquals("n8n-board-n8n", PluginCore.serviceKeyName("n8n-board", "n8n-board-n8n"))
        // 超长截断到 32
        val long = PluginCore.serviceKeyName("a".repeat(48), "svc")
        assertEquals(32, long.length)
        assertTrue(ServiceSupervisorCore.NAME_REGEX.matches(long))
        assertTrue(PluginCore.isOwnedServiceName("n8n-board", "n8n-board-n8n"))
        assertFalse(PluginCore.isOwnedServiceName("n8n-board", "other-n8n"))
    }

    // ─── 权限枚举 ───

    @Test
    fun permissionWiresMatchVector() {
        val wires = vec().getJSONArray("permissions")
        assertEquals(wires.length(), PluginCore.PluginPerm.entries.size)
        for (i in 0 until wires.length()) {
            val w = wires.getString(i)
            assertNotNull("向量权限「$w」须在枚举中", PluginCore.PluginPerm.of(w))
            assertEquals(w, PluginCore.PluginPerm.entries[i].wire)
        }
    }

    @Test
    fun permissionParseRejectsUnknown() {
        val (list, err) = PluginCore.PluginPerm.parseAll(JSONArray("""["a11y","root"]"""))
        assertNotNull(err)
        assertTrue(list.isEmpty())
        val (ok, err2) = PluginCore.PluginPerm.parseAll(JSONArray("""["a11y","net","a11y"]"""))
        assertNull(err2)
        assertEquals(2, ok.size) // 去重
        val (empty, err3) = PluginCore.PluginPerm.parseAll(null)
        assertNull(err3)
        assertTrue(empty.isEmpty())
    }

    // ─── manifest 解析/校验（向量） ───

    @Test
    fun manifestValidParses() {
        val m = PluginCore.parseManifest(vec().getJSONObject("manifest_valid").toString())
        assertEquals("n8n-board", m.id)
        assertEquals("1.0.0", m.version)
        assertEquals(27, m.minApp)
        assertEquals(4, m.permissions.size)
        assertEquals(1, m.services.size)
        assertEquals("docker", m.services[0].kind)
        assertEquals("mcp.json", m.mcpFile)
        assertEquals("webapp", m.webapp)
        assertEquals(1, m.triggers.size)
        assertEquals(1, m.scripts.size)
        assertEquals("persona.json", m.persona)
        assertEquals("data", m.dataDir)
        assertFalse(m.isEmptyFaces)
        assertEquals(setOf("docker", "net", "files", "notify"), m.permWires())
    }

    @Test
    fun manifestMinimalIsEmptyFaces() {
        val m = PluginCore.parseManifest(vec().getJSONObject("manifest_minimal").toString())
        assertEquals("pure-persona", m.id)
        assertTrue(m.isEmptyFaces)
        assertTrue(m.permissions.isEmpty())
    }

    @Test
    fun manifestInvalidCasesMatchVector() {
        val base = vec().getJSONObject("manifest_valid")
        val cases = vec().getJSONArray("manifest_invalid_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val o = JSONObject(base.toString())
            if (c.has("patch_id")) o.put("id", c.getString("patch_id"))
            if (c.has("patch_name")) o.put("name", c.getString("patch_name"))
            if (c.has("patch_version")) o.put("version", c.getString("patch_version"))
            if (c.has("patch_permissions")) o.put("permissions", c.getJSONArray("patch_permissions"))
            if (c.has("patch_minApp")) o.put("minApp", c.getInt("patch_minApp"))
            if (c.has("patch_scripts")) o.put("scripts", c.getJSONArray("patch_scripts"))
            if (c.has("patch_services_file")) {
                o.put("services", JSONArray().put(
                    JSONObject()
                        .put("file", c.getString("patch_services_file"))
                        .put("kind", c.getString("patch_services_kind"))
                ))
            }
            val err = PluginCore.validateManifest(o.toString())
            assertNotNull("用例「${c.getString("why")}」应报错", err)
            assertTrue("用例「${c.getString("why")}」错误应含「${c.getString("err_contains")}」，实为：$err",
                err!!.contains(c.getString("err_contains")))
        }
    }

    @Test
    fun manifestRejectsBadJson() {
        assertNotNull(PluginCore.validateManifest("not json"))
        assertNotNull(PluginCore.validateManifest("{"))
    }

    // ─── 安全相对路径 ───

    @Test
    fun safeRelPathMatchesVector() {
        val cases = vec().getJSONArray("safe_rel_path")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.getString("p"), c.getBoolean("ok"), PluginCore.isSafeRelPath(c.getString("p")))
        }
    }

    // ─── MCP 形态 ───

    @Test
    fun mcpJsonMatchesVector() {
        val cases = vec().getJSONArray("mcp_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val body = JSONObject().put("name", c.getString("name")).put("url", c.getString("url")).toString()
            val err = PluginCore.validateMcpJson(body)
            if (c.getBoolean("ok")) assertNull("MCP「${c.getString("name")}」应合法", err)
            else assertNotNull("MCP「${c.getString("name")}」应非法（${c.optString("why")}）", err)
        }
    }

    // ─── 打包命名 ───

    @Test
    fun packNameMatchesVector() {
        val cases = vec().getJSONArray("pack_name")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.getString("name"), PluginCore.packName(c.getString("id"), c.getString("version")))
            assertTrue(PluginCore.isPackName(c.getString("name")))
        }
        assertFalse(PluginCore.isPackName("x.zip"))
        assertFalse(PluginCore.isPackName(".pypack"))
    }

    // ─── 六面目录校验 + 打包解包 round-trip ───

    /** 建一个合法插件目录骨架（六面全开），返回目录。 */
    private fun buildFullPlugin(root: File, id: String = "n8n-board", version: String = "1.0.0"): File {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, "manifest.json").writeText(JSONObject().apply {
            put("id", id)
            put("name", "测试插件")
            put("version", version)
            put("minApp", 27)
            put("permissions", JSONArray().put("docker").put("net"))
            put("services", JSONArray().put(JSONObject().put("file", "services/n8n.json").put("kind", "docker")))
            put("mcp", JSONObject().put("file", "mcp.json"))
            put("webapp", "webapp")
            put("triggers", JSONArray().put("triggers/t.json"))
            put("scripts", JSONArray().put("scripts/s.py"))
            put("persona", "persona.json")
            put("dataDir", "data")
        }.toString())
        File(dir, "services").mkdirs()
        File(dir, "services/n8n.json").writeText(DockerImageCore.dockerDefToJson(
            DockerImageCore.DockerDef(name = "n8n", image = "n8nio/n8n")
        ))
        File(dir, "mcp.json").writeText(
            JSONObject().put("name", "n8n-board·mcp").put("url", "http://127.0.0.1:5678/mcp").toString()
        )
        File(dir, "webapp").mkdirs()
        File(dir, "webapp/manifest.json").writeText(
            JSONObject().put("name", "n8n 入口").put("entry", "index.js").toString()
        )
        File(dir, "triggers").mkdirs()
        File(dir, "triggers/t.json").writeText(
            JSONObject().put("type", "SCHEDULE").put("configJson", "{\"cron\":\"0 8 * * *\"}").toString()
        )
        File(dir, "scripts").mkdirs()
        File(dir, "scripts/s.py").writeText("# @uuid 11111111-2222-3333-4444-555555555555\nprint(1)\n")
        File(dir, "persona.json").writeText(JSONObject().put("name", "n8n 小助手").toString())
        File(dir, "data").mkdirs()
        return dir
    }

    @Test
    fun validateDirAcceptsFullPlugin() {
        val tmp = createTempDir(prefix = "plugin_core_full")
        try {
            val dir = buildFullPlugin(tmp)
            assertNull(PluginCore.validateDir(dir))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun validateDirChecksIdDirName() {
        val tmp = createTempDir(prefix = "plugin_core_id")
        try {
            val dir = buildFullPlugin(tmp, id = "alpha")
            // 改 manifest.id 与目录名不一致
            val mf = File(dir, "manifest.json")
            mf.writeText(mf.readText().replace("\"alpha\"", "\"beta\""))
            val err = PluginCore.validateDir(dir)
            assertNotNull(err)
            assertTrue(err!!.contains("目录名"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun validateDirChecksFacePresence() {
        val tmp = createTempDir(prefix = "plugin_core_face")
        try {
            val dir = buildFullPlugin(tmp)
            File(dir, "services/n8n.json").delete()
            val err = PluginCore.validateDir(dir)
            assertNotNull(err)
            assertTrue(err!!.contains("服务定义缺失"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun validateDirChecksServiceParse() {
        val tmp = createTempDir(prefix = "plugin_core_svc")
        try {
            val dir = buildFullPlugin(tmp)
            File(dir, "services/n8n.json").writeText("""{"name":"x"}""") // 缺 image
            val err = PluginCore.validateDir(dir)
            assertNotNull(err)
            assertTrue(err!!.contains("docker 服务定义非法"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun validateDirChecksUpyService() {
        val tmp = createTempDir(prefix = "plugin_core_upy")
        try {
            val dir = File(tmp, "upy-svc").apply { mkdirs() }
            File(dir, "manifest.json").writeText(JSONObject().apply {
                put("id", "upy-svc")
                put("name", "upy 服务包")
                put("version", "1.0.0")
                put("services", JSONArray().put(JSONObject().put("file", "services/a.json").put("kind", "upy")))
            }.toString())
            File(dir, "services").mkdirs()
            File(dir, "services/a.json").writeText(ServiceSupervisorCore.defToJson(
                ServiceSupervisorCore.ServiceDef(name = "a", cmd = "python3 x.py", workdir = "/root/shared")
            ))
            assertNull(PluginCore.validateDir(dir))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun validateDirRejectsBadUpyCmd() {
        val tmp = createTempDir(prefix = "plugin_core_upybad")
        try {
            val dir = File(tmp, "upy-bad").apply { mkdirs() }
            File(dir, "manifest.json").writeText(JSONObject().apply {
                put("id", "upy-bad")
                put("name", "x")
                put("version", "1.0.0")
                put("services", JSONArray().put(JSONObject().put("file", "services/a.json").put("kind", "upy")))
            }.toString())
            File(dir, "services").mkdirs()
            File(dir, "services/a.json").writeText(JSONObject().apply {
                put("name", "a")
                put("cmd", "/root/shared/evil.sh") // noexec 风险
                put("workdir", "/root/shared")
            }.toString())
            val err = PluginCore.validateDir(dir)
            assertNotNull(err)
            assertTrue(err!!.contains("upy 服务定义非法"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun packUnpackRoundTrip() {
        val tmp = createTempDir(prefix = "plugin_core_pack")
        try {
            val src = buildFullPlugin(tmp, id = "pack-me", version = "2.1.0")
            val zip = File(tmp, PluginCore.packName("pack-me", "2.1.0"))
            PluginCore.pack(src, zip)
            assertTrue(zip.isFile)

            // manifest 可从 zip 裸读
            val raw = PluginCore.readManifestFromZip(zip)
            assertNotNull(raw)
            assertEquals("pack-me", JSONObject(raw!!).getString("id"))

            val dest = File(tmp, "out/pack-me")
            PluginCore.unpack(zip, dest)
            assertNull(PluginCore.validateDir(dest))
            assertTrue(File(dest, "scripts/s.py").isFile)
            assertTrue(File(dest, "webapp/manifest.json").isFile)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun unpackRejectsMissingManifest() {
        val tmp = createTempDir(prefix = "plugin_core_noman")
        try {
            val zip = File(tmp, "x.pypack")
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(zip)).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("readme.txt"))
                zos.write("hi".toByteArray())
                zos.closeEntry()
            }
            try {
                PluginCore.unpack(zip, File(tmp, "dest"))
                fail("缺 manifest 应抛")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("manifest"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun unpackRejectsZipSlip() {
        val tmp = createTempDir(prefix = "plugin_core_slip")
        try {
            val zip = File(tmp, "evil.pypack")
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(zip)).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("../evil.txt"))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
            try {
                PluginCore.unpack(zip, File(tmp, "dest"))
                fail("路径逃逸应抛")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("非法路径") || e.message!!.contains("逃逸"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun packExcludesInternalArtifacts() {
        val tmp = createTempDir(prefix = "plugin_core_excl")
        try {
            val src = buildFullPlugin(tmp, id = "excl")
            File(src, ".registry.json").writeText("{}")
            File(src, ".trash").mkdirs()
            File(src, ".trash/x.txt").writeText("old")
            val zip = File(tmp, "excl-1.0.0.pypack")
            PluginCore.pack(src, zip)
            val dest = File(tmp, "out/excl")
            PluginCore.unpack(zip, dest)
            assertFalse(File(dest, ".registry.json").exists())
            assertFalse(File(dest, ".trash").exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    // ─── 登记表序列化 ───

    @Test
    fun registryRoundTrip() {
        val rec = PluginCore.PluginRecord(
            id = "n8n-board",
            version = "1.0.0",
            enabled = false,
            installedAt = 123L,
            faces = PluginCore.FaceRefs(
                services = listOf("n8n-board·n8n"),
                mcp = listOf("n8n-board·mcp"),
                webapp = "n8n-board",
                triggers = listOf(1L, 2L),
                scripts = listOf(9L),
                persona = 7L
            )
        )
        val text = PluginCore.registryToJson(mapOf("n8n-board" to rec))
        val back = PluginCore.parseRegistry(text)
        assertEquals(1, back.size)
        val r = back["n8n-board"]!!
        assertEquals("1.0.0", r.version)
        assertFalse(r.enabled)
        assertEquals(123L, r.installedAt)
        assertEquals(listOf("n8n-board·n8n"), r.faces.services)
        assertEquals("n8n-board", r.faces.webapp)
        assertEquals(listOf(1L, 2L), r.faces.triggers)
        assertEquals(7L, r.faces.persona)
    }

    @Test
    fun registryEmptyAndCorrupt() {
        assertTrue(PluginCore.parseRegistry("").isEmpty())
        assertTrue(PluginCore.parseRegistry("not json").isEmpty())
        assertTrue(PluginCore.parseRegistry("{}").isEmpty())
        val emptyFaces = PluginCore.FaceRefs.EMPTY
        assertTrue(emptyFaces.isEmpty())
        val back = PluginCore.FaceRefs.fromJson(emptyFaces.toJson())
        assertNull(back.webapp)
        assertNull(back.persona)
        assertTrue(back.isEmpty())
    }
}
