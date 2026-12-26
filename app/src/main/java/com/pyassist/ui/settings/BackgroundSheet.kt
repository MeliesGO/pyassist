package com.pyassist.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.ui.theme.AppBgPalette
import com.pyassist.ui.theme.AppBgPresets
import com.pyassist.ui.theme.AppBgSpec
import com.pyassist.ui.theme.AppBgStore
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassChip
import com.pyassist.ui.theme.GlassModalBottomSheet
import com.pyassist.ui.theme.LiquidTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 背景个性化弹层（我的 → 界面显示）：默认极光 / 预设渐变 / 自定义渐变（色板双色+方向，即时预览）
 * / 相册图片（PickVisualMedia 免权限，复制到 filesDir/background/bg.jpg 防 URI 过期）。
 * 选择即时生效（AppBgStore StateFlow → Theme.kt/PyNavHost 两处背景同步重组）。
 */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun BackgroundSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val spec by AppBgStore.state.collectAsState()
    var customC1 by remember(spec.customC1) { mutableStateOf(spec.customC1) }
    var customC2 by remember(spec.customC2) { mutableStateOf(spec.customC2) }
    var customDiagonal by remember(spec.customDiagonal) { mutableStateOf(spec.customDiagonal) }
    // 色板编辑目标：true=正在选颜色 1，false=颜色 2
    var editingFirst by remember { mutableStateOf(true) }

    // 相册选图（免权限）；复制到 filesDir 后置为背景
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val file = AppBgStore.bgImageFile(context)
                        file.parentFile?.mkdirs()
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            file.outputStream().use { output -> input.copyTo(output) }
                        } ?: return@runCatching false
                        true
                    }.getOrDefault(false)
                }
                if (ok) AppBgStore.setImage(context)
            }
        }
    }

    GlassModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text("背景个性化", style = MaterialTheme.typography.titleMedium)
            Text(
                "全 App 玻璃质感底色，选择即时生效",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
            )

            // ── 默认极光 ──
            BgOptionRow(
                title = "默认极光",
                subtitle = "深空底 + 蓝/紫/青径向光晕（跟随深浅色）",
                selected = spec.type == AppBgSpec.Type.AURORA,
                onClick = { AppBgStore.setAurora(context) }
            )

            // ── 预设渐变 ──
            Text(
                "渐变预设",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 14.dp, bottom = 8.dp)
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppBgPresets.forEachIndexed { i, preset ->
                    GradientSwatch(
                        name = preset.name,
                        c1 = preset.c1, c2 = preset.c2, diagonal = preset.diagonal,
                        selected = spec.type == AppBgSpec.Type.PRESET && spec.presetId == i,
                        onClick = { AppBgStore.setPreset(context, i) }
                    )
                }
            }

            // ── 自定义渐变 ──
            Text(
                "自定义渐变",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
            )
            ContentCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    // 即时预览
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(customC1), Color(customC2)),
                                    start = Offset.Zero,
                                    end = if (customDiagonal) Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
                                    else Offset(0f, Float.POSITIVE_INFINITY)
                                )
                            )
                            .border(
                                if (spec.type == AppBgSpec.Type.CUSTOM) 2.dp else 0.5.dp,
                                if (spec.type == AppBgSpec.Type.CUSTOM) MaterialTheme.colorScheme.primary
                                else LiquidTokens.glassBorder(com.pyassist.ui.theme.LocalLiquidIsDark.current),
                                RoundedCornerShape(14.dp)
                            )
                            .clickable { AppBgStore.setCustom(context, customC1, customC2, customDiagonal) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (spec.type == AppBgSpec.Type.CUSTOM) "当前背景" else "点按应用此渐变",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    // 颜色 1 / 颜色 2 选择器切换 + 方向
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassChip(
                            text = "起点色",
                            onClick = { editingFirst = true },
                            selected = editingFirst,
                            leadingIcon = { ColorDot(customC1) }
                        )
                        GlassChip(
                            text = "终点色",
                            onClick = { editingFirst = false },
                            selected = !editingFirst,
                            leadingIcon = { ColorDot(customC2) }
                        )
                        GlassChip(
                            text = if (customDiagonal) "对角" else "纵向",
                            onClick = { customDiagonal = !customDiagonal }
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppBgPalette.forEach { c ->
                            val selectedColor = if (editingFirst) customC1 == c.value.toLong() else customC2 == c.value.toLong()
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(c)
                                    .border(
                                        if (selectedColor) 2.dp else 0.5.dp,
                                        if (selectedColor) MaterialTheme.colorScheme.primary
                                        else Color.White.copy(alpha = 0.35f),
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable {
                                        if (editingFirst) customC1 = c.value.toLong() else customC2 = c.value.toLong()
                                        // 已在自定义背景态：改色即时落盘生效
                                        if (spec.type == AppBgSpec.Type.CUSTOM) {
                                            AppBgStore.setCustom(
                                                context,
                                                if (editingFirst) c.value.toLong() else customC1,
                                                if (editingFirst) customC2 else c.value.toLong(),
                                                customDiagonal
                                            )
                                        }
                                    }
                            )
                        }
                    }
                }
            }

            // ── 自定义图片 ──
            Text(
                "图片",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
            )
            BgOptionRow(
                title = "自定义图片",
                subtitle = if (spec.type == AppBgSpec.Type.IMAGE) "当前生效（相册图，全屏裁剪）" else "从相册选一张（复制到应用目录，全屏裁剪）",
                selected = spec.type == AppBgSpec.Type.IMAGE,
                onClick = {
                    pickImage.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            )
            if (spec.type == AppBgSpec.Type.IMAGE) {
                TextButton(onClick = { AppBgStore.setAurora(context) }, modifier = Modifier.padding(top = 4.dp)) {
                    Text("清除图片，恢复默认极光", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 选项行（玻璃卡 + 选中 ✓ 标记）。 */
@Composable
private fun BgOptionRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    ContentCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (selected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "当前选中",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/** 渐变预设色块（名称 + 双色预览，选中描边）。 */
@Composable
private fun GradientSwatch(
    name: String,
    c1: Long, c2: Long, diagonal: Boolean,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(width = 72.dp, height = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.linearGradient(
                        listOf(Color(c1), Color(c2)),
                        start = Offset.Zero,
                        end = if (diagonal) Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
                        else Offset(0f, Float.POSITIVE_INFINITY)
                    )
                )
                .border(
                    if (selected) 2.dp else 0.5.dp,
                    if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.35f),
                    RoundedCornerShape(12.dp)
                )
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "当前选中",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Text(
            name,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

/** 色板上的小圆点（自定义渐变 chip 的 leading）。 */
@Composable
private fun ColorDot(color: Long) {
    Box(
        modifier = Modifier
            .size(12.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(color))
            .border(0.5.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
    )
}
