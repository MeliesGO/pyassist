/*
 * 移植自 Kyant0/AndroidLiquidGlass（Apache-2.0）catalog 示例：
 * https://github.com/Kyant0/AndroidLiquidGlass —— catalog/components/LiquidBottomTabs.kt
 * 改动：① com.kyant.shapes.Capsule → RoundedCornerShape(percent = 50)（不引 shapes 库）；
 * ② 去 Pager 化：删掉 onTabProgress 进度外抛——拖拽只驱动旋钮视觉（组件内部态），
 * release 按落点取整经 currentIndex → onTabSelected 提交一次（点按亦走 onTabSelected）。
 * ③ release 提交收集器用 rememberUpdatedState 读 onTabSelected——effect 永不重启，
 * 直接捕获会永久握着首次组合的过期回调（闭包内页面态过期，提交被吞）。
 */
package com.pyassist.ui.theme.liquid

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.pyassist.ui.theme.LiquidTokens
import com.pyassist.ui.theme.LocalLiquidIsDark
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/** 官方液态底部 Tabs：底板玻璃 + 可拖拽液态旋钮（折射/色散/按压扩张/速度甩尾/橡皮筋过冲）。
 *  拖拽全程只移动旋钮（进度内部消化，不外抛）；松手按落点取整 → onTabSelected 提交一次。 */
