package com.pyassist.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.pyassist.ui.theme.liquid.LiquidBottomTab
import com.pyassist.ui.theme.liquid.LiquidBottomTabs
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy

/**
 * 液态玻璃设计系统（原生 Compose 侧，对标 iOS 26 Liquid Glass，与 assets/webapp_shell/liquid.css 同源 token）：
 * - [LiquidAurora]：全局极光底，由 PyAssistTheme 自动铺设在内容之下，页面零感知
 * - [ContentCard]：独立内容件（平面实底 + 发丝边 + 6dp 小圆角，无投影），仅真正独立的对象用
 * - [ContentSection]：平面分组（无壳无底，行落在环境底上 + 通栏发丝分割线），替代圆角组卡
 * - [HeroCard]：开放排版头区（无壳无底，大号展示字直接落在环境底上），每屏 ≤2 处
 * - [GlassCard]：已废弃 → [ContentCard]（历史名，见三层模型纪律）
 * - [LiquidSegmented]：玻璃分段控件（胶囊容器 + 滑动选中 pill），替代 TabRow 下划线
 * - [LiquidTabBar]：浮动胶囊底栏（脱边、光谱描边、滑动玻璃泡选中态），替代 M3 NavigationBar
 * - [GlassDialog]：玻璃对话框（AlertDialog 换壳，跨窗口采样），替代裸 M3 AlertDialog
 * - [GlassChip]：玻璃小胶囊（chips/建议条/技能入口统一形态），替代裸 Surface 奶片
 * - [StatusChip]：内容层只读状态徽标（语义色染色小奶片），替代各页自写的 Surface 徽标
 * - [GlassIconButton]：玻璃圆形图标按钮（40dp 纯光学玻璃零填充 + InteractiveHighlight 光斑按压），替代裸 IconButton
 * - [Modifier.contentCardMaterial]：ContentCard 同款材质 Modifier（自管交互的容器复用）
 * - [Modifier.glassDrawerMaterial]：玻璃抽屉 sheet 材质（页内浮层，采极光层）
 * - [Modifier.bottomBarScrollSink]：一级页主列表滚动上报（底栏随滚动收小/恢复）
 * - [topBarScrollProgress]：顶栏 scroll edge 进度源（LazyList/Grid/Scroll 三态适配）
 *
 * ┌─ 三层模型使用纪律（Apple Liquid Glass，明文强制） ──────────────────────────
 * │ 功能层（导航/顶栏/弹窗/菜单/FAB/搜索框/输入栏/抽屉/小胶囊）= 真玻璃（drawBackdrop 折射）：
 * │   LiquidTabBar · LiquidTopBar · GlassDialog · GlassDropdownMenu · GlassModalBottomSheet ·
 * │   LiquidGlassFab · LiquidSegmented · GlassChip · GlassIconButton · glassDrawerMaterial ·
 * │   LiquidInputBar · GlassTextField（玻璃搜索框 · AI 输入栏胶囊统一收编）
 * │ 内容层（卡片/列表项/消息流内嵌卡）= 实底 elevated 面（零光学，禁 drawBackdrop）：
 * │   ContentCard · contentCardMaterial · ContentSection · ContentSectionRow · HeroCard（例外）
 * │ 背景层（极光/壁纸）= 从内容卡缝隙透出，不靠内容卡透明
 * │ 规则：
 * │   1. 新页面只准从这三组选件；功能层禁止裸 M3 组件（Card/TopAppBar/FAB/AlertDialog/DrawerSheet…）
 * │   2. 内容层禁止 drawBackdrop/blur/lens/色差（滚动性能与阅读优先，分层靠色阶+缝隙）
 * │   3. 同质多行收 [ContentSection]（inset-grouped），禁止一行一张卡
 * │   4. 材质参数只在本文件维护，页面禁止自调 drawBackdrop 参数另起炉灶
 * │   5. 🔴 红线：[LocalLiquidBackdrop]（主窗口层，包裹整个 NavHost）只能被独立窗口/层外浮层
 * │      采样（Dialog/DropdownMenu/Popup/ModalBottomSheet，或底栏等层外 overlay）；
 * │      NavHost 内容内部禁用——采样含自身内容的层 = 绘制层自引用，RenderThread 无限递归
 * │      SIGSEGV（2026-09-15 AI 抽屉真机事故）。页内组件一律采 [LocalLiquidGlassBackdrop]（极光层）。
 * └───────────────────────────────────────────────────────────────────────────
 *
 * 明暗两套透明度经 [LocalLiquidIsDark]（PyAssistTheme 注入）自动适配，页面不写死颜色。
 * 底栏材质引擎为 Kyant backdrop（vibrancy + blur + lens 边缘折射）：卡片采样层 =
 * PyAssistTheme 全局注入的极光层（[LocalLiquidGlassBackdrop]，全 App 卡片透极光壁纸）；
 * 浮层（底栏/菜单/弹层/FAB）采样层在 PyNavHost（极光底 + NavHost 内容整体 layerBackdrop）——
 * 两套采样层互不嵌套（卡片在浮层层内但采的是极光层，不自我采样）。
 */

/** 是否深色液态主题（PyAssistTheme 按当前色板注入）。 */
val LocalLiquidIsDark = compositionLocalOf { true }

/** 页内玻璃组件（卡片/分段控件等）的采样层：由宿主注入（面板页=「内容+面板玻璃面」合成层）；null = 渐变保底。 */
val LocalLiquidGlassBackdrop = compositionLocalOf<Backdrop?> { null }



/** 设计 token（石墨编辑感视觉系统：低饱和中性色 + 单一靛蓝强调）。 */
object LiquidTokens {
    val AccentBlue = Color(0xFF6F86E8)
    val AccentPurple = Color(0xFF8B7BD8)
    val AccentTeal = Color(0xFF5BA8A0)
    val AccentPink = Color(0xFFC4879A)
    val AccentAmber = Color(0xFFC99A62)
    val BgDeep = Color(0xFF0A0C10)
    val BgLight = Color(0xFFF7F7F4)

    /** 代码块语法高亮（柔化深色 Monokai 调色，明暗底均可读）；页面禁写裸 Color 字面量。 */
    val CodeKeyword = Color(0xFF7AA2D6)
    val CodeString = Color(0xFFC99482)
    val CodeComment = Color(0xFF7E9A78)
    val CodeNumber = Color(0xFFA8C29A)

    /** 行内代码底色：深色白 10%，浅色黑 6%。 */
    fun inlineCodeBackground(dark: Boolean): Color =
        if (dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)

    /** 品牌主渐变（低饱和靛蓝，强调按钮/头像等点睛处用）。 */
    val AccentGradient: Brush = Brush.linearGradient(
        listOf(Color(0xFF5268D6), Color(0xFF7280D8))
    )

