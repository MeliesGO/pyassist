/*
 * 移植自 Kyant0/AndroidLiquidGlass（Apache-2.0）catalog 示例：
 * https://github.com/Kyant0/AndroidLiquidGlass —— catalog/components/LiquidBottomTab.kt
 * 唯一改动：com.kyant.shapes.Capsule → RoundedCornerShape(percent = 50)。
 */
package com.pyassist.ui.theme.liquid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** 按压时条目内容缩放系数（LiquidBottomTabs 内部注入）。 */
internal val LocalLiquidBottomTabScale =
    staticCompositionLocalOf { { 1f } }

/** 液态底部 Tab 条目：按压随旋钮联动缩放，无自带波纹（玻璃材质不吃 ripple）。 */
@Composable
fun RowScope.LiquidBottomTab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val scale = LocalLiquidBottomTabScale.current
    Column(
        modifier
            .clip(RoundedCornerShape(percent = 50))
            .clickable(
                interactionSource = null,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
            .fillMaxHeight()
            .weight(1f)
            .graphicsLayer {
                val scale = scale()
                scaleX = scale
                scaleY = scale
            },
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}
