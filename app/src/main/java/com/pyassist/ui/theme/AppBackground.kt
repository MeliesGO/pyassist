package com.pyassist.ui.theme

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * 全 App 背景个性化（设置「界面显示 → 背景个性化」）：
 * 默认极光（[LiquidAurora]，深浅双套）/ 预设或自定义渐变 / 相册图片（复制到 filesDir 防 URI 过期）。
 * [AppBackground] 在 Theme.kt（卡片采样层）与 PyNavHost（浮层采样层）两处渲染同一 [AppBgStore.state]，
 * 任一时刻全 App 一致；设置改写经 StateFlow 即时重组生效。
 */

/** 背景规格（pyassist_prefs 持久化；自定义渐变/图片不随深浅色变——用户自选即所见）。 */
data class AppBgSpec(
    val type: Type = Type.AURORA,
    val presetId: Int = 0,
    val customC1: Long = 0xFF1B2A6B,
    val customC2: Long = 0xFF6E3FA8,
    val customDiagonal: Boolean = true,
    val imageVersion: Long = 0L
) {
    enum class Type { AURORA, PRESET, CUSTOM, IMAGE }
}

/** 预设渐变（低饱和中性色组：石墨蓝/暮色紫灰/深海青灰/陶土/午夜蓝/松绿 + 晨雾/沙丘）。 */
data class AppBgPreset(val name: String, val c1: Long, val c2: Long, val diagonal: Boolean = true)

val AppBgPresets = listOf(
    AppBgPreset("石墨蓝", 0xFF0E1116, 0xFF1C2433),
    AppBgPreset("暮色紫灰", 0xFF121118, 0xFF2C2638),
    AppBgPreset("深海青灰", 0xFF0C1317, 0xFF172C32),
    AppBgPreset("陶土", 0xFF181311, 0xFF33231D),
    AppBgPreset("午夜蓝", 0xFF0B1018, 0xFF17263C),
    AppBgPreset("松绿", 0xFF0D1512, 0xFF1A2E27),
    AppBgPreset("晨雾（浅）", 0xFFF7F7F4, 0xFFEAECEB),
    AppBgPreset("沙丘（浅）", 0xFFF8F5EF, 0xFFEDE7DD)
)

/** 自定义渐变色板（低饱和中性色优先，保留少量低明度彩色选项）。 */
val AppBgPalette = listOf(
    0xFF0A0C10, 0xFF141922, 0xFF1C2433, 0xFF2C2638,
    0xFF172C32, 0xFF1A2E27, 0xFF33231D, 0xFF17263C,
    0xFF6F86E8, 0xFF8B7BD8, 0xFF5BA8A0, 0xFF6FA687,
    0xFFC99A62, 0xFFC4879A, 0xFFF7F7F4, 0xFFF8F5EF,
    0xFFD9DEE8, 0xFFDED8E8, 0xFFD6E2DD, 0xFFE8E0D2
).map { Color(it) }

/** 背景设置存储（pyassist_prefs；StateFlow 驱动全 App 即时生效）。 */
object AppBgStore {
    private const val KEY_TYPE = "bg_type"                 // aurora / preset / custom / image
    private const val KEY_PRESET_ID = "bg_preset_id"
    private const val KEY_CUSTOM_C1 = "bg_custom_c1"
    private const val KEY_CUSTOM_C2 = "bg_custom_c2"
    private const val KEY_CUSTOM_DIAGONAL = "bg_custom_diagonal"

    private val _state = MutableStateFlow(AppBgSpec())
    val state: StateFlow<AppBgSpec> = _state

    private var loaded = false