    /** 玻璃填充：深色=白 7%，浅色=白 58%。 */
    fun glassFill(dark: Boolean): Color =
        if (dark) Color.White.copy(alpha = 0.07f) else Color.White.copy(alpha = 0.58f)

    /** 发丝描边：深色=白 11%，浅色=墨 8%。 */
    fun glassBorder(dark: Boolean): Color =
        if (dark) Color.White.copy(alpha = 0.11f) else Color(0xFF15181D).copy(alpha = 0.08f)

    /** 玻璃纵向渐变填充（极轻厚度受光）：深色 白8%→4%，浅色 白72%→54%。 */
    fun glassFillBrush(dark: Boolean): Brush =
        if (dark) Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.08f), Color.White.copy(alpha = 0.04f))
        ) else Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.72f), Color.White.copy(alpha = 0.54f))
        )

    /** 中性发丝描边（替换高亮光谱边，避免廉价塑料反光）；strong 用于浮层主件。 */
    fun specularBorderBrush(dark: Boolean, strong: Boolean = false): Brush {
        val c = if (dark) {
            Color.White.copy(alpha = if (strong) 0.18f else 0.11f)
        } else {
            Color(0xFF15181D).copy(alpha = if (strong) 0.12f else 0.07f)
        }
        return Brush.linearGradient(listOf(c, c))
    }
}

/** 环境光底：深色为石墨夜空 + 极轻靛蓝/灰紫/青灰柔光，浅色为暖纸底 + 低对比晨光，
 *  只提供氛围与层次，不再使用高饱和多色极光抢戏。 */
@Composable
fun LiquidAurora(modifier: Modifier = Modifier) {
    val dark = LocalLiquidIsDark.current
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (dark) {
            drawRect(
                Brush.verticalGradient(
                    listOf(Color(0xFF090B0E), Color(0xFF0C0F14), Color(0xFF090B0E))
                )
            )
            // 左上：冷靛蓝薄雾
            drawRect(
                Brush.radialGradient(
                    listOf(
                        Color(0xFF5C6FC7).copy(alpha = 0.18f),
                        Color(0xFF5C6FC7).copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.05f, h * 0.0f),
                    radius = w * 0.95f
                )
            )
            // 右上：灰紫余韵
            drawRect(
                Brush.radialGradient(
                    listOf(Color(0xFF8A7DB8).copy(alpha = 0.10f), Color.Transparent),
                    center = Offset(w * 0.95f, h * 0.10f),
                    radius = w * 0.78f
                )
            )
            // 左下：青灰收边
            drawRect(
                Brush.radialGradient(
                    listOf(Color(0xFF3F7E88).copy(alpha = 0.09f), Color.Transparent),
                    center = Offset(w * 0.15f, h * 1.03f),
                    radius = w * 0.85f
                )
            )
        } else {
            drawRect(
                Brush.verticalGradient(
                    listOf(Color(0xFFF7F7F4), Color(0xFFF2F3F0), Color(0xFFF6F6F3))
                )
            )
            // 左上：晨雾冷蓝
            drawRect(
                Brush.radialGradient(
                    listOf(
                        Color(0xFF8C9DE0).copy(alpha = 0.13f),
                        Color(0xFF8C9DE0).copy(alpha = 0.04f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.05f, h * 0.0f),
                    radius = w * 0.95f
                )
            )
            // 右上：淡灰紫
            drawRect(
                Brush.radialGradient(
                    listOf(Color(0xFFC9BEDD).copy(alpha = 0.10f), Color.Transparent),
                    center = Offset(w * 0.95f, h * 0.12f),
                    radius = w * 0.78f
                )
            )
            // 左下：浅青灰
            drawRect(
                Brush.radialGradient(
                    listOf(Color(0xFFA7CFC9).copy(alpha = 0.10f), Color.Transparent),
                    center = Offset(w * 0.15f, h * 1.03f),
                    radius = w * 0.85f
                )
            )
        }
    }
}

/** 内容面填充：中性实底（暖纸白/石墨灰），零光学采样。 */
@Composable
private fun contentCardFillBrush(containerColor: Color): Brush {
    val solid = if (containerColor != Color.Transparent) containerColor
    else MaterialTheme.colorScheme.surfaceContainer
    return Brush.linearGradient(listOf(solid, solid))
}

/** 内容面发丝边：中性 outlineVariant（elevated 时改用 outline 提高一档对比）。 */
@Composable
private fun contentCardBorderBrush(elevated: Boolean): Brush {
    val c = if (elevated) MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.outlineVariant
    return Brush.linearGradient(listOf(c, c))
}

/** 内容面：实底填充 + 发丝描边 + 按压微暗（无投影、无光学采样）——平面编辑感，深度靠边线不靠阴影。 */
@Composable
private fun Modifier.contentCardSurface(
    shape: Shape,
    containerColor: Color,
    elevated: Boolean,
    pressed: Boolean = false
): Modifier {
    val dark = LocalLiquidIsDark.current
    val overlay = if (pressed) {
        if (dark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.03f)
    } else Color.Transparent
    return this
        .clip(shape)
        .background(contentCardFillBrush(containerColor), shape)
        .then(if (overlay != Color.Transparent) Modifier.background(overlay, shape) else Modifier)
        .border(0.5.dp, contentCardBorderBrush(elevated), shape)
}

/**
 * 内容卡 modifier（平面实底面，零光学）：小圆角裁剪 + 实底填充 + 发丝描边，无投影。
 * 不 drawBackdrop/blur/lens——内容层性能预算接近纯填充；点击反馈由调用方自理（或用 [ContentCard] 重载）。
 */
@Composable
fun Modifier.contentCardMaterial(
    shape: Shape,
    containerColor: Color = Color.Transparent,
    elevated: Boolean = false
): Modifier = contentCardSurface(shape, containerColor, elevated)

/**
 * 内容卡（独立内容件）：平面实底 + 发丝边 + 6dp 小圆角，无投影无渐变——编辑式平面语言。
 * 仅用于真正独立的对象（人格卡/提案卡/宫格磁贴）；同质多行一律 [ContentSection] 平面分组。
 * containerColor 传非透明色时作语义染色填充。
 */
@Composable
fun ContentCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraSmall,
    containerColor: Color = Color.Transparent,
    elevated: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier.contentCardSurface(shape, containerColor, elevated),
        content = content
    )
}

/** 内容卡（可点击）：按压反馈=表面微暗（平面语言不做缩放弹跳）。 */
@Composable
fun ContentCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraSmall,
    containerColor: Color = Color.Transparent,
    elevated: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Column(
        modifier = modifier
            .contentCardSurface(shape, containerColor, elevated, pressed)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
        content = content
    )
}

