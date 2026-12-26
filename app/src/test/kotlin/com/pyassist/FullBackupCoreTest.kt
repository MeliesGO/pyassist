package com.pyassist

import com.pyassist.data.AutoBackupScheduler
import com.pyassist.data.BackupFormatException
import com.pyassist.data.BackupKind
import com.pyassist.data.FullBackupCore
import com.pyassist.data.WrongPasswordException
import java.io.File
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 全量备份核心单测：构建/解析 round-trip、白名单与排除纪律、schema 校验、加解密、轮转、旧版识别、恢复落盘。 */
class FullBackupCoreTest {

    /** 造一套假数据树，返回 (filesDir, dbFile, prefsDir)。 */
    private fun fakeTree(): Triple<File, File, File> {
        val root = createTempDir("pabackup")
        val filesDir = File(root, "files").apply { mkdirs() }
        val dbFile = File(root, "databases/pyassist.db").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
        // 白名单内容
        File(filesDir, "scripts/1.py").apply { parentFile?.mkdirs(); writeText("print(1)") }
        File(filesDir, "webapps/w1/manifest.json").apply { parentFile?.mkdirs(); writeText("""{"name":"w"}""") }
        File(filesDir, "panel_state/webapp_w1.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(filesDir, "zvec_vdb/data.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(9)) }
        File(filesDir, "pyext_store.json").writeText("""{"k":"v"}""")
        File(filesDir, "dataspace.db").writeBytes(byteArrayOf(7, 7))
        File(filesDir, "scriptdata/1.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(filesDir, "nodes/5.py").apply { parentFile?.mkdirs(); writeText("# node") }
        File(filesDir, "embedding_config.json").writeText("{}")
        File(filesDir, "state.db").writeBytes(byteArrayOf(1, 3, 3, 7))
        File(filesDir, "workspace/in.txt").apply { parentFile?.mkdirs(); writeText("work") }
        // 排除项
        File(filesDir, "workspace/outbox/42/big.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(100)) }
        File(filesDir, "scripts/1.py.lock").writeText("lock")
        File(filesDir, "chaquopy/x.so").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(5)) }
        File(filesDir, "webpkgs/pkg@1.0.0.mjs").apply { parentFile?.mkdirs(); writeText("js") }
        // prefs
        File(prefsDir, "pyassist_prefs.xml").writeText("<map/>")
        File(prefsDir, "http_trigger.xml").writeText("<map/>")
        return Triple(filesDir, dbFile, prefsDir)
    }

    private fun build(
        filesDir: File, dbFile: File, prefsDir: File, out: File,
        includeWorkspace: Boolean = true, schema: Int = 22
    ) = FullBackupCore.buildZip(
        filesDir, dbFile, prefsDir, out,
        includeWorkspace = includeWorkspace,
        schemaVersion = schema, versionCode = 1, versionName = "0.1.0", deviceModel = "TestPhone"
    )

    @Test
    fun `构建-解析 round-trip，白名单全收且排除项不进包`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip)

        assertEquals(FullBackupCore.FORMAT, meta.format)
        assertEquals(22, meta.dbSchemaVersion)
        assertEquals("TestPhone", meta.deviceModel)
        val paths = meta.files.map { it.path }.toSet()
        // 必含
        assertTrue("db/pyassist.db" in paths)
        assertTrue("prefs/pyassist_prefs.xml" in paths)
        assertTrue("prefs/http_trigger.xml" in paths)
        assertTrue("files/scripts/1.py" in paths)
        assertTrue("files/webapps/w1/manifest.json" in paths)
        assertTrue("files/panel_state/webapp_w1.json" in paths)
        assertTrue("files/zvec_vdb/data.bin" in paths)
        assertTrue("files/pyext_store.json" in paths)
        assertTrue("files/dataspace.db" in paths)
        assertTrue("files/scriptdata/1.json" in paths)
        assertTrue("files/nodes/5.py" in paths)
        assertFalse("旧 embedding_config.json 不再入包", "files/embedding_config.json" in paths)
        assertTrue("files/state.db" in paths)
        assertTrue("files/workspace/in.txt" in paths)
        // 排除
        assertFalse(paths.any { it.contains("outbox") })
        assertFalse(paths.any { it.endsWith(".lock") })
        assertFalse(paths.any { it.contains("chaquopy") })
        assertFalse(paths.any { it.contains("webpkgs") })
        // 类目字节数覆盖主要类目
        assertTrue(meta.categories.keys.containsAll(listOf("db", "prefs", "scripts", "webapps", "zvec_vdb", "workspace")))

        // 预检通过（SHA-256 全对）
        val pf = FullBackupCore.preflight(zip)
        assertEquals(meta.createdAt, pf.meta.createdAt)
        assertTrue("db" in pf.presentCategories)
        assertTrue("prefs" in pf.presentCategories)
        assertTrue("webapps" in pf.presentCategories)
        assertEquals(BackupKind.FULL, FullBackupCore.detectKind(zip))
    }

    @Test
    fun `不存在的白名单条目静默跳过（全新安装）`() {
        val root = createTempDir("fresh")
        val filesDir = File(root, "files").apply { mkdirs() } // 空 filesDir
        val dbFile = File(root, "databases/pyassist.db")      // 不存在
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
        val zip = File(root, "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip)
        assertTrue(meta.files.isEmpty())
        FullBackupCore.preflight(zip) // 不抛异常即通过
    }

    @Test
    fun `工作区开关关闭时不收 workspace`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip, includeWorkspace = false)
        assertFalse(meta.files.any { it.path.startsWith("files/workspace/") })
        assertFalse("workspace" in meta.categories)
    }

    @Test
    fun `轻量快照模式只收指定类目加 db`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = FullBackupCore.buildZip(
            filesDir, dbFile, prefsDir, zip,
            includeWorkspace = false, schemaVersion = 22,
            versionCode = 1, versionName = "0.1.0", deviceModel = "T",
            onlyCategories = setOf("zvec_vdb", "zvec_vdb_sem")
        )
        val paths = meta.files.map { it.path }.toSet()
        assertTrue("files/zvec_vdb/data.bin" in paths)
        assertTrue("db/pyassist.db" in paths)
        assertFalse(paths.any { it.startsWith("prefs/") })
        assertFalse(paths.any { it.startsWith("files/scripts/") })
    }

    @Test
    fun `schema 版本不一致给出拒绝文案，一致通过`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip, schema = 21)
        val err = FullBackupCore.schemaError(meta, 22)
        assertNotNull(err)
        assertTrue(err!!.contains("21") && err.contains("22"))
        assertNull(FullBackupCore.schemaError(meta, 21))
    }

    @Test
    fun `preflight 拒绝非全量包与篡改包`() {
        // 无 meta.json 的 zip
        val bad = File(createTempDir("bad"), "bad.pabackup")
        ZipOutputStream(bad.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("hi".toByteArray())
            zos.closeEntry()
        }
        try {
            FullBackupCore.preflight(bad)
            fail("应拒绝缺 meta.json 的包")
        } catch (e: BackupFormatException) {
            assertTrue(e.message!!.contains("meta.json"))
        }
        // meta 里登记的 sha 与内容不符
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip)
        // 重建一个 zip：内容照抄但 meta 里第一条 sha 改坏
        val tampered = File(zip.parentFile, "t.pabackup")
        val badMeta = meta.copy(
            files = meta.files.mapIndexed { i, r -> if (i == 0) r.copy(sha256 = "00" + r.sha256.drop(2)) else r }
        )
        ZipOutputStream(tampered.outputStream().buffered()).use { zos ->
            java.util.zip.ZipFile(zip).use { zf ->
                for (e in zf.entries()) {
                    if (e.name == FullBackupCore.META_ENTRY) continue
                    zos.putNextEntry(ZipEntry(e.name))
                    zf.getInputStream(e).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            zos.putNextEntry(ZipEntry(FullBackupCore.META_ENTRY))
            zos.write(
                kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(
                    com.pyassist.data.FullBackupMeta.serializer(), badMeta
                ).toByteArray()
            )
            zos.closeEntry()
        }
        try {
            FullBackupCore.preflight(tampered)
            fail("应拒绝 SHA-256 不符的包")
        } catch (e: BackupFormatException) {
            assertTrue(e.message!!.contains("SHA-256"))
        }
    }

    @Test
    fun `加密-解密 round-trip 与错误密码拒绝`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        build(filesDir, dbFile, prefsDir, zip)
        val plain = zip.readBytes()

        val enc = FullBackupCore.encrypt(plain, "口令123")
        assertTrue(FullBackupCore.isEncrypted(enc))
        assertTrue(enc.copyOfRange(0, 5).decodeToString() == "PABK1")

        val dec = FullBackupCore.decrypt(enc, "口令123")
        assertTrue(dec.contentEquals(plain))

        try {
            FullBackupCore.decrypt(enc, "错误口令")
            fail("错误密码应抛 WrongPasswordException")
        } catch (_: WrongPasswordException) {
        }
        try {
            FullBackupCore.decrypt(enc, "")
            fail("空密码应抛 WrongPasswordException")
        } catch (_: WrongPasswordException) {
        }

        // 加密文件识别
        val encFile = File(zip.parentFile, "e.pabackup").apply { writeBytes(enc) }
        assertEquals(BackupKind.ENCRYPTED, FullBackupCore.detectKind(encFile))
        // 解密后可预检
        val decFile = File(zip.parentFile, "d.pabackup").apply { writeBytes(FullBackupCore.decrypt(enc, "口令123")) }
        FullBackupCore.preflight(decFile)
    }

    @Test
    fun `旧版脚本 zip 识别为 LEGACY_SCRIPTS`() {
        val dir = createTempDir("legacy")
        val legacy = File(dir, "pyassist_backup_20250823_120000.zip")
        ZipOutputStream(legacy.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("scripts/问候_1.py"))
            zos.write("print('hi')".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("meta.json"))
            zos.write("""[{"id":1,"name":"问候","file":"scripts/问候_1.py"}]""".toByteArray())
            zos.closeEntry()
        }
        assertEquals(BackupKind.LEGACY_SCRIPTS, FullBackupCore.detectKind(legacy))
        // 随机文件
        val junk = File(dir, "x.bin").apply { writeBytes(byteArrayOf(0, 1, 2)) }
        assertEquals(BackupKind.UNKNOWN, FullBackupCore.detectKind(junk))
    }

    @Test
    fun `轮转只清最老的自动备份且不动其他文件`() {
        val names = listOf(
            "pyassist_auto_20260910_030000.pabackup",
            "pyassist_auto_20260911_030000.pabackup",
            "pyassist_auto_20260912_030000.pabackup",
            "pyassist_auto_20260913_030000.pabackup",
            "pyassist_auto_20260914_030000.pabackup",
            "pyassist_auto_20260915_030000.pabackup",
            "pyassist_auto_20260916_030000.pabackup",
            "pyassist_full_20260901_100000.pabackup",
            "pyassist_prerestore_20260915_120000.pabackup",
            "other.txt"
        )
        val victims = FullBackupCore.rotationVictims(names, 5)
        assertEquals(
            listOf("pyassist_auto_20260911_030000.pabackup", "pyassist_auto_20260910_030000.pabackup"),
            victims
        )
    }

    @Test
    fun `恢复落盘：出现类目覆盖-未出现类目不动-outbox 保留`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val zip = File(createTempDir("out"), "b.pabackup")
        build(filesDir, dbFile, prefsDir, zip)
        val pf = FullBackupCore.preflight(zip)

        // 目标环境：同名文件内容不同 + scripts 里有残留旧文件 + outbox 有产物 + 白名单外目录
        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(99)) }
        File(dst, "databases/pyassist.db-wal").writeBytes(byteArrayOf(88))
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        File(dPrefs, "old_stale.xml").writeText("<old/>")
        File(dFiles, "scripts/stale.py").apply { parentFile?.mkdirs(); writeText("old") }
        File(dFiles, "workspace/outbox/9/result.txt").apply { parentFile?.mkdirs(); writeText("artifact") }
        File(dFiles, "chaquopy/keep.so").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(5)) }

        FullBackupCore.applyRestore(zip, dFiles, dDb, dPrefs, pf)

        // 覆盖
        assertEquals("print(1)", File(dFiles, "scripts/1.py").readText())
        assertTrue(dDb.readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertFalse(File(dst, "databases/pyassist.db-wal").exists()) // 旧 wal 已清
        assertTrue(File(dPrefs, "pyassist_prefs.xml").exists())
        assertFalse(File(dPrefs, "old_stale.xml").exists())          // prefs 旧 xml 清掉
        // 清类目：scripts 残留文件没了
        assertFalse(File(dFiles, "scripts/stale.py").exists())
        // outbox 保留
        assertEquals("artifact", File(dFiles, "workspace/outbox/9/result.txt").readText())
        // 白名单外目录不动
        assertTrue(File(dFiles, "chaquopy/keep.so").exists())
    }

    @Test
    fun `agent 记忆真相源与蒸馏快照入包并可恢复`() {
        // P0 止血：2026-10 换底后 agent_memory.db 是 memory_save 唯一落点，漏备=换机记忆全丢
        val (filesDir, dbFile, prefsDir) = fakeTree()
        File(filesDir, "agent_memory.db").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(filesDir, "backups/agent_memory_20261105.json").apply { parentFile?.mkdirs(); writeText("[]") }
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip)

        val paths = meta.files.map { it.path }.toSet()
        assertTrue("files/agent_memory.db" in paths)
        assertTrue("files/backups/agent_memory_20261105.json" in paths)

        // 恢复：目标机残留旧记忆被清掉，备份态落盘
        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(99)) }
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        File(dFiles, "agent_memory.db").writeBytes(byteArrayOf(7, 7))   // 目标机旧真相源
        FullBackupCore.applyRestore(zip, dFiles, dDb, dPrefs, FullBackupCore.preflight(zip))

        assertTrue(File(dFiles, "agent_memory.db").exists())
        assertEquals(4, File(dFiles, "agent_memory.db").length())       // 备份内容，不是目标机残留
        assertTrue(File(dFiles, "backups/agent_memory_20261105.json").exists())
    }

    @Test
    fun `P5 语义库按维度分库与绑定文件随语义库类目收发 恢复清旧分库`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        File(filesDir, "zvec_vdb_sem/data.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        File(filesDir, "zvec_vdb_sem_d512/data.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(2, 2)) }
        File(filesDir, "vdb_space_bind.json").writeText("""{"spaces":{"shared:x":{"backend":"local","model":"bge","dims":512,"lib":"zvec_vdb_sem_d512"}}}""")
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = build(filesDir, dbFile, prefsDir, zip)

        val paths = meta.files.map { it.path }.toSet()
        assertTrue("files/zvec_vdb_sem/data.bin" in paths)
        assertTrue("files/zvec_vdb_sem_d512/data.bin" in paths)   // 分库随语义库类目入包
        assertFalse("旧绑定文件不再入包", "files/vdb_space_bind.json" in paths)
        assertTrue("绑定真相源 state.db 入包", "files/state.db" in paths)
        // 类目归并：分库字节计入语义库类目（不单列）
        assertTrue("zvec_vdb_sem" in meta.categories)
        assertFalse("zvec_vdb_sem_d512" in meta.categories)
        // 预检归并同一类目
        val pf = FullBackupCore.preflight(zip)
        assertTrue("zvec_vdb_sem" in pf.presentCategories)

        // 目标环境：老分库有残留条目（恢复=回到备份时状态，必须清掉）
        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(99)) }
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        File(dFiles, "zvec_vdb_sem_d512/stale.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(77)) }
        File(dFiles, "zvec_vdb_sem_d1024/orphan.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(66)) }
        File(dFiles, "state.db").writeBytes(byteArrayOf(9, 9))

        FullBackupCore.applyRestore(zip, dFiles, dDb, dPrefs, pf)

        assertTrue(File(dFiles, "zvec_vdb_sem/data.bin").exists())
        assertTrue(File(dFiles, "zvec_vdb_sem_d512/data.bin").exists())
        assertFalse(File(dFiles, "zvec_vdb_sem_d512/stale.bin").exists())   // 分库残留已清
        assertFalse(File(dFiles, "zvec_vdb_sem_d1024").exists())            // 备份里没有的旧分库整个清掉
        assertFalse(File(dFiles, "vdb_space_bind.json").exists())           // 旧绑定文件不再恢复
        assertEquals(4, File(dFiles, "state.db").length())                  // 绑定随 state.db 恢复
    }

    @Test
    fun `恢复拒绝 zip-slip 条目`() {
        // 构造带 ../ 条目的 zip，伪装成全量包
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val good = File(createTempDir("out"), "b.pabackup")
        build(filesDir, dbFile, prefsDir, good)
        val pf = FullBackupCore.preflight(good)

        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs() }
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        // 在合法包基础上塞一个穿越条目（不在 meta.files 里，preflight 不验它，apply 必须拦）
        val evil = File(good.parentFile, "evil.pabackup")
        ZipOutputStream(evil.outputStream().buffered()).use { zos ->
            java.util.zip.ZipFile(good).use { zf ->
                for (e in zf.entries()) {
                    zos.putNextEntry(ZipEntry(e.name))
                    zf.getInputStream(e).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            zos.putNextEntry(ZipEntry("files/../../escape.txt"))
            zos.write("owned".toByteArray())
            zos.closeEntry()
        }
        FullBackupCore.applyRestore(evil, dFiles, dDb, dPrefs, pf)
        assertFalse(File(dst, "escape.txt").exists())
        assertFalse(File(dst.parentFile, "escape.txt").exists())
    }

    @Test
    fun `自定义工作区根 workspace 类目从当前根采集 旧位置合并兜底 artifacts outbox 排除`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        // 自定义根：config.json/shared/panels 在自定义根；filesDir/workspace 留有旧时代残留
        val wsRoot = File(createTempDir("customws"), "PyAssist").apply { mkdirs() }
        File(wsRoot, "config.json").writeText("""{"theme":"dark"}""")
        File(wsRoot, "shared/note.txt").apply { parentFile?.mkdirs(); writeText("memo") }
        File(wsRoot, "panels/客厅/panel.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(wsRoot, "artifacts/outbox/3/r.txt").apply { parentFile?.mkdirs(); writeText("art") }
        File(wsRoot, "outbox/4/o.txt").apply { parentFile?.mkdirs(); writeText("old-art") }
        File(filesDir, "workspace/in.txt").writeText("legacy-in")   // 与 wsRoot 无同名顶层 → 合并兜底收进来
        val zip = File(createTempDir("out"), "b.pabackup")
        val meta = FullBackupCore.buildZip(
            filesDir, dbFile, prefsDir, zip,
            includeWorkspace = true,
            schemaVersion = 22, versionCode = 1, versionName = "0.1.0", deviceModel = "T",
            workspaceRoot = wsRoot
        )
        val paths = meta.files.map { it.path }.toSet()
        assertTrue("files/workspace/config.json" in paths)
        assertTrue("files/workspace/shared/note.txt" in paths)
        assertTrue("files/workspace/panels/客厅/panel.json" in paths)
        assertTrue("files/workspace/in.txt" in paths)              // 旧位置合并兜底
        assertFalse(paths.any { it.contains("outbox") })           // 新旧产物目录都排除
        assertFalse(paths.any { it.contains("artifacts/") })
    }

    @Test
    fun `自定义工作区根恢复 workspace 条目落当前根 产物目录保留`() {
        val (filesDir, dbFile, prefsDir) = fakeTree()
        val wsRoot = File(createTempDir("customws"), "PyAssist").apply { mkdirs() }
        File(wsRoot, "config.json").writeText("""{"theme":"dark"}""")
        File(wsRoot, "shared/note.txt").apply { parentFile?.mkdirs(); writeText("memo") }
        val zip = File(createTempDir("out"), "b.pabackup")
        FullBackupCore.buildZip(
            filesDir, dbFile, prefsDir, zip,
            includeWorkspace = true,
            schemaVersion = 22, versionCode = 1, versionName = "0.1.0", deviceModel = "T",
            workspaceRoot = wsRoot
        )
        val pf = FullBackupCore.preflight(zip)

        // 目标环境：当前根有 config 旧值 + 产物；filesDir/workspace 有旧时代残留
        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs() }
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        val dWs = File(dst, "sdcard/PyAssist").apply { mkdirs() }
        File(dWs, "config.json").writeText("""{"theme":"light"}""")
        File(dWs, "outbox/9/result.txt").apply { parentFile?.mkdirs(); writeText("artifact") }
        File(dWs, "artifacts/outbox/9/r2.txt").apply { parentFile?.mkdirs(); writeText("artifact2") }
        File(dWs, "stale.txt").writeText("stale")
        File(dFiles, "workspace/legacy.txt").apply { parentFile?.mkdirs(); writeText("legacy-stale") }

        FullBackupCore.applyRestore(zip, dFiles, dDb, dPrefs, pf, workspaceRoot = dWs)

        // workspace 条目落当前根（覆盖旧值）
        assertEquals("""{"theme":"dark"}""", File(dWs, "config.json").readText())
        assertEquals("memo", File(dWs, "shared/note.txt").readText())
        // files/workspace/in.txt（fakeTree 里的）也落当前根
        assertEquals("work", File(dWs, "in.txt").readText())
        // 不落 filesDir/workspace（P0 缺口修复）
        assertFalse(File(dFiles, "workspace/config.json").exists())
        assertFalse(File(dFiles, "workspace/in.txt").exists())
        // 产物目录两处保留；陈旧顶层清掉
        assertEquals("artifact", File(dWs, "outbox/9/result.txt").readText())
        assertEquals("artifact2", File(dWs, "artifacts/outbox/9/r2.txt").readText())
        assertFalse(File(dWs, "stale.txt").exists())
        assertFalse(File(dFiles, "workspace/legacy.txt").exists())
    }

    @Test
    fun `自动备份下次触发对齐凌晨3点`() {
        val at2am = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 2); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val next1 = Calendar.getInstance().apply { timeInMillis = AutoBackupScheduler.nextRunAt(at2am) }
        assertEquals(3, next1.get(Calendar.HOUR_OF_DAY))
        assertEquals(at2am.get(Calendar.DAY_OF_YEAR), next1.get(Calendar.DAY_OF_YEAR))

        val at4am = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 4); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val next2 = Calendar.getInstance().apply { timeInMillis = AutoBackupScheduler.nextRunAt(at4am) }
        assertEquals(3, next2.get(Calendar.HOUR_OF_DAY))
        assertEquals(at4am.get(Calendar.DAY_OF_YEAR) + 1, next2.get(Calendar.DAY_OF_YEAR))
    }
}
