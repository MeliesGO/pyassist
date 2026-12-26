package com.pyassist

import com.pyassist.engine.JsRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JS 执行器（无头 WebView 引擎）纯逻辑用例：用户代码包装契约 + 终态常量。真机渲染路径走装机冒烟。 */
class JsRunnerTest {

    @Test
    fun `用户代码包装 = async IIFE + finish 回传 + catch 兜底`() {
        val wrapped = JsRunner.wrapUserCode("console.log(1)")
        // 用户代码原样内嵌（evaluateJavascript 直评源码，无转义注入）
        assertTrue(wrapped.contains("console.log(1)"))
        // 顶层 await 语义：包在 async IIFE 里
        assertTrue(wrapped.startsWith("(async function(){"))
        // 完成/失败双通道回传宿主
        assertTrue(wrapped.contains("__jsHost.finish("))
        assertTrue(wrapped.contains("__jsHost.error("))
    }

    @Test
    fun `中断终态常量与总线映射契约稳定`() {
        // ExecutionBus 依赖该常量把中断映射为 TIMEOUT/KILLED；改名必须同步总线
        assertEquals("INTERRUPTED", JsRunner.STATUS_INTERRUPTED)
    }
}