/**
 * 平面分组（编辑式列表段）：无壳无底无圆角——行直接落在环境底上，行间发丝分割线用
 * [ContentSectionDivider]，段标题用 [ContentSectionHeader]（过线标题 + 通栏细线）。
 * 同质多行（设置组/列表段）一律走这里，禁止一行一张卡。
 */
@Composable
fun ContentSection(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraSmall,
    containerColor: Color = Color.Transparent,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = if (containerColor == Color.Transparent) modifier
        else modifier.contentCardSurface(shape, containerColor, elevated = false),
        content = content
    )
}

/** 分组内行（无壳、与页面边距对齐）：按压缩微高亮；onClick 为 null 时不可点、由调用方自理交互。 */
@Composable
fun ContentSectionRow(
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 0.dp, vertical = 14.dp),
    content: @Composable RowScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val dark = LocalLiquidIsDark.current
    val background = if (pressed) {
        Modifier.background(
            if (dark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.035f)
        )
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(background)
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(contentPadding),
        content = content
    )
}

/**
 * 分组过线标题（编辑式 overline + 通栏发丝线）：小字号宽字距的次级标题压在细线上，
 * 右侧动作保留品牌色可点；与行内容同一左对齐基线（页面边距）。
 */
@Composable
fun ContentSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 20.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    letterSpacing = 1.4.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (action != null && onAction != null) {
                Text(
                    action,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(onClick = onAction)
                        .padding(start = 8.dp, top = 4.dp, bottom = 4.dp)
                )
            }
        }
        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

/**
 * 分组内发丝分割线：0.5dp 通栏（与行内容同基线）；带头像/图标行可传 startIndent 缩进对齐标题。
 */
@Composable
fun ContentSectionDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 0.dp
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

/**
 * 列表行前置图标（内容层统一视觉锚点）：裸矢量图标，无底色无描边无方盒——
 * 编辑式平面语言里图标是排版的一部分，不是徽章。状态类行可传语义色 tint。
 */
@Composable
fun LeadingIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    size: Dp = 34.dp,
    iconSize: Dp = 20.dp,
    shape: Shape = RoundedCornerShape(9.dp)
) {
    Box(
        modifier = modifier.size(width = iconSize, height = size),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize)
        )
    }
}

/** 空态占位（裸图标 + 标题 + 说明）：列表无内容时居中呈现，替代裸露的一行灰字。 */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    hint: String = "",
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        LeadingIconBadge(
            icon = icon,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = 48.dp,
            iconSize = 32.dp
        )
        Spacer(Modifier.height(14.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        if (hint.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * 开放排版头区（内容层例外）：无壳无底无投影——大号展示字 + 过线小标直接落在环境底上，
 * 编辑式首页/概览页的头版。仅限每屏 ≤2 处；需要实体面板的独立对象用 [ContentCard]。
 * containerColor 传非透明色时退化为平面实底面板（锁屏等居中场景）。
 */
@Composable
fun HeroCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraSmall,
    containerColor: Color = Color.Transparent,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = if (containerColor == Color.Transparent) modifier
        else modifier.contentCardSurface(shape, containerColor, elevated = false),
        content = content
    )
}

/**
 * 玻璃卡片：已废弃 → [ContentCard]（内容层禁实时折射，见三层模型纪律）。
 * 需要静态玻璃观感的悬浮件请用 [HeroCard]。
 */
@Deprecated(
    message = "内容层改用 ContentCard（实底零光学）；静态玻璃观感用 HeroCard",
    replaceWith = ReplaceWith(
        "ContentCard(modifier, shape, containerColor, elevated = false, content)",
        "com.pyassist.ui.theme.ContentCard"
    )
)
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    containerColor: Color = Color.Transparent,
    content: @Composable ColumnScope.() -> Unit
) {
    ContentCard(modifier = modifier, shape = shape, containerColor = containerColor, content = content)
}

/**
 * 玻璃卡片（可点击）：已废弃 → [ContentCard] 重载。
 */
@Deprecated(
    message = "内容层改用 ContentCard（实底零光学）；静态玻璃观感用 HeroCard",
    replaceWith = ReplaceWith(
        "ContentCard(onClick, modifier, shape, containerColor, elevated = true, content)",
        "com.pyassist.ui.theme.ContentCard"
    )
)
@Composable
fun GlassCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    containerColor: Color = Color.Transparent,
    content: @Composable ColumnScope.() -> Unit
) {
    ContentCard(onClick = onClick, modifier = modifier, shape = shape, containerColor = containerColor, content = content)
}

/** 卡片玻璃材质 Modifier：已废弃 → [Modifier.contentCardMaterial]。 */
@Deprecated(
    message = "内容层改用 contentCardMaterial（实底零光学）",
    replaceWith = ReplaceWith(
        "this.contentCardMaterial(shape, containerColor)",
        "com.pyassist.ui.theme.contentCardMaterial"
    )
)
@Composable
fun Modifier.glassCardMaterial(
    shape: Shape,
    containerColor: Color = Color.Transparent
): Modifier = contentCardMaterial(shape, containerColor)

/** 主窗口玻璃采样层（PyNavHost 注入）：Popup/Dialog 是独立窗口，浮层借此跨窗口采样主窗口内容。null = 宿主无采样层（回退磨砂渐变）。 */
val LocalLiquidBackdrop = compositionLocalOf<Backdrop?> { null }

/**
 * 玻璃下拉菜单：material3 DropdownMenu 换壳。
 * 有采样层（[LocalLiquidBackdrop]）→ 真·液态玻璃（vibrancy + blur + lens 折射，跨窗口采样主窗口内容）；
 * 无采样层 → 高不透明度磨砂渐变保底。全 App 下拉一律走这里，禁止裸用 material3 DropdownMenu。
 */
@Composable
fun GlassDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val dark = LocalLiquidIsDark.current
    val shape = RoundedCornerShape(14.dp)
    val backdrop = LocalLiquidBackdrop.current
    val sheetSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    if (backdrop == null) {
        // 保底：厚磨砂渐变（独立 Activity 等无采样层宿主）；Surface 内部负责圆角裁剪
        val fill = Brush.verticalGradient(
            listOf(
                MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f)
            )
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier.background(fill, shape),
            offset = offset,
            shape = shape,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            shadowElevation = 10.dp,
            border = BorderStroke(0.5.dp, LiquidTokens.specularBorderBrush(dark)),
            content = content
        )
        return
    }
    // 真·液态玻璃：跨窗口采样主窗口内容（坐标补偿见 rememberCrossWindowCompensation）
    val compensation = rememberCrossWindowCompensation()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                blur(16f.dp.toPx())
                lens(2f.dp.toPx(), 8f.dp.toPx())
            },
            highlight = { Highlight.Plain },
            shadow = { Shadow(alpha = if (dark) 0.24f else 0.10f) },
            onDrawBackdrop = compensation,
            onDrawSurface = {
                drawRect(sheetSurface.copy(alpha = if (dark) 0.97f else 0.99f))
            }
        ).border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape),
        offset = offset,
        shape = shape,
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = null,
        content = content
    )
}