    /** 首次访问从 prefs 载入（幂等；UI 线程读 SharedPreferences 小文件可接受，与 ThemeMode 同模式）。 */
    @Synchronized
    fun ensureLoaded(ctx: android.content.Context) {
        if (loaded) return
        loaded = true
        val p = ctx.getSharedPreferences(ThemeMode.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        _state.value = AppBgSpec(
            type = when (p.getString(KEY_TYPE, null)) {
                "preset" -> AppBgSpec.Type.PRESET
                "custom" -> AppBgSpec.Type.CUSTOM
                "image" -> AppBgSpec.Type.IMAGE
                else -> AppBgSpec.Type.AURORA
            },
            presetId = p.getInt(KEY_PRESET_ID, 0),
            customC1 = p.getLong(KEY_CUSTOM_C1, 0xFF1B2A6B),
            customC2 = p.getLong(KEY_CUSTOM_C2, 0xFF6E3FA8),
            customDiagonal = p.getBoolean(KEY_CUSTOM_DIAGONAL, true),
            imageVersion = bgImageFile(ctx).takeIf { it.isFile }?.lastModified() ?: 0L
        )
    }

    @Synchronized
    private fun write(ctx: android.content.Context, spec: AppBgSpec) {
        ensureLoaded(ctx)
        ctx.getSharedPreferences(ThemeMode.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
            .putString(
                KEY_TYPE,
                when (spec.type) {
                    AppBgSpec.Type.AURORA -> "aurora"
                    AppBgSpec.Type.PRESET -> "preset"
                    AppBgSpec.Type.CUSTOM -> "custom"
                    AppBgSpec.Type.IMAGE -> "image"
                }
            )
            .putInt(KEY_PRESET_ID, spec.presetId)
            .putLong(KEY_CUSTOM_C1, spec.customC1)
            .putLong(KEY_CUSTOM_C2, spec.customC2)
            .putBoolean(KEY_CUSTOM_DIAGONAL, spec.customDiagonal)
            .apply()
        _state.value = spec
    }

    fun setAurora(ctx: android.content.Context) = write(ctx, _state.value.copy(type = AppBgSpec.Type.AURORA))
    fun setPreset(ctx: android.content.Context, id: Int) =
        write(ctx, _state.value.copy(type = AppBgSpec.Type.PRESET, presetId = id))
    fun setCustom(ctx: android.content.Context, c1: Long, c2: Long, diagonal: Boolean) =
        write(ctx, _state.value.copy(type = AppBgSpec.Type.CUSTOM, customC1 = c1, customC2 = c2, customDiagonal = diagonal))
    fun setImage(ctx: android.content.Context) =
        write(ctx, _state.value.copy(type = AppBgSpec.Type.IMAGE, imageVersion = bgImageFile(ctx).lastModified()))

    /** 背景图片落盘位置（复制自相册，防 content URI 权限过期）。 */
    fun bgImageFile(ctx: android.content.Context): java.io.File =
        java.io.File(java.io.File(ctx.filesDir, "background"), "bg.jpg")
}

/** 双色渐变 Brush（对角 = 左上→右下，纵向 = 上→下）。 */
private fun bgBrush(c1: Long, c2: Long, diagonal: Boolean): Brush {
    val colors = listOf(Color(c1), Color(c2))
    return if (diagonal) Brush.linearGradient(
        colors, start = Offset.Zero, end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
    ) else Brush.verticalGradient(colors)
}

/** 全 App 背景渲染入口：按当前设置渲染 极光/渐变/图片（图片 IO 线程 subsample 解码防 OOM）。 */
@Composable
fun AppBackground(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current.applicationContext
    remember { AppBgStore.ensureLoaded(ctx); true }
    val spec by AppBgStore.state.collectAsState()
    when (spec.type) {
        AppBgSpec.Type.AURORA -> LiquidAurora(modifier)
        AppBgSpec.Type.PRESET -> {
            val preset = AppBgPresets.getOrElse(spec.presetId) { AppBgPresets.first() }
            Box(modifier.background(bgBrush(preset.c1, preset.c2, preset.diagonal)))
        }
        AppBgSpec.Type.CUSTOM -> Box(modifier.background(bgBrush(spec.customC1, spec.customC2, spec.customDiagonal)))
        AppBgSpec.Type.IMAGE -> {
            val file = remember(spec.imageVersion) { AppBgStore.bgImageFile(ctx) }
            // 按屏幕尺寸 subsample（大图防 OOM）；IO 线程解码；加载中/失败回退极光（视觉连续）
            val density = LocalDensity.current
            val config = androidx.compose.ui.platform.LocalConfiguration.current
            val maxW = remember(config, density) { (config.screenWidthDp * density.density).toInt().coerceAtLeast(720) }
            val maxH = remember(config, density) { (config.screenHeightDp * density.density).toInt().coerceAtLeast(1280) }
            val bmp by produceState<ImageBitmap?>(null, file.absolutePath, spec.imageVersion) {
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= maxW && bounds.outHeight / (sample * 2) >= maxH) sample *= 2
                        BitmapFactory.decodeFile(
                            file.absolutePath,
                            BitmapFactory.Options().apply { inSampleSize = sample }
                        )?.asImageBitmap()
                    }.getOrNull()
                }
            }
            val b = bmp
            if (b != null) Image(b, contentDescription = null, modifier = modifier, contentScale = ContentScale.Crop)
            else LiquidAurora(modifier)
        }
    }
}
