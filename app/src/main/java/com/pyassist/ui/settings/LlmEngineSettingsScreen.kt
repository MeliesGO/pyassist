package com.pyassist.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pyassist.data.OpenAiProfileStore
import com.pyassist.trigger.voice.VoiceCommandDispatcher
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 大脑（LLM）页（设置体系重构 P2 三合一）：意图解析引擎 + API Key 管理 + OpenAI 平台管理 三页合一。
 * 顶部当前平台大卡（点按展开平台列表：名称/URL/模型/Key 四字段内联编辑、点按行即激活、可增删）；
 * 「API Key」组维护独立 Key（MiMo）；「高级」组 = 请求超时 / 视觉模型 / 生成失败自动修复一轮。
 * 切换即时生效（Dispatcher 每次分发读 prefs），影响面：语音助手 · AI 聊天 · 代码生成 · 定时任务 · 条件判定。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LlmEngineSettingsScreen(
    onBack: () -> Unit,
    // P2 三合一后平台管理已内联本页，该回调不再使用（PyNavHost 路由不动、原样传入，仅为签名兼容）
    onOpenOpenAiProfiles: () -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val prefs = remember { VoiceWakeService.prefs(context) }

    var provider by remember { mutableStateOf(VoiceWakeService.llmProvider(prefs)) }
    var ollamaUrl by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_OLLAMA_URL, VoiceWakeService.DEFAULT_OLLAMA_URL) ?: VoiceWakeService.DEFAULT_OLLAMA_URL)
    }
    var ollamaModel by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_OLLAMA_MODEL, VoiceWakeService.DEFAULT_OLLAMA_MODEL) ?: VoiceWakeService.DEFAULT_OLLAMA_MODEL)
    }
    var llmTimeout by remember {
        mutableStateOf(VoiceWakeService.llmTimeoutSec(prefs).toString())
    }
    var visionModel by remember {
        mutableStateOf(prefs.getString(VoiceWakeService.KEY_VISION_MODEL, "") ?: "")
    }
    // 判图引擎（多模态：screen_act/view_image；follow=跟随意图解析引擎，本地慢可切云端）
    var visionEngine by remember {
        mutableStateOf(VoiceWakeService.visionEngine(prefs))
    }
    // E5b 僵尸键上 UI：脚本试跑失败自动修复一轮（VoiceCommandDispatcher.KEY_AUTO_FIX，默认开）
    var autoFix by remember {
        mutableStateOf(prefs.getBoolean(VoiceCommandDispatcher.KEY_AUTO_FIX, true))
    }

    // OpenAI 平台列表：增删改/切换后自增触发重算（SharedPreferences 无观察机制）
    var profileTick by remember { mutableIntStateOf(0) }
    val profiles = remember(profileTick) { OpenAiProfileStore.load(prefs) }
    val activeProfile = remember(profileTick) { OpenAiProfileStore.activeProfile(prefs) }
    // 平台列表展开（当前平台大卡点按切换）
    var platformListExpanded by remember { mutableStateOf(false) }
    // 内联编辑中的平台（id 为空串 = 新增哨兵；null = 无）
    var editingProfileId by remember { mutableStateOf<String?>(null) }
    // 独立 Key（MiMo）编辑对话框
    var editingStandaloneKey by remember { mutableStateOf<ApiKeySpec?>(null) }
    // 请求超时编辑对话框
    var editingTimeout by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "大脑（LLM）",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
            // 影响面预告（全局杠杆规范）：平台/后端切换一处生效、多处消费，顶部固定文案
            Text(
                "切换后：语音助手 · AI 聊天 · 代码生成 · 定时任务 · 条件判定 全部走新平台",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )

            SettingsGroupHeader("后端选择")

            SettingsCard {
            SelectableOptionRow(
                title = "OpenAI 兼容（云端）",
                subtitle = "DeepSeek / 通义 / OpenAI 等；未配置平台时用内置 MiMo 端点",
                selected = provider == VoiceWakeService.LLM_PROVIDER_OPENAI,
                onClick = {
                    provider = VoiceWakeService.LLM_PROVIDER_OPENAI
                    prefs.edit().putString(VoiceWakeService.KEY_LLM_PROVIDER, provider).apply()
                }
            )
            SelectableOptionRow(
                title = "本地模型服务（Ollama）",
                subtitle = "离线免费，响应较慢（需在 Termux 里 ollama serve）",
                selected = provider == VoiceWakeService.LLM_PROVIDER_OLLAMA,
                onClick = {
                    provider = VoiceWakeService.LLM_PROVIDER_OLLAMA
                    prefs.edit().putString(VoiceWakeService.KEY_LLM_PROVIDER, provider).apply()
                }
            )
            }

            // 按所选后端显示各自配置（切换即时生效：Dispatcher 每次分发时读 prefs，无需重启）
            if (provider == VoiceWakeService.LLM_PROVIDER_OLLAMA) {
                SettingsGroupHeader("本地服务配置")

                SettingsCard {
                SettingField(
                    label = "服务地址",
                    value = ollamaUrl,
                    onValueChange = {
                        ollamaUrl = it
                        prefs.edit().putString(VoiceWakeService.KEY_OLLAMA_URL, it.trim()).apply()
                    },
                    hint = "本机 Termux 用默认 http://127.0.0.1:11434 即可"
                )
                SettingField(
                    label = "模型名",
                    value = ollamaModel,
                    onValueChange = {
                        ollamaModel = it
                        prefs.edit().putString(VoiceWakeService.KEY_OLLAMA_MODEL, it.trim()).apply()
                    },
                    hint = "需已 ollama pull，如 qwen2.5-coder:3b；本地小模型不适合代码生成/Agent"
                )
                }
            } else {
                // ─── 当前平台大卡：点按展开平台列表（原「平台管理」页平铺进来，不再 4 层） ───
                SettingsGroupHeader("当前平台")

                ContentCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clickable { platformListExpanded = !platformListExpanded },
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                if (activeProfile == null) {
                                    Text("未配置平台", style = MaterialTheme.typography.titleLarge)
                                    Text(
                                        "暂用内置 MiMo 端点（零配置可用）；点按添加 DeepSeek / 通义 / OpenAI 等",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                } else {
                                    Text(activeProfile.name, style = MaterialTheme.typography.titleLarge)
                                    Text(
                                        activeProfile.model.ifBlank { "未配置模型" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    Text(
                                        activeProfile.baseUrl,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                    Text(
                                        if (activeProfile.apiKey.isBlank()) "连接状态：未配置 Key（无鉴权直连）"
                                        else "连接状态：Key 已配置 · 尾号 ${activeProfile.apiKey.takeLast(4)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (activeProfile.apiKey.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                            Icon(
                                if (platformListExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = if (platformListExpanded) "收起平台列表" else "展开平台列表",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (platformListExpanded) {
                            Text(
                                "点按平台行即切换使用；「编辑」展开名称 / 地址 / 模型 / Key 四字段内联修改。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                            profiles.forEach { p ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = editingProfileId == null) {
                                            // 点按即激活（save 同步写旧版单端点键，消费方零改动）
                                            OpenAiProfileStore.save(prefs, profiles, p.id)
                                            profileTick++
                                        }
                                        .padding(vertical = 8.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(p.name, style = MaterialTheme.typography.titleMedium)
                                            Text(
                                                "${p.model.ifBlank { "未配置模型" }} · ${p.baseUrl.ifBlank { "未配置地址" }}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(top = 2.dp)
                                            )
                                            Text(
                                                if (p.apiKey.isBlank()) "Key 未配置" else "Key 已配置 · 尾号 ${p.apiKey.takeLast(4)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (p.apiKey.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                                                else MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(top = 2.dp)
                                            )
                                        }
                                        if (p.id == activeProfile?.id) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "当前使用",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        TextButton(onClick = {
                                            editingProfileId = if (editingProfileId == p.id) null else p.id
                                        }) { Text(if (editingProfileId == p.id) "收起" else "编辑") }
                                    }
                                    // 内联编辑器（原平台编辑弹窗内容内联）：四字段 + 保存/删除
                                    if (editingProfileId == p.id) {
                                        ProfileInlineEditor(
                                            initial = p,
                                            isNew = false,
                                            onSave = { updated ->
                                                val list = profiles.map { if (it.id == updated.id) updated else it }
                                                OpenAiProfileStore.save(prefs, list, activeProfile?.id)
                                                profileTick++
                                                editingProfileId = null
                                            },
                                            onDelete = {
                                                OpenAiProfileStore.save(
                                                    prefs, profiles.filter { it.id != p.id }, null
                                                )
                                                profileTick++
                                                editingProfileId = null
                                            }
                                        )
                                    }
                                }
                                if (profiles.lastOrNull() != p) {
                                    androidx.compose.material3.HorizontalDivider(
                                        modifier = Modifier.padding(vertical = 4.dp)
                                    )
                                }
                            }
                            if (profiles.isEmpty()) {
                                Text(
                                    "还没有平台；添加后即可一键切换。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                            TextButton(
                                onClick = { editingProfileId = "" },
                                enabled = editingProfileId == null,
                                modifier = Modifier.padding(top = 4.dp)
                            ) { Text("＋ 添加平台") }
                            // 新增平台内联编辑器
                            if (editingProfileId == "") {
                                ProfileInlineEditor(
                                    initial = OpenAiProfileStore.Profile(id = "", name = "", baseUrl = ""),
                                    isNew = true,
                                    onSave = { updated ->
                                        val list = profiles + updated.copy(id = OpenAiProfileStore.newId())
                                        // activeId 传当前激活：save 内部会在列表为空/失活时自动落到第一个（新增首平台即自动激活）
                                        OpenAiProfileStore.save(prefs, list, activeProfile?.id)
                                        profileTick++
                                        editingProfileId = null
                                    },
                                    onDelete = { editingProfileId = null }
                                )
                            }
                        }
                    }
                }
            }

            // ─── API Key 组：独立 Key（MiMo）；平台 Key 随上方平台行编辑 ───
            SettingsGroupHeader("API Key")

            SettingsCard {
            Text(
                "密钥仅保存在本机，不会随脚本 / skill 组合包导出；OpenAI 兼容各平台的 Key 在上方平台列表里随平台编辑。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
            API_KEY_SPECS.forEach { spec ->
                val value = remember(profileTick) { prefs.getString(spec.prefKey, "") ?: "" }
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(spec.title, style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (value.isBlank()) spec.emptyHint else "已配置 · 尾号 ${value.takeLast(4)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (value.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                            Text(
                                spec.usage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        if (value.isNotBlank()) {
                            TextButton(onClick = { clipboard.setText(AnnotatedString(value)) }) { Text("复制") }
                        }
                        TextButton(onClick = { editingStandaloneKey = spec }) { Text("编辑") }
                    }
                }
            }
            }

            SettingsGroupHeader("高级")

            SettingsCard {
            // 请求超时（一等行，副标题实时显示当前值；推理模型/长代码生成任务可调大）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { editingTimeout = true }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("请求超时", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "当前 ${VoiceWakeService.llmTimeoutSec(prefs)} 秒 · 默认 ${VoiceWakeService.DEFAULT_LLM_TIMEOUT_SEC} 秒；Kimi K 系列等推理模型生成较慢，可调到 300~600",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Text(
                    "${VoiceWakeService.llmTimeoutSec(prefs)} 秒",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            // 判图引擎（2026-10-04）：本地视觉模型判图太慢时的云端切换出口
            SettingsGroupHeader("判图引擎")
            SettingsCard {
            SelectableOptionRow(
                title = "跟随意图解析引擎",
                subtitle = "主引擎在本地就走本地、在云端就走云端（默认）",
                selected = visionEngine == "follow",
                onClick = {
                    visionEngine = "follow"
                    prefs.edit().putString(VoiceWakeService.KEY_VISION_ENGINE, "follow").apply()
                }
            )
            SelectableOptionRow(
                title = "本地模型服务（Ollama）",
                subtitle = "离线免费；但视觉模型判图明显较慢，适合不赶时间的场景",
                selected = visionEngine == "ollama",
                onClick = {
                    visionEngine = "ollama"
                    prefs.edit().putString(VoiceWakeService.KEY_VISION_ENGINE, "ollama").apply()
                }
            )
            SelectableOptionRow(
                title = "云端（OpenAI 兼容）",
                subtitle = "用上方 OpenAI 平台端点判图，秒级返回；看图/截图验收都走这里",
                selected = visionEngine == "openai",
                onClick = {
                    visionEngine = "openai"
                    prefs.edit().putString(VoiceWakeService.KEY_VISION_ENGINE, "openai").apply()
                }
            )
            }

            // G2 视觉屏幕操作（Agent「screen_act」/脚本 pyext.vision）：多模态模型，留空=回落上面配置的文本模型
            SettingField(
                label = "视觉模型（可选）",
                value = visionModel,
                onValueChange = {
                    visionModel = it
                    prefs.edit().putString(VoiceWakeService.KEY_VISION_MODEL, it.trim()).apply()
                },
                hint = "Agent 视觉操作屏幕专用；留空用文本模型（不支持图片会调不动）。OpenAI 端如 gpt-4o / qwen-vl-max；Ollama 端需已 pull 的视觉模型如 qwen2.5vl:3b"
            )

            // P5 僵尸键上 UI：agent_autofix（VoiceCommandDispatcher / AiChatViewModel 消费，默认开）
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("生成失败自动修复一轮", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "AI 写脚本试跑失败后，自动带着报错再修一次（每个任务限一轮）；关掉则失败即停",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = autoFix,
                    onCheckedChange = {
                        autoFix = it
                        prefs.edit().putBoolean(VoiceCommandDispatcher.KEY_AUTO_FIX, it).apply()
                    }
                )
            }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Text(
                    "切换后端/平台即时生效；意图解析、代码生成、Agent 共用同一引擎。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                HelpIconButton(
                    dialogTitle = "大脑（LLM）说明",
                    dialogText = "意图解析、AI 聊天、代码生成、定时任务、条件判定、Agent、视觉屏幕操作共用此处的引擎配置。\n\n" +
                        "OpenAI 兼容可维护多个平台（地址/模型/Key），点按平台行一键切换；未配置平台时回落内置 MiMo 端点（零配置可用）。切换后：语音助手 · AI 聊天 · 代码生成 · 定时任务 · 条件判定 全部走新平台。\n\n" +
                        "本地模型服务（Ollama）需在本机（如 Termux）跑 ollama serve，离线免费但小模型能力有限，不适合代码生成/Agent。"
                )
            }
            }
        }
    }

    // ─── 请求超时编辑弹窗 ───
    if (editingTimeout) {
        var text by remember { mutableStateOf(llmTimeout) }
        GlassDialog(
            onDismissRequest = { editingTimeout = false },
            title = { Text("请求超时（秒）") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(4) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("秒数") },
                    singleLine = true
                )
            },
            dismissButton = {
                TextButton(onClick = { editingTimeout = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    text.toIntOrNull()?.let {
                        val clamped = it.coerceAtLeast(1)
                        llmTimeout = clamped.toString()
                        prefs.edit().putString(VoiceWakeService.KEY_LLM_TIMEOUT_SEC, llmTimeout).apply()
                    }
                    editingTimeout = false
                }) { Text("保存") }
            }
        )
    }

    // ─── 独立 Key（MiMo）编辑弹窗：明文切换 / 清除（原 API Key 管理页逻辑） ───
    editingStandaloneKey?.let { spec ->
        var text by remember(spec) { mutableStateOf(prefs.getString(spec.prefKey, "") ?: "") }
        var showPlain by remember(spec) { mutableStateOf(false) }
        GlassDialog(
            onDismissRequest = { editingStandaloneKey = null },
            title = { Text(spec.title) },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(spec.hint) },
                        singleLine = true,
                        visualTransformation = if (showPlain) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showPlain = !showPlain }) {
                                Text(if (showPlain) "隐藏" else "显示")
                            }
                        }
                    )
                    Text(
                        spec.usage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { editingStandaloneKey = null }) { Text("取消") }
            },
            confirmButton = {
                Row {
                    if (!(prefs.getString(spec.prefKey, "") ?: "").isBlank()) {
                        TextButton(onClick = {
                            prefs.edit().remove(spec.prefKey).apply()
                            profileTick++
                            editingStandaloneKey = null
                        }) { Text("清除", color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton(onClick = {
                        prefs.edit().putString(spec.prefKey, text.trim()).apply()
                        profileTick++
                        editingStandaloneKey = null
                    }) { Text("保存") }
                }
            }
        )
    }
}

