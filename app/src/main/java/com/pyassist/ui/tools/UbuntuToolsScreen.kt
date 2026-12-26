package com.pyassist.ui.tools

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.data.UbuntuEnvCore
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.common.OutputConsole
import com.pyassist.ui.common.rememberOutputConsoleState
import com.pyassist.ui.settings.EnvActionRow
import com.pyassist.ui.settings.SettingsCard
import com.pyassist.ui.settings.SettingsContentScope
import com.pyassist.ui.settings.SettingsGroupHeader
import com.pyassist.ui.theme.LiquidTopBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Ubuntu 工具页（2026-09 IA 二轮瘦身）：只保留 Ubuntu 环境本体操作件——
 * 运行测试命令 / 压力测试 / 终端 / 自定义命令 + 常用环境（git/ffmpeg/python3-pip/nodejs apt 快捷装）
 * + 实时输出区。MCP 托管（nodejs+npm 卡与 6 预设卡）已归并到「工具 → MCP 客户端」统一管理；
 * 环境的安装/重置在「设置 → 运行环境」。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UbuntuToolsScreen(onBack: () -> Unit, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val env = remember { entryPoint.ubuntuEnvManager() }

    var ready by remember { mutableStateOf(env.isReady()) }
    var busy by remember { mutableStateOf(false) }
    var failReason by remember { mutableStateOf<String?>(null) }
    val console = rememberOutputConsoleState()
    var customCmd by remember { mutableStateOf("") }

    fun refresh() {
        ready = env.isReady()
    }

    fun runBusy(logStart: String, block: suspend () -> Unit) {
        scope.launch {
            busy = true
            failReason = null
            if (logStart.isNotEmpty()) console.append(logStart)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failReason = e.message ?: e.javaClass.simpleName
                console.append("✗ 失败：$failReason")
            } finally {
                busy = false
                refresh()
            }
        }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "Ubuntu 工具", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                // 环境未就绪提示（安装/重置在设置页）
                if (!ready) {
                    SettingsCard {
                        Text(
                            "Ubuntu 环境未安装——请先到「设置 → 运行环境」一键安装",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }

                // ─── 操作 ───
                SettingsGroupHeader("操作")
                SettingsCard {
                    EnvActionRow(
                        title = "运行测试命令",
                        subtitle = UbuntuEnvCore.TEST_COMMAND,
                        enabled = !busy && ready
                    ) {
                        runBusy("") {
                            env.runCommand(UbuntuEnvCore.TEST_COMMAND) { console.append(it) }
                        }
                    }
                    EnvActionRow(
                        title = "压力测试 apt-get update",
                        subtitle = "多进程高负载，专测 Android 12+ 幻象进程杀手会不会 SIGKILL",
                        enabled = !busy && ready
                    ) {
                        runBusy("") {
                            env.runCommand("apt-get update") { console.append(it) }
                        }
                    }
                    EnvActionRow(
                        title = "终端",
                        subtitle = "行式交互终端：长活 bash 会话，cd 与环境变量随会话保持",
                        enabled = !busy && ready
                    ) {
                        onOpenTerminal()
                    }
                    // 自定义命令（输入框 + 运行，输出照旧进输出区）
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (!busy && ready) 1f else 0.4f)
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customCmd,
                            onValueChange = { customCmd = it },
                            label = { Text("自定义命令") },
                            placeholder = { Text("如 ls ${UbuntuEnvCore.SHARED_MOUNT_GUEST}") },
                            singleLine = true,
                            enabled = !busy && ready,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                val cmd = customCmd.trim()
                                if (cmd.isNotEmpty()) runBusy("") { env.runCommand(cmd) { console.append(it) } }
                            },
                            enabled = !busy && ready && customCmd.isNotBlank()
                        ) { Text("运行") }
                    }
                }

                // ─── 本地 LLM（llama.cpp 托管：二进制/模型/服务/设为引擎） ───
                SettingsGroupHeader("本地 LLM（llama.cpp）")
                run {
                    val llama = remember { entryPoint.llamaCppManager() }
                    var llamaStatus by remember { mutableStateOf<com.pyassist.data.LlamaCppManager.LlamaStatus?>(null) }
                    var llamaBusy by remember { mutableStateOf(false) }
                    var llamaProgress by remember { mutableIntStateOf(-1) }
                    // 上下文件位（prefs 真相源；启动失败降档由 LlamaCppManager 重写 prefs 兜底同步）
                    var ctxSize by remember {
                        mutableIntStateOf(
                            com.pyassist.data.LlamaCppCore.sanitizeCtxSize(
                                VoiceWakeService.prefs(context).getInt(
                                    com.pyassist.data.LlamaCppCore.PREF_CTX_SIZE,
                                    com.pyassist.data.LlamaCppCore.DEFAULT_CTX_SIZE
                                )
                            )
                        )
                    }

                    fun refreshLlama() {
                        scope.launch { llamaStatus = llama.status() }
                    }
                    LaunchedEffect(Unit) { refreshLlama() }

                    fun llamaAction(logStart: String, block: suspend () -> Unit) {
                        scope.launch {
                            llamaBusy = true
                            if (logStart.isNotEmpty()) console.append(logStart)
                            try {
                                block()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                console.append("✗ 失败：${e.message ?: e.javaClass.simpleName}")
                            } finally {
                                llamaBusy = false
                                llamaProgress = -1
                                refreshLlama()
                            }
                        }
                    }

                    SettingsCard {
                        val st = llamaStatus
                        Text(
                            when (st?.state) {
                                null -> "状态查询中…"
                                com.pyassist.data.LlamaCppCore.LlamaState.NO_BINARY ->
                                    "未安装 llama.cpp（预编译包约 13MB，llama-server 自带 OpenAI 兼容端点）"
                                com.pyassist.data.LlamaCppCore.LlamaState.NO_MODEL ->
                                    "未选择模型——先在下方下载一个 GGUF"
                                com.pyassist.data.LlamaCppCore.LlamaState.STOPPED ->
                                    "已停止 · 当前模型 ${st.currentModel}"
                                com.pyassist.data.LlamaCppCore.LlamaState.RUNNING ->
                                    "运行中 · http://127.0.0.1:${st.port}/v1 · ${st.currentModel}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (st?.state == com.pyassist.data.LlamaCppCore.LlamaState.RUNNING)
                                MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )

                        if (st != null && !st.binaryInstalled) {
                            EnvActionRow(
                                title = "安装 llama.cpp",
                                subtitle = "GitHub Releases ubuntu-arm64 预编译包，解压到 /usr/local/llama",
                                enabled = !llamaBusy && ready
                            ) {
                                llamaAction("安装 llama.cpp …") {
                                    llama.installBinary(
                                        onStage = { console.append(it) },
                                        onProgress = { llamaProgress = it },
                                        onLog = { console.append(it) }
                                    )
                                }
                            }
                            if (llamaBusy && llamaProgress >= 0) {
                                Text(
                                    "下载中 $llamaProgress%",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                                )
                            }
                        }

                        if (st != null && st.binaryInstalled) {
                            Text(
                                "模型（GGUF，存 Ubuntu /root/models/llm/；点行选为当前模型）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                            com.pyassist.data.LlamaCppCore.MODEL_PRESETS.forEach { p ->
                                val downloaded = p.fileName in st.downloaded
                                val current = p.fileName == st.currentModel
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .alpha(if (downloaded || !llamaBusy) 1f else 0.4f)
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    RadioButton(
                                        selected = current,
                                        onClick = { llamaAction("") { llama.setCurrent(p.fileName) } },
                                        enabled = downloaded && !llamaBusy
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(p.name, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            p.hint + if (downloaded) " · 已下载" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (downloaded) {
                                        TextButton(
                                            onClick = {
                                                llamaAction("") {
                                                    if (llama.deleteModel(p.fileName)) console.append("已删除 ${p.fileName}")
                                                }
                                            },
                                            enabled = !llamaBusy && st.state != com.pyassist.data.LlamaCppCore.LlamaState.RUNNING
                                        ) { Text("删除") }
                                    } else {
                                        TextButton(
                                            onClick = {
                                                llamaAction("下载 ${p.name} …") {
                                                    llama.downloadModel(
                                                        p,
                                                        onProgress = { llamaProgress = it },
                                                        onLog = { console.append(it) }
                                                    )
                                                }
                                            },
                                            enabled = !llamaBusy && ready
                                        ) { Text("下载") }
                                    }
                                }
                            }
                            if (llamaBusy && llamaProgress >= 0) {
                                Text(
                                    "下载中 $llamaProgress%（2GB 级模型，耐心等待；中断重下自动整包重试）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                                )
                            }
                            // 上下文（KV 缓存档位）设置行：三档单选，改 prefs 即存；
                            // 服务运行中改动仅写 prefs，下次启动生效（就地复用启停 UI 重启）
                            val ctxLabels = mapOf(4096 to "均衡", 6144 to "宽裕", 8192 to "极限")
                            EnvActionRow(
                                title = "上下文",
                                subtitle = "当前生效：$ctxSize（${ctxLabels[ctxSize]}）· 已开 KV q4_0 量化 + FlashAttention，这是 8K 档省内存的前提",
                                enabled = false,
                                onClick = {}
                            )
                            com.pyassist.data.LlamaCppCore.CTX_CHOICES.forEach { c ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .alpha(if (!llamaBusy) 1f else 0.4f)
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    RadioButton(
                                        selected = ctxSize == c,
                                        onClick = {
                                            ctxSize = c
                                            VoiceWakeService.prefs(context).edit()
                                                .putInt(com.pyassist.data.LlamaCppCore.PREF_CTX_SIZE, c)
                                                .apply()
                                            console.append(
                                                "上下文已设为 $c（${ctxLabels[c]}）" +
                                                    if (st.state == com.pyassist.data.LlamaCppCore.LlamaState.RUNNING)
                                                        "，重启服务后生效" else ""
                                            )
                                        },
                                        enabled = !llamaBusy
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("$c · ${ctxLabels[c]}", style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            when (c) {
                                                4096 -> "均衡档 · 内存友好，推荐起步"
                                                6144 -> "宽裕档 · 更长对话历史"
                                                else -> "极限档 · 依赖 KV 量化，长上下文推理变慢"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            Row(modifier = Modifier.padding(horizontal = 8.dp)) {
                                TextButton(
                                    onClick = {
                                        llamaAction("启动 llama-server（模型加载需数十秒）…") {
                                            if (llama.ensureServer()) {
                                                console.append("✓ llama-server 已就绪：${com.pyassist.data.LlamaCppCore.OPENAI_BASE_URL}")
                                            } else {
                                                console.append("✗ 启动失败（详见 logcat LlamaCppManager）")
                                            }
                                        }
                                    },
                                    enabled = !llamaBusy && st.state == com.pyassist.data.LlamaCppCore.LlamaState.STOPPED
                                ) { Text("启动服务") }
                                TextButton(
                                    onClick = { llamaAction("") { llama.stopServer(); console.append("已停止 llama-server") } },
                                    enabled = !llamaBusy && st.state == com.pyassist.data.LlamaCppCore.LlamaState.RUNNING
                                ) { Text("停止") }
                            }
                            EnvActionRow(
                                title = "设为意图解析引擎",
                                subtitle = "把 AI 引擎切到本地端点 ${com.pyassist.data.LlamaCppCore.OPENAI_BASE_URL}（无 Key，可随时在「AI 引擎 → 意图解析引擎」切回）",
                                enabled = !llamaBusy && st.currentModel != null
                            ) {
                                llamaAction("") {
                                    val err = llama.applyAsEngine()
                                    console.append(
                                        if (err == null) "✓ 已设为意图解析引擎（本地 LLM · ${st.currentModel}）"
                                        else "✗ $err"
                                    )
                                }
                            }
                        }
                    }
                }

                // ─── 常用环境（apt 快捷安装，装完即可在自定义命令/脚本里用） ───
                SettingsGroupHeader("常用环境")
                SettingsCard {
                    Text(
                        "一键 apt-get install -y，超时 900s，退出码见输出区",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    FlowRow(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        listOf("git", "ffmpeg", "python3-pip", "nodejs").forEach { pkg ->
                            TextButton(
                                onClick = {
                                    runBusy("安装 $pkg …") {
                                        env.runCommand("apt-get install -y $pkg", 900_000) { console.append(it) }
                                    }
                                },
                                enabled = !busy && ready
                            ) { Text(pkg) }
                        }
                    }
                }

                // ─── 输出 ───
                SettingsGroupHeader("输出")
                OutputConsole(console.text)
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}
