package com.pyassist.ui.ai

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.LiquidInputBar
import com.pyassist.ui.theme.LiquidTokens

/** AI 聊天页底部输入栏（AiChatScreen 拆分件）：技能入口 + 多行输入 + 发送/纠偏/停止键。
 * 玻璃胶囊容器由 Glass.kt 的 [LiquidInputBar] 维护，文本样式纪律由 [GlassTextField] 钉死。 */

/** 品牌渐变（与主题令牌一致的助手标识色）。 */
private val BrandGradient = LiquidTokens.AccentGradient

/** steer 插话提示的 prefs 一次性标记键（B3：首次进入 busy 态 toast 后不再提示）。 */
private const val KEY_STEER_HINT_SHOWN = "ai_steer_hint_shown"

/** 底部胶囊输入栏：聚焦态品牌描边+浮起阴影；生成中发送键变为停止方块（ChatGPT 式）。 */
@Composable
internal fun InputBar(
    backdrop: com.kyant.backdrop.Backdrop,
    input: String,
    onInputChange: (String) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSkillClick: () -> Unit = {},
    onSteer: () -> Unit = {},  // 副驾驶：busy 时的「插话纠偏」钮（中途注入，不打断当前任务）
    onAttachClick: () -> Unit = {}  // 多模态输入：附件来源菜单（拍照/相册/文件）
) {
    // 聚焦态：技能入口点亮 + 容器白底加深/描边点亮（视觉焦点在输入区，状态上报给 LiquidInputBar）
    var focused by remember { mutableStateOf(false) }
    // B3 steer 可发现性：首次进入 busy 态一次性 toast（prefs 记住，只提示一次）
    val context = LocalContext.current
    LaunchedEffect(busy) {
        if (busy) {
            val prefs = context.getSharedPreferences("pyassist_prefs", android.content.Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_STEER_HINT_SHOWN, false)) {
                prefs.edit().putBoolean(KEY_STEER_HINT_SHOWN, true).apply()
                android.widget.Toast.makeText(context, "生成中可直接插话纠偏", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    LiquidInputBar(
        focused = focused,
        backdrop = backdrop,
        // 聊天页已是 AI 中枢的推入子页（浮动底栏不显示）：不留底栏抬位，输入栏贴屏幕底
        bottomClearance = 0.dp
    ) {
        // 技能快捷入口（左侧）：聚焦时品牌色点亮
        IconButton(
            onClick = onSkillClick,
            modifier = Modifier.size(36.dp).semantics { contentDescription = "技能快捷面板" }
        ) {
            com.pyassist.ui.panel.PanelGlyph(
                "sparkle", size = 20.dp,
                tint = if (focused) MaterialTheme.colorScheme.primary
                       else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // 附件入口（多模态输入：用户可发图片/拍照/文件并配文字描述）
        IconButton(
            onClick = onAttachClick,
            modifier = Modifier.size(36.dp).semantics { contentDescription = "添加附件" }
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = null,
                tint = if (focused) MaterialTheme.colorScheme.primary
                       else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(2.dp))
        GlassTextField(
            value = input,
            onValueChange = onInputChange,
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { focused = it.isFocused },
            placeholder = if (busy) "生成中——插句话可纠正它" else "问点什么，比如「写一个定时提醒」…",
            container = false,
            singleLine = false,
            maxLines = 4,
            // Enter = 换行（多行指令一等公民），发送交给圆形发送键；硬键盘 Enter 同样是换行
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default)
        )
        if (busy) {
            // 副驾驶双钮：插话纠偏（有内容才可点，agent 下轮注入）+ 停止生成（圆底白方块）
            val steerEnabled = input.isNotBlank()
            Box(
                modifier = Modifier
                    .padding(6.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (steerEnabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    )
                    .clickable(enabled = steerEnabled, onClick = onSteer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "插话纠偏",
                    tint = if (steerEnabled) MaterialTheme.colorScheme.primary
                           else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(15.dp)
                )
            }
            Box(
                modifier = Modifier
                    .padding(6.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface)
                    .clickable(onClick = onStop),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(3.dp))
                )
            }
        } else {
            val enabled = input.isNotBlank()
            // 发送键：品牌渐变 + 按压缩放反馈（共享 interactionSource 才能检测到按压）
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                if (pressed) 0.88f else 1f,
                spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium
                ), label = "sendScale"
            )
            Box(
                modifier = Modifier
                    .padding(6.dp)
                    .size(36.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .clip(CircleShape)
                    .background(
                        if (enabled) BrandGradient
                        else Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.colorScheme.surfaceVariant
                            )
                        )
                    )
                    .clickable(
                        enabled = enabled,
                        interactionSource = interactionSource,
                        indication = LocalIndication.current,
                        onClick = onSend
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "发送",
                    tint = if (enabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}
