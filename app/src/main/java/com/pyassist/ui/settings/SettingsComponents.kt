package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import com.pyassist.ui.theme.ContentSectionHeader
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassTextField
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.ContentSectionHeader
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.pyassist.trigger.voice.VoiceModelManager

/** 设置页共享组件（Step 24 从 VoiceWakeSettingsScreen 抽出，语音/AI 两个设置页共用）。 */

/** 通用单行配置输入项（标题在上，输入框在下，附说明）。 */
@Composable
internal fun SettingField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    password: Boolean = false
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        GlassTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = label,
            visualTransformation = if (password) PasswordVisualTransformation()
            else androidx.compose.ui.text.input.VisualTransformation.None
        )
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/** 引擎选项单选行（点击即选中，选中态右侧打勾），AI 引擎的 LLM / TTS 子页共用。 */
@Composable
internal fun SelectableOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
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
                contentDescription = "已选中",
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** API Key 状态行（不在本页编辑 Key）：显示配置状态，「去配置」跳转 API Key 管理页。 */
@Composable
internal fun ApiKeyStatusRow(title: String, value: String, emptyHint: String, onOpenApiKeys: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                if (value.isBlank()) "未配置（$emptyHint）" else "已配置 · 尾号 ${value.takeLast(4)}",
                style = MaterialTheme.typography.bodySmall,
                color = if (value.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        TextButton(onClick = onOpenApiKeys) { Text("去配置") }
    }
}

/** 离线模型下载行：名称/说明 + 状态（未下载/下载中进度条/已就绪/失败）+ 下载按钮。 */
@Composable
internal fun ModelDownloadRow(
    title: String,
    subtitle: String,
    ready: Boolean,
    state: VoiceModelManager.ModelState,
    onDownload: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Text(
                when {
                    ready -> "已就绪"
                    state.downloading -> "下载中 %d%%".format((state.progress * 100).toInt())
                    state.error != null -> "失败：${state.error}"
                    else -> "未下载"
                },
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    ready -> MaterialTheme.colorScheme.primary
                    state.error != null -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            TextButton(onClick = onDownload, enabled = !ready && !state.downloading) {
                Text("下载")
            }
        }
        if (state.downloading) {
            LinearProgressIndicator(
                progress = { state.progress },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
    }
}

/** 设置分组标题（沿用一级页统一分组标题样式，外边距对齐设置页 16dp 栏距）。 */
@Composable
internal fun SettingsGroupHeader(title: String) {
    ContentSectionHeader(
        title = title,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 0.dp)
    )
}

// ─── 设置页视觉统一（2026-09 全面重构）：卡片分组 + 问号帮助 + 折叠面板 + 宽屏限宽 ───

/** 设置页正文容器：宽屏（折叠屏/平板）限宽居中，窄屏全宽——响应式收口，所有设置页统一套用。 */
@Composable
internal fun SettingsContentScope(content: @Composable (androidx.compose.foundation.layout.ColumnScope.() -> Unit)) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .widthIn(max = 840.dp)
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            content = content
        )
    }
}

/** 分组容器：同组设置项收进一个平面分组（ContentSection 无壳）；设置页正文无外边距，16dp 栏距在此提供。 */
@Composable
internal fun SettingsCard(content: @Composable (androidx.compose.foundation.layout.ColumnScope.() -> Unit)) {
    com.pyassist.ui.theme.ContentSection(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp), content = content)
    }
}

/** 标题行内联「?」帮助钮：点开弹窗看详细说明——长文案一律收进这里，不再堆在页面上。 */
@Composable
internal fun HelpIconButton(dialogTitle: String, dialogText: String) {
    var show by remember { mutableStateOf(false) }
    GlassIconButton(onClick = { show = true }) {
        Icon(
            Icons.Default.Info,
            contentDescription = "查看说明",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
    if (show) {
        GlassDialog(
            onDismissRequest = { show = false },
            title = { Text(dialogTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(dialogText, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = { show = false }) { Text("知道了") } }
        )
    }
}

/** 折叠面板：次要/参考内容默认收起（标题 + 展开箭头），点开才展开详情。 */
@Composable
internal fun CollapsibleSection(
    title: String,
    initiallyExpanded: Boolean = false,
    content: @Composable (androidx.compose.foundation.layout.ColumnScope.() -> Unit)
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Icon(
                if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = if (expanded) "收起" else "展开",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        if (expanded) {
            Column(modifier = Modifier.padding(horizontal = 12.dp), content = content)
        }
    }
}