/** 从 Context 链上找回宿主 Activity（Popup 的 context 可能是包了一层的 wrapper）。 */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * 跨窗口采样补偿：弹层（Popup/Dialog 是独立窗口）用主窗口 layerBackdrop 采样时，
 * 库内坐标以各窗口原点为基准，这里补偿两窗屏幕原点差（绘制期实时读取，分屏/小窗也对）。
 */
@Composable
private fun rememberCrossWindowCompensation(): DrawScope.(DrawScope.() -> Unit) -> Unit {
    val view = LocalView.current
    val mainDecor = remember(view) { view.context.findActivity()?.window?.decorView }
    return remember(view) {
        val compensation: DrawScope.(DrawScope.() -> Unit) -> Unit = { drawIt ->
            val popupOrigin = IntArray(2).also { view.getLocationOnScreen(it) }
            val mainOrigin = IntArray(2).also { (mainDecor ?: view).getLocationOnScreen(it) }
            withTransform({
                translate(
                    (mainOrigin[0] - popupOrigin[0]).toFloat(),
                    (mainOrigin[1] - popupOrigin[1]).toFloat()
                )
            }) { drawIt() }
        }
        compensation
    }
}

/**
 * 玻璃底部弹层：material3 ModalBottomSheet 换壳，与 [GlassDropdownMenu] 同一材质体系
 * （真·液态玻璃优先，无采样层回退磨砂渐变）。全 App 底部弹层一律走这里。
 *
 * ⚠️ 不能走 ModalBottomSheet 的 modifier 参数：m3 内部把它应用在全屏容器上，玻璃会罩住整屏。
 * 故玻璃面裹在内容层；dragHandle 收进玻璃内绘制，保证玻璃完整覆盖到顶部圆角。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    content: @Composable ColumnScope.() -> Unit
) {
    val dark = LocalLiquidIsDark.current
    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val backdrop = LocalLiquidBackdrop.current
    val sheetSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val glassBody = if (backdrop != null) {
        val compensation = rememberCrossWindowCompensation()
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                blur(16f.dp.toPx())
                lens(2f.dp.toPx(), 10f.dp.toPx())
            },
            highlight = { Highlight.Plain },
            shadow = { Shadow(alpha = if (dark) 0.24f else 0.10f) },
            onDrawBackdrop = compensation,
            onDrawSurface = {
                drawRect(sheetSurface.copy(alpha = if (dark) 0.97f else 0.99f))
            }
        ).border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape)
    } else {
        // 保底：厚磨砂渐变（独立 Activity 等无采样层宿主）
        Modifier.background(
            Brush.verticalGradient(
                listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                    MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f)
                )
            ),
            shape
        )
    }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        shape = shape,
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        dragHandle = null
    ) {
        Column(Modifier.fillMaxWidth().then(glassBody)) {
            // 把手居中（stock 是 sheet 内部 Column 居中的，收进玻璃层后需自己居中）
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                BottomSheetDefaults.DragHandle()
            }
            content()
        }
    }
}

/**
 * 玻璃对话框：material3 AlertDialog 换壳（Apple Liquid Glass regular 变体：vibrancy + blur 14dp
 * + lens(12,20)，圆角 28dp = PyShapes.extraLarge）。
 * AlertDialog 是独立 Window——采样必须走 [LocalLiquidBackdrop]（主窗口 layerBackdrop）+
 * 跨窗口坐标补偿（同 [GlassDropdownMenu] 方案）；无采样层 → 厚磨砂渐变保底（明暗均有可读性）。
 * 全 App 弹窗一律走这里，禁止裸用 material3 AlertDialog。
 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties()
) {
    GlassDialog(onDismissRequest = onDismissRequest, modifier = modifier, properties = properties) {
        title?.let {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) { it() }
            }
            Spacer(Modifier.height(16.dp))
        }
        text?.let {
            // weight(fill=false)：长内容超高时压按钮区之前先压文本区（与 M3 AlertDialog 同策略）
            Box(Modifier.weight(1f, fill = false)) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) { it() }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            dismissButton?.invoke()
            confirmButton()
        }
    }
}

/** [GlassDialog] slots 版：整段内容自定义（复杂表单/列表等），仅提供玻璃壳 + 24dp 内边距。 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(),
    content: @Composable ColumnScope.() -> Unit
) {
    val dark = LocalLiquidIsDark.current
    val shape = RoundedCornerShape(22.dp)
    val backdrop = LocalLiquidBackdrop.current
    val dialogSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val glassBody = if (backdrop != null) {
        val compensation = rememberCrossWindowCompensation()
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                blur(16f.dp.toPx())
                lens(2f.dp.toPx(), 8f.dp.toPx())
            },
            highlight = { Highlight.Plain },
            shadow = { Shadow(alpha = if (dark) 0.24f else 0.10f) },
            onDrawBackdrop = compensation,
            onDrawSurface = {
                drawRect(dialogSurface.copy(alpha = if (dark) 0.97f else 0.99f))
            }
        ).border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape)
    } else {
        // 保底：厚磨砂渐变（独立 Activity/锁屏等无采样层宿主）
        Modifier
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                        MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f)
                    )
                ),
                shape
            )
            .border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape)
    }
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        Surface(
            modifier = modifier
                .widthIn(min = 280.dp, max = 560.dp)
                .then(glassBody),
            shape = shape,
            color = Color.Transparent,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Column(Modifier.padding(24.dp), content = content)
        }
    }
}

/**
 * 玻璃抽屉 sheet 材质（功能层浮层，与 [GlassDialog] 同参数：vibrancy + blur 14dp + lens(12,20)）。
 * ⚠️ 采样源必须是 [LocalLiquidGlassBackdrop]（Theme.kt 极光层，不含抽屉自身）——抽屉 sheet 在
 * NavHost 内容内部，采 [LocalLiquidBackdrop]（PyNavHost 层，包裹整个 NavHost）会构成绘制层自引用，
 * RenderThread 无限递归 SIGSEGV（2026-09-15 真机事故：ModalNavigationDrawer 关闭态也离屏组合抽屉，
 * 进 AI 页即崩）。极光层在内容层之外，抽屉不在其中，采样安全；无采样层 → 厚磨砂渐变保底。
 * 用于 ModalDrawerSheet 的 modifier 参数（sheet 内部 Surface 负责按 shape 裁剪内容）。
 */
