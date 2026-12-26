package com.pyassist.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 画布类工具面调色板（WorkflowEditor 画布/节点/属性面板）：内容层的主题化收口。
 *
 * 画布是"贴地"的功能面（节点/连线/网格自绘，不走玻璃组件），无法直接读 colorScheme 的
 * 半透明表面色，因此整套语义色在此按主题成对定义；页面一律 [CanvasTokens.current] 取色，
 * 禁止在编辑器内写 Color(0x..) 字面量。深色板钉在 GitHub Dark（视觉与历史版本一致，零变化），
 * 浅色板为低饱和暖白底 + 深灰线框 + 语义强调色，文字级 token 全部满足 AAA 对比度。
 * 运行状态色（成功/失败等）仍走 [StatusColors]，不在本板内。
 */
class CanvasPalette(
    // 节点类型主色 / 头部淡底
    val trigger: Color,
    val triggerBg: Color,
    val action: Color,
    val actionBg: Color,
    val control: Color,
    val controlBg: Color,
    val data: Color,
    val dataBg: Color,
    // 画布底 / 网格线
    val canvasBg: Color,
    val grid: Color,
    // 节点体
    val nodeBg: Color,
    val nodeBorder: Color,
    val nodeSelected: Color,
    val nodeTitle: Color,
    // 连线
    val edge: Color,
    val edgeActive: Color,
    // 端口圆点
    val port: Color,
    val portConnected: Color,
    val portHover: Color,
    // 画布内文字灰阶
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    // 侧栏面板底 / 面板小节标题 / 危险动作按钮
    val panelBg: Color,
    val sectionTitle: Color,
    val danger: Color
)

/** 画布调色板入口：按 [LocalLiquidIsDark]（PyAssistTheme 注入）返回当前主题的色板。 */
object CanvasTokens {
    // 深色：GitHub Dark 原值钉死，视觉零变化
    val dark = CanvasPalette(
        trigger = Color(0xFF9E6A03),
        triggerBg = Color(0xFF1A1500),
        action = Color(0xFF1F6FEB),
        actionBg = Color(0xFF0D1A33),
        control = Color(0xFF8957E5),
        controlBg = Color(0xFF160D26),
        data = Color(0xFF238636),
        dataBg = Color(0xFF0D1A0F),
        canvasBg = Color(0xFF0D1117),
        grid = Color(0xFF21262D),
        nodeBg = Color(0xFF161B22),
        nodeBorder = Color(0xFF30363D),
        nodeSelected = Color(0xFF58A6FF),
        nodeTitle = Color.White,
        edge = Color(0xFF30363D),
        edgeActive = Color(0xFF58A6FF),
        port = Color(0xFF484F58),
        portConnected = Color(0xFF58A6FF),
        portHover = Color(0xFF58A6FF),
        textPrimary = Color(0xFFC9D1D9),
        textSecondary = Color(0xFF8B949E),
        textMuted = Color(0xFF484F58),
        panelBg = Color(0xFF161B22),
        sectionTitle = Color(0xFF58A6FF),
        danger = Color(0xFFDA3633)
    )

    // 浅色：低饱和暖白底 + 深灰线框 + 语义强调色（文字级 token 均 AAA）
    val light = CanvasPalette(
        trigger = Color(0xFF9A6700),
        triggerBg = Color(0xFFFBF1DC),
        action = Color(0xFF0969DA),
        actionBg = Color(0xFFE9F1FC),
        control = Color(0xFF8250DF),
        controlBg = Color(0xFFF4EDFC),
        data = Color(0xFF1A7F37),
        dataBg = Color(0xFFE7F3E9),
        canvasBg = Color(0xFFF7F5F1),
        grid = Color(0xFFE4E1DB),
        nodeBg = Color(0xFFFFFFFF),
        nodeBorder = Color(0xFF6E6A63),
        nodeSelected = Color(0xFF0969DA),
        nodeTitle = Color(0xFF1F2328),
        edge = Color(0xFF7A756D),
        edgeActive = Color(0xFF0969DA),
        port = Color(0xFF8A857D),
        portConnected = Color(0xFF0969DA),
        portHover = Color(0xFF0969DA),
        textPrimary = Color(0xFF1F2328),
        textSecondary = Color(0xFF59636E),
        textMuted = Color(0xFF6E7781),
        panelBg = Color(0xFFFBFAF7),
        sectionTitle = Color(0xFF0969DA),
        danger = Color(0xFFCF222E)
    )

    /** 当前主题的画布调色板（WorkflowEditor 及各画布类工具面一律经此取色）。 */
    @Composable
    fun current(): CanvasPalette = if (LocalLiquidIsDark.current) dark else light
}
