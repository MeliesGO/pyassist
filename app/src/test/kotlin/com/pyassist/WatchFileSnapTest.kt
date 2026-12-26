package com.pyassist

import com.pyassist.trigger.watch.WatchFileSnap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WatchFileSnap 纯文件面（工作区根解析/观察目标合法性/目录快照）用例。 */
class WatchFileSnapTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- 工作区根解析 ----

    @Test
    fun `根解析 标记优先与缺省回落`() {
        // 无标记：filesDir/workspace
        assertEquals(File(tmp.root, "workspace").path, WatchFileSnap.resolveWsRoot(tmp.root).path)
        // 有标记：标记 root 优先（与 WorkspaceManager/pyext.workspace 同源）
        File(tmp.root, "workspace_root.json").writeText("""{"root":"/sdcard/Documents/PyAssist"}""")
        assertEquals("/sdcard/Documents/PyAssist", WatchFileSnap.resolveWsRoot(tmp.root).path)
        // 损坏标记回落
        File(tmp.root, "workspace_root.json").writeText("不是json{")
        assertEquals(File(tmp.root, "workspace").path, WatchFileSnap.resolveWsRoot(tmp.root).path)
    }

    // ---- 观察目标合法性 ----

    @Test
    fun `目标解析 ws 前缀与越界拒绝`() {
        val root = tmp.newFolder("ws")
        val downloads = File(root, "Downloads").apply { mkdirs() }
        assertEquals(downloads.canonicalFile.path, WatchFileSnap.resolveTarget(root, "ws/Downloads")!!.path)
        // ws/ 即工作区根本身
        assertEquals(root.canonicalFile.path, WatchFileSnap.resolveTarget(root, "ws/")!!.path)
        // 越界/非法形态全部拒绝
        assertNull(WatchFileSnap.resolveTarget(root, "ws/../escape"))
        assertNull(WatchFileSnap.resolveTarget(root, "ws/a/../../b"))
        assertNull(WatchFileSnap.resolveTarget(root, "/abs/path"))
        assertNull(WatchFileSnap.resolveTarget(root, "Downloads"))   // 缺 ws/ 前缀
    }

    @Test
    fun `绝对路径 白名单根内放行 白名单外与逃逸拒绝`() {
        val root = tmp.newFolder("ws2")
        // 白名单根内（/sdcard 别名与 /storage/emulated/0 直写形态都接受）
        assertEquals("/sdcard/Download", WatchFileSnap.resolveTarget(root, "/sdcard/Download")!!.path)
        assertEquals("/storage/emulated/0/Download",
            WatchFileSnap.resolveTarget(root, "/storage/emulated/0/Download")!!.path)
        // 尾斜杠归一
        assertEquals("/sdcard/Download", WatchFileSnap.resolveTarget(root, "/sdcard/Download/")!!.path)
        // 白名单外：系统私有区一律拒绝
        assertNull(WatchFileSnap.resolveTarget(root, "/data/local/tmp"))
        assertNull(WatchFileSnap.resolveTarget(root, "/system/etc"))
        assertNull(WatchFileSnap.resolveTarget(root, "/proc/self"))
        // 白名单根借道逃逸（..）也被 canonical 拦下
        assertNull(WatchFileSnap.resolveTarget(root, "/sdcard/../data/x"))
        // 相对路径缺前缀依旧拒绝
        assertNull(WatchFileSnap.resolveTarget(root, "Downloads"))
    }

    // ---- 目录快照 ----

    @Test
    fun `目录快照 计数与最新文件`() {
        val dir = tmp.newFolder("snap")
        // 空目录
        val empty = WatchFileSnap.dirSnapshot(dir)!!
        assertEquals("0", empty["file_count"])
        assertEquals("", empty["latest_name"])
        // 放两个文件，后者 mtime 严格更新（睡眠拉开避免粗粒度 mtime 平局）
        File(dir, "old.txt").writeText("a")
        Thread.sleep(50)
        val newer = File(dir, "new.pdf").apply { writeText("b") }
        val snap = WatchFileSnap.dirSnapshot(dir)!!
        assertEquals("2", snap["file_count"])
        assertEquals(newer.lastModified().toString(), snap["latest_mtime"])
        assertEquals("new.pdf", snap["latest_name"])
        // 快照值恒字符串（谓词面契约）
        assertTrue(snap.values.all { it is String })
    }

    @Test
    fun `目录快照 缺失目录为观察失败`() {
        assertNull(WatchFileSnap.dirSnapshot(File(tmp.root, "不存在")))
        // 普通文件也不是目录
        assertNull(WatchFileSnap.dirSnapshot(tmp.newFile("f.txt")))
    }
}