@Composable
fun Modifier.glassDrawerMaterial(shape: Shape): Modifier {
    val dark = LocalLiquidIsDark.current
    val backdrop = LocalLiquidGlassBackdrop.current
    val drawerSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    return if (backdrop != null) this.then(
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                blur(16f.dp.toPx())
                lens(2f.dp.toPx(), 10f.dp.toPx())
            },
            highlight = { Highlight.Plain },
            shadow = { Shadow(alpha = if (dark) 0.24f else 0.10f) },
            onDrawSurface = {
                drawRect(drawerSurface.copy(alpha = if (dark) 0.97f else 0.99f))
            }
        ).border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape)
    ) else this
        .background(
            Brush.verticalGradient(
                listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                    MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f)
                )
            ),
            shape
        )
        .border(0.6.dp, LiquidTokens.specularBorderBrush(dark, strong = true), shape)
}

/** 小胶囊材质（功能层小件）：中性磨砂 + 极轻折射；selected 叠 primary 12% 轻染；
 *  无采样层 → 中性实底保底。 */
@Composable
private fun glassChipMaterial(shape: Shape, selected: Boolean): Modifier {
    val dark = LocalLiquidIsDark.current
    val glass = LocalLiquidGlassBackdrop.current
    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surfaceContainerHigh
    val borderColor = if (selected) primary.copy(alpha = 0.34f)
    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 0.85f else 1f)
    val tint = if (selected) primary.copy(alpha = 0.12f) else Color.Transparent
    if (glass != null) return Modifier.drawBackdrop(
        backdrop = glass,
        shape = { shape },
        effects = {
            blur(8f.dp.toPx())
            lens(2f.dp.toPx(), 6f.dp.toPx())
        },
        highlight = { Highlight.Plain },
        shadow = null,
        onDrawSurface = {
            drawRect(surface.copy(alpha = if (dark) 0.82f else 0.90f))
            if (tint != Color.Transparent) drawRect(tint)
        }
    ).border(0.6.dp, borderColor, shape)
    return Modifier
        .background(
            if (tint != Color.Transparent) tint else surface.copy(alpha = 0.90f),
            shape
        )
        .border(0.6.dp, borderColor, shape)
}

/**
 * 玻璃小胶囊（功能层小件统一形态：建议条 / 技能入口 / 分组切换等 chips）：胶囊圆角（默认 50%）、
 * 最小高 32dp、内容自撑；支持长按；selected = primary 轻染选中态。替代裸 Surface 奶片。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GlassChip(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    shape: Shape = CircleShape,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .heightIn(min = 32.dp)
            .then(glassChipMaterial(shape, selected))
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(contentPadding),
        contentAlignment = Alignment.CenterStart
    ) { content() }
}

/** [GlassChip] 便捷版：文本 + 可选 leading 图标槽位（小尺寸图标，建议 14-18dp）。 */
@Composable
fun GlassChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null
) {
    GlassChip(onClick = onClick, modifier = modifier, onLongClick = onLongClick, selected = selected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            leadingIcon?.invoke()
            Text(
                text,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = if (leadingIcon != null) 6.dp else 0.dp)
            )
        }
    }
}

/**
 * 状态徽标（内容层只读小奶片）：语义色低透明染色 + 同色细描边，质感对齐 [GlassChip] 但无点击。
 * 用于列表/卡片内的状态标记（运行中/成功/失败、触发类型、预装、通道等）——各页一律用本件，
 * 禁止再自写 Surface 奶片。需要可点 chips 用 [GlassChip]。
 */
