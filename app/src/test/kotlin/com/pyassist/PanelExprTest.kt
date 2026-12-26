package com.pyassist

import com.pyassist.ui.panel.PanelExpr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 面板表达式引擎 PanelExpr 回归（组合卡 visible / 场景步条件）：
 * ① isValid 只校验词法+语法，裸引用不被误杀；② truthy 假值词表与 PanelState.isOn 开词表对称；③ 一元负号（负数字面量）。
 */
class PanelExprTest {

    // ─── ① isValid：只校验能否解析，与求值结果无关 ───

    @Test
    fun `isValid passes bare state reference`() {
        // 空状态下 $power 求值为 null，但语法合法——此前被 eval==null 误杀，编辑器拦着不让存
        assertTrue(PanelExpr.isValid("\$power"))
        assertTrue(PanelExpr.isValid("(\$power)"))
        assertTrue(PanelExpr.isValid("!\$power"))
    }

    @Test
    fun `isValid passes comparisons and logic`() {
        assertTrue(PanelExpr.isValid("\$power == 'true'"))
        assertTrue(PanelExpr.isValid("\$temp >= -5"))
        assertTrue(PanelExpr.isValid("\$a != \"x\" && \$b < 3 || \$c == 'on'"))
        assertTrue(PanelExpr.isValid("")) // 空表达式合法（恒显）
    }

    @Test
    fun `isValid rejects broken syntax`() {
        assertFalse(PanelExpr.isValid("\$a ==")) // 比较符缺右操作数
        assertFalse(PanelExpr.isValid("(")) // 括号不完整
        assertFalse(PanelExpr.isValid("\$a &&")) // 逻辑符缺右操作数
        assertFalse(PanelExpr.isValid("\$")) // $ 后缺状态键名
        assertFalse(PanelExpr.isValid("\$a )")) // 多余右括号
    }

    // ─── ② truthy：与 PanelState.isOn（true/on/1/yes）对称的假值词表 ───

    @Test
    fun `truthy false words`() {
        assertFalse(PanelExpr.truthy(null))
        assertFalse(PanelExpr.truthy(false))
        assertFalse(PanelExpr.truthy(0))
        assertFalse(PanelExpr.truthy(0.0))
        assertFalse(PanelExpr.truthy(""))
        assertFalse(PanelExpr.truthy("False")) // 大小写不敏感
        assertFalse(PanelExpr.truthy("OFF"))
        assertFalse(PanelExpr.truthy("no"))
        assertFalse(PanelExpr.truthy("0"))
        assertFalse(PanelExpr.truthy("0.0")) // 数字字符串按数值解析后判 0
    }

    @Test
    fun `truthy true words`() {
        assertTrue(PanelExpr.truthy(true))
        assertTrue(PanelExpr.truthy(1))
        assertTrue(PanelExpr.truthy(-1.0))
        assertTrue(PanelExpr.truthy("1"))
        assertTrue(PanelExpr.truthy("on"))
        assertTrue(PanelExpr.truthy("2"))
        assertTrue(PanelExpr.truthy("yes"))
        assertTrue(PanelExpr.truthy("TRUE"))
    }

    // ─── ③ 一元负号：负数字面量可紧跟比较符/括号/逻辑符/表达式开头 ───

    @Test
    fun `negative literal comparison evaluates`() {
        val cold = mapOf("temp" to "-10")
        val warm = mapOf("temp" to "-3")
        assertEquals(true, PanelExpr.eval("\$temp < -5", cold))
        assertEquals(false, PanelExpr.eval("\$temp < -5", warm))
        assertEquals(true, PanelExpr.eval("-5 > \$temp", cold)) // 负号在表达式开头
        assertTrue(PanelExpr.visible("\$temp < -5", cold))
    }

    @Test
    fun `unary minus does not break binary minus`() {
        assertEquals(true, PanelExpr.eval("5 - 3 == 2", emptyMap()))
        assertEquals(true, PanelExpr.eval("\$a - 1 > 0", mapOf("a" to "3")))
        assertEquals(true, PanelExpr.eval("\$a - -1 == 4", mapOf("a" to "3")))
        // 负号可出现在 && 右侧与括号内
        assertEquals(true, PanelExpr.eval("\$power == 'on' && (\$temp < -5)", mapOf("power" to "on", "temp" to "-10")))
    }

    // ─── visible 语义不回归：空表达式恒显；解析失败/求值 null 恒隐藏 ───

    @Test
    fun `visible semantics unchanged`() {
        assertTrue(PanelExpr.visible("", emptyMap()))
        assertFalse(PanelExpr.visible("\$a ==", emptyMap())) // 解析失败 → 隐藏
        assertFalse(PanelExpr.visible("\$missing", emptyMap())) // 求值 null → 隐藏
        assertTrue(PanelExpr.visible("\$power", mapOf("power" to "on")))
        assertFalse(PanelExpr.visible("\$power", mapOf("power" to "off")))
        assertFalse(PanelExpr.visible("\$power", mapOf("power" to "0.0")))
    }
}