/**
 * 平台内联编辑器（原平台编辑弹窗内容内联化）：名称 / API 地址 / 模型 / Key 四字段，
 * 显隐 Key 明文；isNew=false 时提供删除。
 */
@Composable
private fun ProfileInlineEditor(
    initial: OpenAiProfileStore.Profile,
    isNew: Boolean,
    onSave: (OpenAiProfileStore.Profile) -> Unit,
    onDelete: () -> Unit
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var url by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var model by remember(initial.id) { mutableStateOf(initial.model) }
    var key by remember(initial.id) { mutableStateOf(initial.apiKey) }
    var showPlain by remember(initial.id) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("平台名称") },
            singleLine = true,
            supportingText = { Text("如 DeepSeek / 通义 / OpenAI") }
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("API 地址（Base URL）") },
            singleLine = true,
            supportingText = { Text("如 https://api.deepseek.com/v1") }
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("模型名") },
            singleLine = true,
            supportingText = { Text("如 deepseek-chat / qwen-plus / gpt-4o-mini") }
        )
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("API Key") },
            singleLine = true,
            visualTransformation = if (showPlain) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { showPlain = !showPlain }) {
                    Text(if (showPlain) "隐藏" else "显示")
                }
            }
        )
        if (name.isBlank() || url.isBlank()) {
            Text(
                "平台名称与 API 地址为必填",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Row(modifier = Modifier.padding(top = 4.dp)) {
            if (!isNew) {
                TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
            TextButton(
                enabled = name.isNotBlank() && url.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            baseUrl = url.trim(),
                            model = model.trim(),
                            apiKey = key.trim()
                        )
                    )
                }
            ) { Text("保存") }
        }
    }
}