@Composable
fun StatusChip(label: String, color: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(color.copy(alpha = 0.10f))
            .border(0.5.dp, color.copy(alpha = 0.22f), shape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 顶栏按钮专用采样层（页内录制层模式）：由 [LiquidTopBar] 的 backdrop 参数注入，
 *  [GlassIconButton] 优先采它（页内列表层，真折射）；null = 回退 [LocalLiquidGlassBackdrop] 极光层。 */
private val LocalTopBarButtonsBackdrop = compositionLocalOf<Backdrop?> { null }

/**
 * 玻璃圆形图标按钮（功能层小件，纯光学液态玻璃版）：视觉 40dp 圆形，命中区 48dp
 * （外层透明点击盒，对齐 Material 最低触控目标，外观不变）。
 * 采样优先级：显式 [backdrop] 参数 > [LocalTopBarButtonsBackdrop]（顶栏注入的页内列表层）
 * > [LocalLiquidGlassBackdrop]（极光层）；全空 → 完全透明（只留字形，不回退磨砂填充）。
 * 材质 = 纯光学效果零填充（对齐 catalog LiquidButton/底栏旋钮参数族，按 40dp 圆钮比例缩小）：
 * blur 4dp + 色差透镜 lens(8+6p, 12+8p, chromaticAberration=true) + Highlight.Default(alpha 0.35+0.65p)
 * + InnerShadow/Shadow 微投影（p=按压进度渐强）；**无 onDrawSurface 罩染、无 vibrancy**
 * （罩染白层/vibrancy 提极光蓝紫饱和度 = 真机"紫色圆盘"观感的来源，目标是透明玻璃片）；
 * 按压反馈 = InteractiveHighlight 光斑（AGSL 径向光斑跟随触点）+ 整体 1→1.1 扩张。
 * 禁用态降 alpha。顶栏/工具行图标钮统一形态。
 */
@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    backdrop: Backdrop? = null,
    content: @Composable () -> Unit
) {
    val glass = backdrop ?: LocalTopBarButtonsBackdrop.current ?: LocalLiquidGlassBackdrop.current
    val dark = LocalLiquidIsDark.current
    val discColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val discBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 0.85f else 1f)
    val animationScope = androidx.compose.runtime.rememberCoroutineScope()
    val interactiveHighlight = remember(animationScope) {
        com.pyassist.ui.theme.liquid.InteractiveHighlight(animationScope = animationScope)
    }
    // 命中区 48dp：外层透明盒承接点击/按压手势；内层 36dp 中性磨砂圆钮承担视觉。
    Box(
        modifier = modifier
            .size(48.dp)
            .clickable(
                interactionSource = null,
                indication = null,
                role = androidx.compose.ui.semantics.Role.Button,
                enabled = enabled,
                onClick = onClick
            )
            .then(if (enabled) interactiveHighlight.gestureModifier else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .alpha(if (enabled) 1f else 0.38f)
                .graphicsLayer {
                    val s = 1f + 0.04f * interactiveHighlight.pressProgress
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .then(
                    if (glass != null) Modifier.drawBackdrop(
                        backdrop = glass,
                        shape = { CircleShape },
                        effects = {
                            blur(8f.dp.toPx())
                            lens(2f.dp.toPx(), 5f.dp.toPx())
                        },
                        highlight = { Highlight.Plain },
                        innerShadow = { InnerShadow(radius = 3f.dp, alpha = 0.10f) },
                        shadow = { Shadow(alpha = 0.10f + 0.16f * interactiveHighlight.pressProgress) },
                        onDrawSurface = {
                            drawRect(discColor.copy(alpha = if (dark) 0.80f else 0.92f))
                        }
                    ) else Modifier.background(discColor.copy(alpha = 0.92f), CircleShape)
                )
                .border(0.6.dp, discBorder, CircleShape)
                .then(interactiveHighlight.modifier),
            contentAlignment = Alignment.Center
        ) { content() }
    }
}

/** 分段控件：中性磨砂胶囊容器 + 实底轻浮选中块，无高饱和/full-spectrum 反光。 */
@Composable
fun LiquidSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    require(options.isNotEmpty()) { "LiquidSegmented 至少一个选项" }
    val dark = LocalLiquidIsDark.current
    val shape = RoundedCornerShape(12.dp)
    val glass = LocalLiquidGlassBackdrop.current
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val pillColor = MaterialTheme.colorScheme.surfaceContainer
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 0.85f else 1f)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .then(
                if (glass != null) Modifier.drawBackdrop(
                    backdrop = glass,
                    shape = { shape },
                    effects = {
                        blur(12f.dp.toPx())
                        lens(2f.dp.toPx(), 8f.dp.toPx())
                    },
                    highlight = { Highlight.Plain },
                    shadow = { Shadow(alpha = if (dark) 0.20f else 0.07f) },
                    onDrawSurface = { drawRect(trackColor.copy(alpha = if (dark) 0.86f else 0.92f)) }
                ).border(0.6.dp, borderColor, shape) else Modifier
                    .background(trackColor.copy(alpha = 0.92f), shape)
                    .border(0.6.dp, borderColor, shape)
            )
    ) {
        val segWidth = maxWidth / options.size
        val pillX by animateDpAsState(
            targetValue = segWidth * selectedIndex.coerceIn(0, options.size - 1),
            animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium),
            label = "segPill"
        )
        val pillShape = RoundedCornerShape(9.dp)
        // 滑动选中块：实底 + 发丝边 + 1dp 微投影，强调清晰而非亮面反光
        Box(
            modifier = Modifier
                .offset { IntOffset(pillX.roundToPx(), 0) }
                .padding(3.dp)
                .width(segWidth - 6.dp)
                .fillMaxHeight()
                .shadow(
                    1.dp, pillShape, clip = false,
                    ambientColor = Color.Black.copy(alpha = if (dark) 0.30f else 0.08f),
                    spotColor = Color.Black.copy(alpha = if (dark) 0.36f else 0.10f)
                )
                .background(pillColor, pillShape)
                .border(0.6.dp, borderColor, pillShape)
        )
        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { index, label ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (index == selectedIndex) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (index == selectedIndex) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 统一液态顶栏（全 App 一致的页面头）：紧凑 52dp + 状态栏避让 + 透明底（极光透出）。
 * onBack 非空带返回箭头；leading 槽位承载非返回的左侧内容（如 AI 页的抽屉菜单+头像）；
 * subtitle 显副标题；actions 透传右侧操作区。替代各页 64dp M3 TopAppBar。
 *
 * scroll edge effect（iOS 渐变过渡带）：scrollProgress（0..1，由 [topBarScrollProgress]
 * 按主列表前 48dp 滚动算出）0→1 时，本体渐变为 surface 纵向渐变（顶 0.88p → 底 0.38p，
 * 依稀透出后方内容），底缘延伸 34dp 渐隐带（0.38p → 透明，画在布局界外、盖在列表上方、
 * 不拦触摸）；顶部时完全透明。**用户明确不要玻璃模糊**——此处不 drawBackdrop。
 * 不传 scrollProgress（默认 0f）保持全透明，未改造页面行为不变。
 * titleContent 非空时接管标题区（weight(1f) 槽位，如脚本页搜索展开态的内联输入框），
 * title/subtitle 文本不再渲染；scroll edge 照常生效。
 * backdrop 非空时注入 leading/actions 内的 [GlassIconButton]（页内列表录制层，按钮真折射）；
 * null（默认）按钮回退极光层，其他页面行为不变。
 */
@Composable
fun LiquidTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    scrollProgress: Float = 0f,
    backdrop: Backdrop? = null,
    titleContent: (@Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit)? = null,
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {}
) {
    val hasLeading = onBack != null || leading != null
    val p = scrollProgress.coerceIn(0f, 1f)
    val surface = MaterialTheme.colorScheme.surface
    val hairline = MaterialTheme.colorScheme.outlineVariant
    // scroll edge 渐变过渡带：随滚动由透明过渡为页面底色，底部加 34dp 渐隐延伸带 + 发丝线。
    val edgeModifier = if (p > 0.001f) Modifier.drawBehind {
        val bandPx = 34.dp.toPx()
        drawRect(
            brush = Brush.verticalGradient(
                listOf(surface.copy(alpha = 0.96f * p), surface.copy(alpha = 0.78f * p)),
                startY = 0f, endY = size.height
            )
        )
        drawRect(
            brush = Brush.verticalGradient(
                listOf(surface.copy(alpha = 0.78f * p), surface.copy(alpha = 0f)),
                startY = size.height, endY = size.height + bandPx
            ),
            topLeft = Offset(0f, size.height),
            size = androidx.compose.ui.geometry.Size(size.width, bandPx)
        )
        drawLine(
            color = hairline.copy(alpha = 0.85f * p),
            start = Offset(0f, size.height),
            end = Offset(size.width, size.height),
            strokeWidth = 0.5.dp.toPx()
        )
    }
    else Modifier
    // 大标题随滚动收拢：首屏 28sp 编辑感标题，滚过首项后收至 20sp，形成清晰的空间层级
    val titleSize = 28f - 8f * p
    Box(modifier = modifier.fillMaxWidth().then(edgeModifier)) {
    // 页内列表录制层下发给 leading/actions 里的 GlassIconButton（null 时按钮自回退极光层）
    CompositionLocalProvider(LocalTopBarButtonsBackdrop provides backdrop) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(54.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            GlassIconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(21.dp)
                )
            }
        } else if (leading != null) {
            leading()
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = if (hasLeading) 8.dp else 0.dp),
            verticalArrangement = Arrangement.Center
        ) {
            if (titleContent != null) {
                titleContent()
            } else {
            // 空标题 = 标题区留空（纯工具行形态，如脚本页）
            if (title.isNotBlank()) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = titleSize.sp,
                    lineHeight = (titleSize + 7f).sp,
                    letterSpacing = (-0.4f + 0.2f * p).sp
                ),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            }
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            }
        }
        actions()
    }
    }
    }
}

