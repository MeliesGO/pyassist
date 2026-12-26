package com.pyassist

import com.pyassist.ui.designer.TreeEdit
import com.pyassist.ui.panel.BoxNode
import com.pyassist.ui.panel.ColumnNode
import com.pyassist.ui.panel.RowNode
import com.pyassist.ui.panel.TextNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 画板纯逻辑层（TreeEdit）用例：路径定位/点选放置/移动/删除/复制/属性写入/JSON 往返。 */
class TreeEditTest {

    private fun sampleTree(): List<com.pyassist.ui.panel.PrimitiveNode> = listOf(
        TextNode(value = "标题"),
        RowNode(children = listOf(TextNode(value = "左"), TextNode(value = "右")))
    )

    @Test
    fun `路径定位与容器下钻`() {
        val t = sampleTree()
        assertEquals("标题", (TreeEdit.nodeAt(t, "0") as TextNode).value)
        assertEquals("右", (TreeEdit.nodeAt(t, "1.1") as TextNode).value)
        assertNull(TreeEdit.nodeAt(t, "9"))
        assertNull(TreeEdit.nodeAt(t, "1.9"))
        assertNull(TreeEdit.nodeAt(t, ""))
    }

    @Test
    fun `点选放置语义（选中容器进容器，否则根级）`() {
        var t = sampleTree()
        // 根级追加
        var r = TreeEdit.addNode(t, "", TextNode(value = "根新增"))
        assertEquals(3, r.first.size)
        assertEquals("2", r.second)
        // 选中 row 容器 → 进它的 children
        r = TreeEdit.addNode(r.first, "1", TextNode(value = "进容器"))
        val row = TreeEdit.nodeAt(r.first, "1") as RowNode
        assertEquals(3, row.children.size)
        assertEquals("进容器", (row.children[2] as TextNode).value)
        assertEquals("1.2", r.second)
        // 选中普通节点（非容器）→ 追加根级
        r = TreeEdit.addNode(r.first, "0", TextNode(value = "还是根级"))
        assertEquals(4, r.first.size)
    }

    @Test
    fun `移动删除复制`() {
        var t = sampleTree()
        // 移动根级
        var r = TreeEdit.moveNode(t, "0", 1)
        assertEquals("标题", (TreeEdit.nodeAt(r.first, "1") as TextNode).value)
        assertEquals("1", r.second)
        // 越界移动零操作
        r = TreeEdit.moveNode(r.first, "0", -1)
        assertEquals("标题", (TreeEdit.nodeAt(r.first, "1") as TextNode).value)
        // 容器内移动（根级移动后 row 在 0 位）
        r = TreeEdit.moveNode(r.first, "0.0", 1)
        val row = TreeEdit.nodeAt(r.first, "0") as RowNode
        assertEquals("右", (row.children[0] as TextNode).value)
        // 删除
        t = TreeEdit.deleteNode(r.first, "0.0")
        assertEquals(1, (TreeEdit.nodeAt(t, "0") as RowNode).children.size)
        // 复制
        t = TreeEdit.dupNode(t, "0")
        assertEquals(3, t.size)
        assertTrue(TreeEdit.nodeAt(t, "0") is RowNode && TreeEdit.nodeAt(t, "1") is RowNode)
    }

    @Test
    fun `属性写入类型强制 + JSON 往返`() {
        var t = sampleTree()
        t = TreeEdit.patchNode(t, "0", "value", "改后的标题", TreeEdit.Kind.TEXT)
        assertEquals("改后的标题", (TreeEdit.nodeAt(t, "0") as TextNode).value)
        t = TreeEdit.patchNode(t, "0", "maxLines", "5", TreeEdit.Kind.NUM)
        assertEquals(5, (TreeEdit.nodeAt(t, "0") as TextNode).maxLines)
        t = TreeEdit.patchNode(t, "0", "bold", "true", TreeEdit.Kind.BOOL)
        assertTrue((TreeEdit.nodeAt(t, "0") as TextNode).bold)
        // 坏 JSON 打回（原树不动）
        val t2 = TreeEdit.patchNode(t, "0", "value", "{坏", TreeEdit.Kind.JSON)
        assertEquals("改后的标题", (TreeEdit.nodeAt(t2, "0") as TextNode).value)
        // JSON 往返无损
        val json = TreeEdit.treeToJson(t)
        val back = TreeEdit.treeFromJson(json)!!
        assertEquals(t.size, back.size)
        assertEquals("改后的标题", (back[0] as TextNode).value)
        assertTrue(back[1] is RowNode)
        // 盒子/列容器下钻
        val deep = listOf(BoxNode(children = listOf(ColumnNode(children = listOf(TextNode(value = "深"))))))
        assertEquals("深", (TreeEdit.nodeAt(deep, "0.0.0") as TextNode).value)
        assertNull(TreeEdit.treeFromJson("不是JSON"))
    }

    @Test
    fun `typeOf 与 sealed 判别名一致`() {
        assertEquals("text", TreeEdit.typeOf(TextNode()))
        assertEquals("row", TreeEdit.typeOf(RowNode()))
        assertEquals("box", TreeEdit.typeOf(BoxNode()))
    }
}
