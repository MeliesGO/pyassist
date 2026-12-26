package com.pyassist.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidTokens
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.LocalLiquidIsDark

/**
 * 搜索胶囊公共件：统一工具页/能力目录页（常驻）与脚本页（顶栏展开）的三处复制实现。
 * 两种形态交互差异大（常驻过滤 vs 点搜索图标展开），拆 [SearchCapsule] / [TopBarSearchCapsule]
 * 两个 composable 不硬捏；材质沿用 LiquidTokens.glassFill/glassBorder（随 LocalLiquidIsDark
 * 明暗自适应），视觉与原实现逐像素一致。
 */

/** 常驻搜索胶囊（页面内容区顶部常驻）：28dp 圆角玻璃填充 TextField，放大镜前导 + 有词时清除尾钮。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SearchCapsule(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .border(
                0.5.dp,
                LiquidTokens.glassBorder(LocalLiquidIsDark.current),
                RoundedCornerShape(28.dp)
            ),
        placeholder = {
            Text(
                placeholder,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        leadingIcon = {
            Icon(
                Icons.Default.Search, contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                GlassIconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = "清除",
                        modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = LiquidTokens.glassFill(LocalLiquidIsDark.current),
            unfocusedContainerColor = LiquidTokens.glassFill(LocalLiquidIsDark.current),
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        )
    )
}

/**
 * 顶栏展开式搜索胶囊（点顶栏搜索图标展开为标题区内联输入）：标题区 = 40dp 玻璃输入胶囊
 * （自动聚焦弹键盘，明暗可读），右侧 = 清除（有词时）+ 收起；提交（IME Search）收键盘并回调
 * [onSubmit]（关键词保留、由调用方决定后续）。外壳复用 LiquidTopBar titleContent 槽——
 * scroll edge 磨砂在展开态照常生效。
 */
@Composable
fun TopBarSearchCapsule(
    query: String,
    onQueryChange: (String) -> Unit,
    onCollapse: () -> Unit,
    onSubmit: () -> Unit,
    scrollProgress: Float,
    placeholder: String,
    backdrop: Backdrop? = null
) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboard?.show()
    }
    LiquidTopBar(
        title = "",
        scrollProgress = scrollProgress,
        backdrop = backdrop,
        titleContent = {
            val dark = LocalLiquidIsDark.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .background(LiquidTokens.glassFill(dark), CircleShape)
                    .border(0.5.dp, LiquidTokens.glassBorder(dark), CircleShape)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Search, contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 8.dp)
                        .focusRequester(focusRequester),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = { keyboard?.hide(); onSubmit() }
                    ),
                    decorationBox = { innerField ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) {
                                Text(
                                    placeholder,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                            }
                            innerField()
                        }
                    }
                )
            }
        },
        actions = {
            if (query.isNotEmpty()) {
                GlassIconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        Icons.Default.Close, contentDescription = "清除",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
            }
            GlassIconButton(onClick = { keyboard?.hide(); onCollapse() }) {
                Icon(
                    Icons.Filled.KeyboardArrowUp, contentDescription = "收起搜索",
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}