/** 顶栏 scroll edge 进度：主列表前 48dp 滚动内 0→1 线性爬升（滚过首项后恒 1），喂 [LiquidTopBar.scrollProgress]。 */
@Composable
fun topBarScrollProgress(state: androidx.compose.foundation.lazy.LazyListState): Float {
    val thresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    return remember(state, thresholdPx) {
        androidx.compose.runtime.derivedStateOf {
            if (state.firstVisibleItemIndex > 0) 1f
            else (state.firstVisibleItemScrollOffset / thresholdPx).coerceIn(0f, 1f)
        }
    }.value
}

/** [topBarScrollProgress] 的 LazyGridState 版（宫格主页：应用/面板）。 */
@Composable
fun topBarScrollProgress(state: androidx.compose.foundation.lazy.grid.LazyGridState): Float {
    val thresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    return remember(state, thresholdPx) {
        androidx.compose.runtime.derivedStateOf {
            if (state.firstVisibleItemIndex > 0) 1f
            else (state.firstVisibleItemScrollOffset / thresholdPx).coerceIn(0f, 1f)
        }
    }.value
}

/** [topBarScrollProgress] 的 ScrollState 版（verticalScroll 页：设置等）。 */
@Composable
fun topBarScrollProgress(state: androidx.compose.foundation.ScrollState): Float {
    val thresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    return remember(state, thresholdPx) {
        androidx.compose.runtime.derivedStateOf {
            (state.value / thresholdPx).coerceIn(0f, 1f)
        }
    }.value
}

/** 一级 Tab 页主列表纵向滚动增量上报通道（P2-2 底栏随滚动收小/恢复）：PyNavHost 注入；非一级页为 null。 */
val LocalBottomBarScrollSink = compositionLocalOf<((Float) -> Unit)?> { null }

/**
 * 主列表滚动上报 modifier（一级 Tab 页用）：把列表消费掉的纵向增量报给 [LocalBottomBarScrollSink]，
 * 驱动底栏紧凑化/恢复。只上报不吃事件（onPostScroll 原样放行）。
 */
fun Modifier.bottomBarScrollSink(): Modifier = composed {
    val sink = LocalBottomBarScrollSink.current ?: return@composed Modifier
    val connection = remember(sink) {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPostScroll(
                consumed: androidx.compose.ui.geometry.Offset,
                available: androidx.compose.ui.geometry.Offset,
                source: androidx.compose.ui.input.nestedscroll.NestedScrollSource
            ): androidx.compose.ui.geometry.Offset {
                sink(consumed.y)
                return androidx.compose.ui.geometry.Offset.Zero
            }
        }
    }
    Modifier.nestedScroll(connection)
}

/** 底栏条目（选中用填充图标 + 未选中描边图标 + 短标签；badge=图标右上角未读圆点）。 */
data class LiquidTab(
    val icon: ImageVector,
    val label: String,
    val iconOutline: ImageVector = icon,
    /** 未读角标（图标右上角主色圆点，如 AI 页主动消息未读；进页清零后消失）。 */
    val badge: Boolean = false
)

/** 浮动底栏的总占位（胶囊 62 + 上下留白），滚动列表底部避让用。 */
val LiquidTabBarClearance = 96.dp

/**
 * 浮动胶囊底栏：Kyant 官方 LiquidBottomTabs 的样式封装——底板玻璃（vibrancy+blur+lens 折射）
 * + 可拖拽液态旋钮（按压扩张/速度甩尾/色散/橡皮筋过冲）全部走官方移植实现
 * （com.pyassist.ui.theme.liquid 包，Apache-2.0 注明出处），不再自研材质。
 * 外层只负责脱边悬浮布局（navigationBars + 外边距）；点按立即回调 onSelect；
 * 拖钮只动旋钮不切页，release 落点才回调 onSelect 一次（导航切换由调用方完成）。
 */
@Composable
fun LiquidTabBar(
    tabs: List<LiquidTab>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 6.dp)
    ) {
        LiquidBottomTabs(
            selectedTabIndex = { selectedIndex },
            onTabSelected = onSelect,
            backdrop = backdrop,
            tabsCount = tabs.size,
            modifier = Modifier.fillMaxWidth()
        ) {
            tabs.forEachIndexed { index, tab ->
                LiquidBottomTab(onClick = { onSelect(index) }) {
                    val selected = index == selectedIndex
                    Box {
                        Icon(
                            // 选中=填充变体，未选中=描边变体（iOS 26 图标态规范）
                            if (selected) tab.icon else tab.iconOutline,
                            contentDescription = tab.label,
                            modifier = Modifier.size(22.dp),
                            tint = if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                        )
                        if (tab.badge) {
                            // 未读角标：主色圆点贴图标右上（与 AI 页主动消息等未读提醒配套）
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 5.dp, y = (-2).dp)
                                    .size(7.dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                            )
                        }
                    }
                    Text(
                        tab.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold
                        else androidx.compose.ui.text.font.FontWeight.Medium,
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/** 液态玻璃 FAB（backdrop 折射材质版）：vibrancy+blur+lens。
 *  浮层用法——必须位于采样层（layerBackdrop 子树）之外，否则自我采样产生拖影。
 *  两种形态：
 *  - [text] 非空 = 品牌渐变轻染胶囊（带品牌投影），列表页主行动钮；
 *  - [text] 为空 = 纯图标圆形小钮（白底轻染、无投影、可带 [badge] 新内容红点），
 *    如聊天页「回到底部」——参数对齐原 AiChatScreen 自绘件的既有值（blur 6 / lens 10,16）。
 */
@Composable
fun LiquidGlassFab(
    text: String,
    onClick: () -> Unit,
    icon: ImageVector,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    badge: Boolean = false,
    contentDescription: String? = null
) {
    val dark = LocalLiquidIsDark.current
    val iconOnly = text.isEmpty()
    // 图标形态单独一支 drawBackdrop（带库内 shadow）；文字形态保持原默认（不传 shadow 参数）
    val glassModifier = if (iconOnly) Modifier.drawBackdrop(
        backdrop = backdrop,
        shape = { CircleShape },
        effects = {
            blur(10.dp.toPx())
            lens(2.dp.toPx(), 6.dp.toPx())
        },
        highlight = { Highlight.Plain },
        shadow = { Shadow(alpha = 0.16f) },
        onDrawSurface = {
            drawRect(
                if (dark) Color(0xFF1E232D).copy(alpha = 0.88f)
                else Color.White.copy(alpha = 0.94f)
            )
        }
    ).border(0.6.dp, LiquidTokens.specularBorderBrush(dark), CircleShape) else Modifier.drawBackdrop(
        backdrop = backdrop,
        shape = { CircleShape },
        effects = {
            blur(12.dp.toPx())
            lens(2.dp.toPx(), 8.dp.toPx())
        },
        highlight = { Highlight.Plain },
        onDrawSurface = {
            // 低饱和靛蓝实底 + 极轻顶部高光：清楚的唯一主行动
            drawRect(
                Brush.linearGradient(
                    listOf(
                        LiquidTokens.AccentBlue.copy(alpha = 0.96f),
                        LiquidTokens.AccentPurple.copy(alpha = 0.96f)
                    )
                )
            )
            drawRect(
                Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.14f), Color.Transparent)
                )
            )
        }
    ).border(0.6.dp, Color.White.copy(alpha = 0.18f), CircleShape)
    Box(
        modifier = modifier
            .then(
                if (iconOnly) Modifier else Modifier.shadow(
                    8.dp, CircleShape,
                    ambientColor = Color.Black.copy(alpha = if (dark) 0.34f else 0.16f),
                    spotColor = Color.Black.copy(alpha = if (dark) 0.42f else 0.20f)
                )
            )
            .then(glassModifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (iconOnly) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp)
            )
            if (badge) {
                // 新内容红点（离开期间流式仍在更新）
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 7.dp, end = 7.dp)
                        .size(7.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                )
            }
        } else {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon, contentDescription = contentDescription, tint = Color.White, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(text, style = MaterialTheme.typography.labelLarge, color = Color.White)
            }
        }
    }
}


