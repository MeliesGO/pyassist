package com.pyassist.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import com.kyant.backdrop.backdrops.layerBackdrop
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compose 主题：冷静克制的石墨编辑感视觉系统（深色优先）。
 *
 * 视觉语言：中性石墨/暖纸底色 + 单一低饱和靛蓝强调色 + 编辑式平面内容层（无壳分组 + 通栏发丝线 +
 * 开放排版头区，深度靠边线与字阶不靠圆角卡与投影）+ 克制的玻璃功能层；
 * 背景由 [LiquidAurora] 提供低对比环境光，不抢内容层级。圆角与字体阶梯统一在此定义，
 * 页面侧一律走 MaterialTheme 语义引用，不写死颜色值。
 * 画布类工具面（WorkflowEditor 画布/节点/属性面板）不自绘玻璃，走 [CanvasTokens] 深浅双板取色。
 */

// ─── 色板（深色·石墨） ───
// background=透明（环境光底由 PyAssistTheme 铺设）；内容面为不透明中性阶，保证阅读对比与稳定层次。
private val DarkColors = darkColorScheme(
    primary = Color(0xFFA9B8FF),
    onPrimary = Color(0xFF14204A),
    primaryContainer = Color(0xFF283766),
    onPrimaryContainer = Color(0xFFDEE4FF),
    secondary = Color(0xFFB8C0CF),
    onSecondary = Color(0xFF262C38),
    secondaryContainer = Color(0xFF2C333F),
    onSecondaryContainer = Color(0xFFDCE1EB),
    tertiary = Color(0xFFC6B9E6),
    onTertiary = Color(0xFF31274F),
    tertiaryContainer = Color(0xFF423763),
    onTertiaryContainer = Color(0xFFE9E1FF),
    background = Color.Transparent,
    onBackground = Color(0xFFEDEEF2),
    surface = Color(0xFF0E1116),
    onSurface = Color(0xFFEDEEF2),
    surfaceVariant = Color(0xFF191D24),
    onSurfaceVariant = Color(0xFF9BA3B1),
    surfaceContainerLowest = Color(0xFF0A0C10),
    surfaceContainerLow = Color(0xFF11141A),
    surfaceContainer = Color(0xFF151920),
    surfaceContainerHigh = Color(0xFF1B2028),
    surfaceContainerHighest = Color(0xFF232934),
    outline = Color(0xFF707987),
    outlineVariant = Color(0xFF2E3540),
    error = Color(0xFFF08A84),
    onError = Color(0xFF4A0B0B),
    errorContainer = Color(0xFF5C1B1B),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFE8E9ED),
    inverseOnSurface = Color(0xFF2B2F37),
    inversePrimary = Color(0xFF3F56C4)
)

// ─── 色板（浅色·暖纸） ───
// surface 用暖纸底，内容卡用纯白浮层，形成低对比但清晰可辨的层级。
private val LightColors = lightColorScheme(
    primary = Color(0xFF3F56C4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0E5FA),
    onPrimaryContainer = Color(0xFF152255),
    secondary = Color(0xFF5F6675),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE9EAF0),
    onSecondaryContainer = Color(0xFF1A1D24),
    tertiary = Color(0xFF6E6191),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFECE5F6),
    onTertiaryContainer = Color(0xFF281B46),
    background = Color.Transparent,
    onBackground = Color(0xFF15181D),
    surface = Color(0xFFF7F7F4),
    onSurface = Color(0xFF15181D),
    surfaceVariant = Color(0xFFEFEFEB),
    onSurfaceVariant = Color(0xFF5F6672),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAF8),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFEFEFEA),
    outline = Color(0xFF8B909A),
    outlineVariant = Color(0xFFDADCD8),
    error = Color(0xFFD24F4A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Color(0xFF1B1E24),
    inverseOnSurface = Color(0xFFF2F3F5),
    inversePrimary = Color(0xFFA9B8FF)
)

// ─── 语义状态色（运行成功/警告/失败）：全 App 唯一来源 ───
// 页面一律引用本 token，禁止再写 Color(0xFF4CAF50/0xFFFF9800/0xFFF44336) 类字面量。
object StatusColors {
    val success = Color(0xFF3E9F76)
    val warning = Color(0xFFD08C32)
    val danger = Color(0xFFDE5B57)
}

// ─── 圆角系统：编辑式平面——内容件 6 / 控件 8 / 面板 10 / 浮层 12 / 大浮层 16 ───
private val PyShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(16.dp)
)

// ─── 字体阶梯：编辑感展示标题（紧字距重字重）+ 舒展正文行高 ───
private val PyTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 40.sp,
        letterSpacing = (-0.8).sp
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 15.sp,
        letterSpacing = 0.4.sp
    )
)

/** 主题模式（pyassist_prefs 的 theme_mode 取值）。 */
enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"), DARK("深色"), LIGHT("浅色");

    companion object {
        const val KEY_THEME_MODE = "theme_mode"
        const val PREFS_NAME = "pyassist_prefs"

        fun fromPrefs(prefs: android.content.SharedPreferences): ThemeMode =
            entries.firstOrNull { it.name == prefs.getString(KEY_THEME_MODE, SYSTEM.name) } ?: SYSTEM
    }
}

/** Compose 主题入口：默认跟随系统（调用方按 ThemeMode 偏好覆盖）。
 *  内容之下自动铺 [LiquidAurora] 极光底，并注入 [LocalLiquidIsDark] 供玻璃组件取透明度。
 *  极光底收进独立采样层（rememberLayerBackdrop）并全局注入 [LocalLiquidGlassBackdrop]：
 *  背景内容由 [AppBackground] 按用户设置渲染（默认极光/渐变/图片），全 App 卡片由此获得真液态玻璃
 *  （实时折射背景壁纸，iOS 玻璃透壁纸效果）；卡片绝不在背景层内（采样对象不是自己的宿主层），零自我采样拖影。
 *  层级：背景层（最底，只含 AppBackground）→ content（页/卡在其上，drawBackdrop 读背景层纹理）。
 *  paintBackground=false 用于透明 Activity（PROCESS_TEXT 选中文本弹层等）：不铺极光底，
 *  玻璃组件走无采样层保底（磨砂渐变），下层 App 界面保持可见。 */
@Composable
fun PyAssistTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    paintBackground: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        shapes = PyShapes,
        typography = PyTypography
    ) {
        // 全局默认正文钉 bodyLarge（16sp）：material3 的 MaterialTheme 不提供 LocalTextStyle，
        // 不设 style 的裸 Text()/TextField 历来静默落到 14sp——与显式 bodyLarge 的占位/正文混排
        // 字号打架（AI 输入框事故根因）。此处收口后裸 Text 一律 16sp；需要小字请显式 labelSmall/bodySmall。
        CompositionLocalProvider(
            LocalLiquidIsDark provides darkTheme,
            androidx.compose.material3.LocalTextStyle provides MaterialTheme.typography.bodyLarge
        ) {
            val auroraBackdrop = com.kyant.backdrop.backdrops.rememberLayerBackdrop()
            CompositionLocalProvider(LocalLiquidGlassBackdrop provides auroraBackdrop) {
                Box {
                    if (paintBackground) {
                        Box(Modifier.fillMaxSize().layerBackdrop(auroraBackdrop)) {
                            AppBackground(Modifier.fillMaxSize())
                        }
                    }
                    content()
                }
            }
        }
    }
}