@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    accentColor: Color = if (LocalLiquidIsDark.current) Color(0xFFA9B8FF) else Color(0xFF3F56C4),
    content: @Composable RowScope.() -> Unit
) {
    val isLightTheme = !LocalLiquidIsDark.current
    val containerColor =
        if (isLightTheme) Color(0xFFFDFDFB).copy(0.88f)
        else Color(0xFF14181F).copy(0.92f)
    val capsuleShape = RoundedCornerShape(percent = 50)

    val tabsBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(
        modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        val tabWidth = with(density) {
            (constraints.maxWidth.toFloat() - 8f.dp.toPx()) / tabsCount
        }

        val offsetAnimation = remember { Animatable(0f) }
        val panelOffset by remember(density) {
            derivedStateOf {
                val fraction = (offsetAnimation.value / constraints.maxWidth).fastCoerceIn(-1f, 1f)
                with(density) {
                    4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }

        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        // ⚠️ 修复（相对官方）：用稳定 State 对象而非 key=lambda 的 remember 委托——
        // lambda 每次重组都是新实例，旧收集器会永久盯着旧代理对象导致点击后旋钮不动
        val currentIndexState = remember { mutableIntStateOf(selectedTabIndex()) }
        var currentIndex by currentIndexState
        var knobDragging by remember { mutableStateOf(false) }   // 旋钮正被手指驱动
        val dampedDragAnimation = remember(animationScope) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTabIndex().toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 66f / 48f,
                onDragStarted = {
                    knobDragging = true
                },
                onDragStopped = {
                    knobDragging = false
                    val targetIndex = targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1)
                    currentIndex = targetIndex
                    animateToValue(targetIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(
                            0f,
                            spring(1f, 300f, 0.5f)
                        )
                    }
                },
                onDrag = { _, dragAmount ->
                    // 1:1 直写跟手（弹簧追手=不跟手的根因），吸附弹簧只在松手后；
                    // 拖拽进度只驱动旋钮视觉，绝不外抛（页面切换等 release 提交）
                    snapValue(
                        (targetValue + dragAmount.x / tabWidth * if (isLtr) 1f else -1f)
                            .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                    )
                    animationScope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                    }
                }
            )
        }
        LaunchedEffect(selectedTabIndex) {
            snapshotFlow { selectedTabIndex() }
                .collectLatest { index ->
                    // 手指驱动旋钮期间不回填：外部选中态回流会抢拖拽动画；
                    // 注意不能用 pressProgress 判定（collector 自身 animateToValue 也会抬压感）
                    if (!knobDragging) currentIndex = index
                }
        }
        // ⚠️ 修复（相对官方）：本 effect 以稳定对象为 key 永不重启，直接捕获的 onTabSelected
        // 会是首次组合的实例——其闭包里的页面态（如调用方 selectTab 的 currentRoute 幂等闸）
        // 永久过期，拖拽 release 提交会被旧闭包吞掉；rememberUpdatedState 让收集器永远读最新回调
        val latestOnTabSelected by rememberUpdatedState(onTabSelected)
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { currentIndexState.value }
                .drop(1)
                .collectLatest { index ->
                    dampedDragAnimation.animateToValue(index.toFloat())
                    latestOnTabSelected(index)
                }
        }

        val interactiveHighlight = remember(animationScope) {
            InteractiveHighlight(
                animationScope = animationScope,
                position = { size, offset ->
                    Offset(
                        if (isLtr) (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset,
                        size.height / 2f
                    )
                }
            )
        }

        Row(
            Modifier
                .graphicsLayer {
                    translationX = panelOffset
                }
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { capsuleShape },
                    effects = {
                        blur(16f.dp.toPx())
                        lens(10f.dp.toPx(), 18f.dp.toPx())
                    },
                    highlight = { Highlight.Plain },
                    shadow = { Shadow(alpha = if (isLightTheme) 0.14f else 0.32f) },
                    layerBlock = {
                        val progress = dampedDragAnimation.pressProgress
                        val scale = lerp(1f, 1f + 8f.dp.toPx() / size.width, progress)
                        scaleX = scale
                        scaleY = scale
                    },
                    onDrawSurface = { drawRect(containerColor) }
                )
                .border(0.6.dp, LiquidTokens.specularBorderBrush(!isLightTheme, strong = true), capsuleShape)
                .then(interactiveHighlight.modifier)
                .height(56f.dp)
                .fillMaxWidth()
                .padding(4f.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        CompositionLocalProvider(
            LocalLiquidBottomTabScale provides {
                lerp(1f, 1.2f, dampedDragAnimation.pressProgress)
            }
        ) {
            Row(
                Modifier
                    .clearAndSetSemantics {}
                    .alpha(0f)
                    .layerBackdrop(tabsBackdrop)
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { capsuleShape },
                        effects = {
                            val progress = dampedDragAnimation.pressProgress
                            blur(12f.dp.toPx())
                            lens(
                                6f.dp.toPx() * progress,
                                10f.dp.toPx() * progress
                            )
                        },
                        highlight = {
                            val progress = dampedDragAnimation.pressProgress
                            Highlight.Plain.copy(alpha = 0.25f + 0.35f * progress)
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    .then(interactiveHighlight.modifier)
                    .height(48f.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 4f.dp)
                    .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
                verticalAlignment = Alignment.CenterVertically,
                content = content
            )
        }

        Box(
            Modifier
                .padding(horizontal = 4f.dp)
                .graphicsLayer {
                    translationX =
                        if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 1f) * tabWidth + panelOffset
                }
                .then(interactiveHighlight.gestureModifier)
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                    shape = { capsuleShape },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        lens(
                            (2f + 4f * progress).dp.toPx(),
                            (4f + 6f * progress).dp.toPx()
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Plain.copy(alpha = 0.28f + 0.32f * progress)
                    },
                    shadow = {
                        val progress = dampedDragAnimation.pressProgress
                        Shadow(alpha = 0.12f + 0.34f * progress)
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 2f.dp + 3f.dp * progress,
                            alpha = 0.08f + 0.22f * progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        // 选中块：半透明主色轻染，保证底层图标/文字清晰可读
                        drawRect(
                            if (isLightTheme) Color(0xFF3F56C4).copy(alpha = 0.10f + 0.04f * progress)
                            else Color(0xFFA9B8FF).copy(alpha = 0.16f + 0.05f * progress)
                        )
                    }
                )
                .border(
                    0.6.dp,
                    if (isLightTheme) Color(0xFF3F56C4).copy(alpha = 0.18f)
                    else Color(0xFFA9B8FF).copy(alpha = 0.22f),
                    capsuleShape
                )
                .height(48f.dp)
                .fillMaxWidth(1f / tabsCount)
        )
    }
}