/**
 * 液态玻璃输入栏胶囊（功能层容器）：drawBackdrop 玻璃容器 + 聚焦态品牌描边 + IME 避让底距，
 * content slot 留给调用方塞 TextField 与按钮行（见 ui/ai/AiInputBar.kt）。
 *
 * 材质参数上收自 AiChatScreen 原 InputBar 自绘件（2026-09-29 施工第二批④），页面不再自调 drawBackdrop：
 * - 白底四态：dark+focused 0.12 / dark 0.07 / focused 0.62 / normal 0.45
 * - blur 8 + lens(12,20)，聚焦描边 primary 0.55（tween 180），常态描边 outlineVariant 0.35
 * ⚠️ 禁叠 Modifier.shadow：其离屏层与 drawBackdrop 的合成会在文本区结出方形白底（血泪）；
 * 投影一律用库的 shadow 参数（画在裁剪层外，无此问题）。
 *
 * @param focused 输入区是否聚焦（调用方从 TextField 的 onFocusChanged 上报），驱动白底加深与描边点亮
 * @param backdrop 采样层：页内一律传 [LocalLiquidGlassBackdrop]（极光层）
 * @param bottomClearance 底部抬位（默认 = [LiquidTabBarClearance]，浮动底栏悬浮在输入栏下方时用）；
 *        页面自身不显示浮动底栏时传 0.dp——输入栏贴屏幕底（2026-10-05 聊天页转推入子页）
 */
@Composable
fun LiquidInputBar(
    focused: Boolean,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    bottomClearance: Dp = LiquidTabBarClearance,
    content: @Composable RowScope.() -> Unit
) {
    val dark = LocalLiquidIsDark.current
    val inputSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val inputHairline = MaterialTheme.colorScheme.outlineVariant
    val focusTint = MaterialTheme.colorScheme.primary
    // 聚焦态：品牌色发丝描边（输入中视觉焦点在输入区）
    val borderColor by animateColorAsState(
        if (focused) focusTint.copy(alpha = 0.55f)
        else inputHairline.copy(alpha = if (dark) 0.9f else 1f),
        tween(180), label = "inputBorder"
    )
    // 键盘升起过程输入栏平移衔接：键盘上沿没过底栏避让区之前胶囊不动（避让量随键盘高度消减），
    // 超过后贴键盘上沿 10dp——无跳变
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val restPadPx = with(density) { (10.dp + bottomClearance).toPx() }
    val minPadPx = with(density) { 10.dp.toPx() }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            // 全屏浮层底栏：输入栏抬到胶囊上方（玻璃下透出消息流）
            .padding(
                top = 10.dp,
                bottom = with(density) { (restPadPx - imeBottomPx).coerceAtLeast(minPadPx).toDp() }
            )
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RoundedCornerShape(24.dp) },
                effects = {
                    blur(14.dp.toPx())
                    lens(3.dp.toPx(), 9.dp.toPx())
                },
                highlight = { Highlight.Plain },
                shadow = { Shadow(alpha = if (dark) 0.28f else 0.10f) },
                onDrawSurface = {
                    drawRect(
                        inputSurface.copy(
                            alpha = when {
                                dark && focused -> 0.94f
                                dark -> 0.88f
                                focused -> 0.98f
                                else -> 0.94f
                            }
                        )
                    )
                    if (focused) drawRect(focusTint.copy(alpha = 0.05f))
                }
            )
            .border(0.6.dp, borderColor, RoundedCornerShape(24.dp))
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            content = content
        )
    }
}

/**
 * 玻璃文本框（功能层）：文本样式纪律收编件——textStyle 恒为 bodyLarge、placeholder 规范
 * （非斜体、单行 Ellipsis、onSurfaceVariant 低透明 0.55），防页面各自漂移。
 * - [container] = true：自带玻璃小胶囊容器（弹窗/独立表单用；材质参照 GlassChip 小胶囊档：
 *   blur 6 + lens(8,12)，白底 dark 0.10 / light 0.40，outlineVariant 0.35 细描边）；
 * - [container] = false：纯透明底文本框（嵌在 [LiquidInputBar] 等已有玻璃容器内，禁玻璃套玻璃）。
 */
@Composable
fun GlassTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    container: Boolean = true,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 4,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation =
        androidx.compose.ui.text.input.VisualTransformation.None
) {
    val dark = LocalLiquidIsDark.current
    val glass = LocalLiquidGlassBackdrop.current
    val fieldSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val fieldBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 0.9f else 1f)
    val fieldModifier = if (container) {
        val capsule = RoundedCornerShape(12.dp)
        val material = if (glass != null) Modifier.drawBackdrop(
            backdrop = glass,
            shape = { capsule },
            effects = {
                blur(10.dp.toPx())
                lens(2.dp.toPx(), 6.dp.toPx())
            },
            highlight = { Highlight.Plain },
            onDrawSurface = {
                drawRect(fieldSurface.copy(alpha = if (dark) 0.88f else 0.94f))
            }
        ) else Modifier.background(fieldSurface.copy(alpha = 0.94f), capsule)
        modifier.then(material).border(0.6.dp, fieldBorder, capsule)
    } else modifier
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = fieldModifier,
        placeholder = {
            Text(
                placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        textStyle = MaterialTheme.typography.bodyLarge,
        singleLine = singleLine,
        maxLines = maxLines,
        enabled = enabled,
        keyboardOptions = keyboardOptions,
        visualTransformation = visualTransformation,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        )
    )
}
