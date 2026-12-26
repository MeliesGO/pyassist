package com.pyassist.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pyassist.data.DockerImageCore
import com.pyassist.data.DockerImageManager
import com.pyassist.data.DockerRuntime
import com.pyassist.data.ServiceSupervisorCore
import com.pyassist.data.ServicesManager
import com.pyassist.di.AppEntryPoint
import com.pyassist.ui.common.OutputConsole
import com.pyassist.ui.common.rememberOutputConsoleState
import com.pyassist.ui.settings.EnvActionRow
import com.pyassist.ui.settings.SettingsCard
import com.pyassist.ui.settings.SettingsContentScope
import com.pyassist.ui.settings.SettingsGroupHeader
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 服务管家页：proot Ubuntu 常驻服务（upy supervisor 托管）的列表/启停/日志/新建/预设安装。
 * 管理面全走 ServicesManager → upy worker 127.0.0.1:8899（本机回环）；3s 轮询刷新状态灯。
 * 「Docker 服务」分区（镜像直跑，DockerRuntime 主进程 proot 托管，与 upy 体系并列互不影响）：
 * 拉取镜像（探测配置/进度进输出区/拉完自动登记）+ 启停/重启/日志/自启/删除（连 rootfs）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServicesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
    }
    val svc = remember { entryPoint.servicesManager() }
    val env = remember { entryPoint.ubuntuEnvManager() }
    val dockerRt = remember { entryPoint.dockerRuntime() }
    val dockerImages = remember { entryPoint.dockerImageManager() }

    var envReady by remember { mutableStateOf(env.isReady()) }
    var banner by remember { mutableStateOf<String?>(null) }        // 管理面不可用横幅
    var services by remember { mutableStateOf<List<ServicesManager.ServiceInfo>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val console = rememberOutputConsoleState()
    var showCreate by remember { mutableStateOf(false) }
    var logTarget by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<String?>(null) }
    // 编辑中的服务定义（含 env——经 loadDef 读定义文件原文预填）与编辑前的运行态（保存后决定是否现场重启）
    var editTarget by remember { mutableStateOf<ServiceSupervisorCore.ServiceDef?>(null) }
    var editWasRunning by remember { mutableStateOf(false) }
    // Docker 服务区状态
    var dockerInfos by remember { mutableStateOf<List<DockerRuntime.DockerInfo>?>(null) }
    var showDockerPull by remember { mutableStateOf(false) }
    var dockerLogTarget by remember { mutableStateOf<String?>(null) }
    var dockerDeleteTarget by remember { mutableStateOf<DockerRuntime.DockerInfo?>(null) }
    // docker 服务编辑目标（预填 loadDef 出来的定义）+ 编辑前是否运行中（用于「重启后生效」提示）
    var dockerEditTarget by remember { mutableStateOf<DockerImageCore.DockerDef?>(null) }
    var dockerEditWasRunning by remember { mutableStateOf(false) }

    // 3s 轮询：状态灯/运行时长/重启计数实时刷新（本机回环 HTTP，代价极低）
    LaunchedEffect(Unit) {
        while (true) {
            envReady = env.isReady()
            if (envReady) {
                try {
                    services = svc.listServices()
                    banner = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    banner = e.message ?: "管理面不可用"
                }
            } else {
                services = null
                banner = null
            }
            delay(3_000)
        }
    }

    // docker 服务轮询：主进程本地状态（定义文件+进程槽位），与 upy 管理面解耦——Ubuntu 未装也能跑已拉取的镜像
    LaunchedEffect(Unit) {
        while (true) {
            runCatching { dockerInfos = dockerRt.listInfos() }
            delay(3_000)
        }
    }

    /** 启停/重启/删除动作：错误进输出区，完事立即刷一次列表。 */
    fun act(what: String, block: suspend () -> String?) {
        scope.launch {
            busy = true
            try {
                block()?.let { console.append("✗ $what：$it") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                console.append("✗ $what：${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                runCatching { services = svc.listServices() }
            }
        }
    }

    /** docker 服务动作：错误进输出区，完事立即刷 docker 列表。 */
    fun dockerAct(what: String, block: suspend () -> String?) {
        scope.launch {
            busy = true
            try {
                block()?.let { console.append("✗ $what：$it") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                console.append("✗ $what：${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                runCatching { dockerInfos = dockerRt.listInfos() }
            }
        }
    }

    /** 拉取镜像（进度进输出区）→ 成功自动登记服务定义（镜像名以实际拉取元信息为准）。 */
    fun dockerPullAndRegister(imageInput: String, defSeed: DockerImageCore.DockerDef) {
        scope.launch {
            busy = true
            console.append("拉取镜像 $imageInput …")
            try {
                val meta = dockerImages.pull(imageInput) { console.append(it) }
                if (meta != null) {
                    val def = defSeed.copy(image = meta.display, createdAt = System.currentTimeMillis())
                    val err = dockerRt.saveDef(def)
                    console.append(
                        if (err == null) "✓ 已登记 docker 服务「${def.name}」（点「启动」运行）"
                        else "✗ 登记失败：$err"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                console.append("✗ 拉取失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                runCatching { dockerInfos = dockerRt.listInfos() }
            }
        }
    }

    fun installPreset(p: ServiceSupervisorCore.ServicePreset) {
        scope.launch {
            busy = true
            console.append("安装 ${p.name} …")
            try {
                svc.installPreset(p) { console.append(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                console.append("✗ 安装失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                runCatching { services = svc.listServices() }
            }
        }
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "服务管家", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
                if (!envReady) {
                    SettingsCard {
                        Text(
                            "Ubuntu 环境未安装——请先到「设置 → 运行环境」一键安装",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
                banner?.let {
                    SettingsCard {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Text(
                            "upy supervisor 托管：崩溃自动重拉 · 日志轮转 · 默认只听本机",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        com.pyassist.ui.settings.HelpIconButton(
                            dialogTitle = "常驻服务说明",
                            dialogText = "服务跑在 proot Ubuntu 内，由 upy worker 的 supervisor 托管：崩溃自动重拉（指数退避，连崩 5 次进失败态），日志 1MB 轮转。\n\n" +
                                "默认只听 127.0.0.1，要对外须在定义里显式写 host 0.0.0.0。定义文件在工作区 services/ 可直接改。\n\n" +
                                "注意：工作区是 noexec 挂载（chmod 无效）——要跑工作区里的二进制，在定义里填「二进制登台」（bins），启动时自动拷进 rootfs 执行。"
                        )
                    }
                }

                // ─── 服务列表 ───
                SettingsGroupHeader("服务")
                SettingsCard {
                    val list = services
                    when {
                        list == null -> Text(
                            "加载中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                        list.isEmpty() -> Text(
                            "还没有服务——下方预设一键安装，或新建自定义服务",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                        else -> list.forEach { s ->
                            ServiceRow(
                                s, busy,
                                onStart = { act("启动 ${s.name}") { svc.start(s.name) } },
                                onStop = { act("停止 ${s.name}") { svc.stop(s.name) } },
                                onRestart = { act("重启 ${s.name}") { svc.restart(s.name) } },
                                onLog = { logTarget = s.name },
                                onEdit = {
                                    scope.launch {
                                        val def = svc.loadDef(s.name)
                                        if (def != null) {
                                            editWasRunning = s.state == ServiceSupervisorCore.ServiceState.RUNNING ||
                                                s.state == ServiceSupervisorCore.ServiceState.WAITING
                                            editTarget = def
                                        } else {
                                            console.append("✗ 读取定义失败（services/${s.name}.json 缺失或损坏）")
                                        }
                                    }
                                },
                                onDelete = { deleteTarget = s.name }
                            )
                        }
                    }
                }
                EnvActionRow(
                    title = "新建自定义服务",
                    subtitle = "名称 + 工作目录 + 一条命令，supervisor 托管（可选开机自启）",
                    enabled = !busy && envReady
                ) { showCreate = true }

                // ─── Docker 服务（镜像直跑，主进程 proot 托管，与 upy 体系并列） ───
                SettingsGroupHeader("Docker 服务")
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Text(
                            "Docker 镜像直跑：拉镜像 → 顶层 proot 直挂 · 保活弱于上方服务",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        com.pyassist.ui.settings.HelpIconButton(
                            dialogTitle = "Docker 服务说明",
                            dialogText = "Docker 镜像直跑：skopeo/umoci 从镜像源拉取并解包 rootfs，主进程顶层 proot 直挂运行（不进 upy 体系）。\n\n" +
                                "保活弱于上方服务——主进程被杀服务即停，App 冷启动按「自启」重拉；崩溃重拉（指数退避）与日志轮转同上方惯例。\n\n" +
                                "proot 共享宿主网络：镜像暴露端口含 <1024 的请在启动命令里改高端口。\n\n" +
                                "已拉取的镜像不依赖 Ubuntu 环境本体也能跑。"
                        )
                    }
                    val dlist = dockerInfos
                    when {
                        dlist == null -> Text(
                            "加载中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                        dlist.isEmpty() -> Text(
                            "还没有 docker 服务——点下方「拉取镜像」",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                        else -> dlist.forEach { d ->
                            DockerRow(
                                d, busy,
                                onStart = { dockerAct("启动 ${d.name}") { dockerRt.start(d.name) } },
                                onStop = { dockerAct("停止 ${d.name}") { dockerRt.stop(d.name) } },
                                onRestart = { dockerAct("重启 ${d.name}") { dockerRt.restart(d.name) } },
                                onLog = { dockerLogTarget = d.name },
                                onEdit = {
                                    scope.launch {
                                        val def = dockerRt.loadDef(d.name)
                                        if (def != null) {
                                            dockerEditWasRunning = d.state == DockerRuntime.RunState.RUNNING ||
                                                d.state == DockerRuntime.RunState.WAITING
                                            dockerEditTarget = def
                                        } else {
                                            console.append("✗ 读取定义失败（services/docker/${d.name}.json 缺失或损坏）")
                                        }
                                    }
                                },
                                onToggleAutostart = { on ->
                                    dockerAct("自启设置 ${d.name}") { dockerRt.setAutostart(d.name, on) }
                                },
                                onDelete = { dockerDeleteTarget = d }
                            )
                        }
                    }
                }
                EnvActionRow(
                    title = "拉取镜像",
                    subtitle = "镜像名（可带 :tag，缺省 latest）→ 逐镜像源拉取并解包 rootfs（daocloud / 1ms.run 回退），拉完自动登记服务",
                    enabled = !busy && envReady
                ) { showDockerPull = true }

                // ─── 预设模板 ───
                SettingsGroupHeader("预设模板")
                SettingsCard {
                    ServiceSupervisorCore.PRESETS.forEach { p ->
                        val registered = services?.any { it.name == p.def.name } == true
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    p.name + (p.port?.let { " · :$it" } ?: ""),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    p.desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (p.installCmd == null) {
                                TextButton(onClick = { showCreate = true }, enabled = !busy && envReady) {
                                    Text("新建")
                                }
                            } else if (registered) {
                                Text(
                                    "已登记",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 12.dp)
                                )
                            } else {
                                TextButton(onClick = { installPreset(p) }, enabled = !busy && envReady) {
                                    Text("安装")
                                }
                            }
                        }
                    }
                }

                // ─── 输出 ───
                SettingsGroupHeader("输出")
                OutputConsole(console.text, minHeight = 60.dp, maxHeight = 240.dp)
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    if (showCreate) {
        ServiceDefDialog(
            busy = busy,
            initial = null,
            onDismiss = { showCreate = false },
            onSubmit = { def ->
                scope.launch {
                    busy = true
                    val err = svc.saveService(def)
                    busy = false
                    if (err == null) {
                        showCreate = false
                        console.append("✓ 已登记服务「${def.name}」")
                        runCatching { services = svc.listServices() }
                    } else {
                        console.append("✗ 保存失败：$err")
                    }
                }
            }
        )
    }

    // 修改已有服务：保存后若之前在跑则现场重启让新定义生效（svc_save 只落盘+换运行体定义，不动活进程）
    editTarget?.let { original ->
        ServiceDefDialog(
            busy = busy,
            initial = original,
            onDismiss = { editTarget = null },
            onSubmit = { def ->
                scope.launch {
                    busy = true
                    val err = svc.saveService(def)
                    if (err == null) {
                        console.append("✓ 已保存「${def.name}」定义")
                        if (editWasRunning) {
                            svc.restart(def.name)?.let { console.append("✗ 重启失败：$it") }
                                ?: console.append("✓ 已重启，新定义生效")
                        } else {
                            console.append("（服务未运行——下次启动生效）")
                        }
                        editTarget = null
                        runCatching { services = svc.listServices() }
                    } else {
                        console.append("✗ 保存失败：$err")
                    }
                    busy = false
                }
            }
        )
    }

    logTarget?.let { name ->
        ServiceLogDialog(svc, name) { logTarget = null }
    }

    if (showDockerPull) {
        DockerPullDialog(
            busy = busy,
            probeEnabled = envReady,
            onProbe = { img -> dockerImages.probe(img) { console.append(it) } },
            onDismiss = { showDockerPull = false },
            onSubmit = { imageInput, defSeed ->
                showDockerPull = false
                dockerPullAndRegister(imageInput, defSeed)
            }
        )
    }

    dockerEditTarget?.let { t ->
        DockerEditDialog(
            d = t,
            busy = busy,
            onDismiss = { dockerEditTarget = null },
            onSubmit = { newDef ->
                val wasRunning = dockerEditWasRunning
                val oldName = t.name
                val renamed = newDef.name != oldName
                dockerEditTarget = null
                dockerAct("修改 $oldName") {
                    // 改名：先停旧、删旧定义（rootfs 复用不删）、登记新名
                    if (renamed) dockerRt.stop(oldName)
                    val err = dockerRt.saveDef(newDef)
                    if (err == null && renamed) dockerRt.remove(oldName, deleteRootfs = false)
                    if (err == null) {
                        console.append(
                            "✓ 已保存${if (renamed) "（改名 $oldName → ${newDef.name}）" else ""}" +
                                if (wasRunning) "——重启后生效" else "——下次启动生效"
                        )
                    }
                    err
                }
            }
        )
    }

    dockerLogTarget?.let { name ->
        DockerLogDialog(dockerRt, name) { dockerLogTarget = null }
    }

    dockerDeleteTarget?.let { d ->
        GlassDialog(
            onDismissRequest = { dockerDeleteTarget = null },
            title = { Text("删除 docker 服务") },
            text = {
                Text(
                    "删除「${d.name}」？若在运行会先停止；定义文件删除，日志保留在工作区 services/logs/；" +
                        "镜像 rootfs（docker/${d.def?.image?.let { DockerImageCore.safeImageName(it) } ?: "?"}/）一并删除" +
                        "（被其他 docker 服务共用时保留）。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    dockerDeleteTarget = null
                    scope.launch {
                        busy = true
                        try {
                            console.append(dockerRt.remove(d.name, deleteRootfs = true))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            console.append("✗ 删除 ${d.name}：${e.message ?: e.javaClass.simpleName}")
                        } finally {
                            busy = false
                            runCatching { dockerInfos = dockerRt.listInfos() }
                        }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dockerDeleteTarget = null }) { Text("取消") } }
        )
    }

    deleteTarget?.let { name ->
        GlassDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除服务") },
            text = { Text("删除「$name」？若在运行会先停止；定义文件删除，日志保留在工作区 services/logs/。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    act("删除 $name") { svc.remove(name) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }
}

/** 服务行：状态灯 + 名称/命令 + 状态描述 + 启停/重启/日志/修改/删除按钮。 */
@Composable
private fun ServiceRow(
    s: ServicesManager.ServiceInfo,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onLog: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val dotColor = when (s.state) {
        ServiceSupervisorCore.ServiceState.RUNNING -> MaterialTheme.colorScheme.primary
        ServiceSupervisorCore.ServiceState.WAITING -> MaterialTheme.colorScheme.tertiary
        ServiceSupervisorCore.ServiceState.FAILED,
        ServiceSupervisorCore.ServiceState.DEF_ERROR -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val stateText = when (s.state) {
        ServiceSupervisorCore.ServiceState.RUNNING ->
            "运行中 · ${ServiceSupervisorCore.formatUptime(s.uptimeS)}" +
                (s.pid?.let { " · pid $it" } ?: "") +
                if (s.totalRestarts > 0) " · 重拉 ${s.totalRestarts} 次" else ""
        ServiceSupervisorCore.ServiceState.WAITING ->
            "崩溃待重拉（${s.nextRetryInS}s 后第 ${s.consecutiveRestarts} 次）"
        ServiceSupervisorCore.ServiceState.FAILED ->
            "失败：连崩超限（退出码 ${s.lastExitCode ?: "?"}），手动启动可复活"
        ServiceSupervisorCore.ServiceState.DEF_ERROR ->
            "定义错误：${s.defError ?: "解析失败"}"
        else ->
            "已停止" + (s.lastExitCode?.let { " · 上次退出码 $it" } ?: "")
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(s.name, style = MaterialTheme.typography.bodyMedium)
            if (s.autostart) {
                Spacer(Modifier.width(6.dp))
                Text(
                    "自启",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        Text(
            s.cmd,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2
        )
        Text(
            stateText,
            style = MaterialTheme.typography.bodySmall,
            color = dotColor
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (s.state == ServiceSupervisorCore.ServiceState.RUNNING ||
                s.state == ServiceSupervisorCore.ServiceState.WAITING
            ) {
                TextButton(onClick = onStop, enabled = !busy) { Text("停止") }
            } else {
                TextButton(onClick = onStart, enabled = !busy && s.state != ServiceSupervisorCore.ServiceState.DEF_ERROR) {
                    Text("启动")
                }
            }
            TextButton(onClick = onRestart, enabled = !busy && s.state != ServiceSupervisorCore.ServiceState.DEF_ERROR) {
                Text("重启")
            }
            TextButton(onClick = onLog, enabled = !busy) { Text("日志") }
            Spacer(Modifier.weight(1f))
            // 溢出菜单：修改/删除（挤满一行的 5 钮改主按钮+⋮——窄屏放不下曾把删除挤出屏幕）
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { menuOpen = true }, enabled = !busy) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                }
                com.pyassist.ui.theme.GlassDropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("修改") },
                        enabled = !busy,
                        onClick = { menuOpen = false; onEdit() }
                    )
                    DropdownMenuItem(
                        text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                        enabled = !busy,
                        onClick = { menuOpen = false; onDelete() }
                    )
                }
            }
        }
    }
}

/**
 * 新建/修改服务定义对话框（同一表单：[initial]=null 新建，非空修改且名称锁定——名称即定义文件名，改名=换服务）。
 * 全字段暴露：命令/工作目录/env（每行 KEY=VALUE）/重启策略/监听地址/自启；本地校验后交 svc_save 落盘。
 */
@Composable
private fun ServiceDefDialog(
    busy: Boolean,
    initial: ServiceSupervisorCore.ServiceDef?,
    onDismiss: () -> Unit,
    onSubmit: (ServiceSupervisorCore.ServiceDef) -> Unit
) {
    val isEdit = initial != null
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var workdir by remember { mutableStateOf(initial?.workdir ?: ServiceSupervisorCore.DEFAULT_WORKDIR) }
    var cmd by remember { mutableStateOf(initial?.cmd ?: "") }
    var envText by remember {
        mutableStateOf(initial?.env?.entries?.joinToString("\n") { "${it.key}=${it.value}" } ?: "")
    }
    var autostart by remember { mutableStateOf(initial?.autostart ?: false) }
    var restart by remember { mutableStateOf(initial?.restart ?: ServiceSupervisorCore.RestartPolicy.ON_FAILURE) }
    var host by remember { mutableStateOf(initial?.host ?: "127.0.0.1") }
    var binsText by remember { mutableStateOf(initial?.bins?.joinToString("\n") ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    GlassDialog(onDismissRequest = onDismiss) {
        // 表单 9 控件超半屏：键盘弹起/横屏会把底部「保存」推出窗口——可滚动包裹（2026-09 普查 #7）
        Column(modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
        Text(
            if (isEdit) "修改服务 · ${initial!!.name}" else "新建自定义服务",
            style = MaterialTheme.typography.headlineSmall
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = name, onValueChange = { name = it; error = null },
            label = { Text("名称（字母/数字/_/-）") }, singleLine = true,
            enabled = !isEdit,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = workdir, onValueChange = { workdir = it; error = null },
            label = { Text("工作目录（proot 内）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = cmd, onValueChange = { cmd = it; error = null },
            label = { Text("运行命令") },
            placeholder = { Text("如 python3 -m http.server 8000 --bind 127.0.0.1") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = envText, onValueChange = { envText = it; error = null },
            label = { Text("环境变量（可选，每行 KEY=VALUE）") },
            placeholder = { Text("如 PYASSIST_API=http://127.0.0.1:8765") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = binsText, onValueChange = { binsText = it; error = null },
            label = { Text("二进制登台（可选，每行一个 /root/shared 路径）") },
            placeholder = { Text("工作区是 noexec 挂载，可执行文件须登台进 rootfs 才能跑") },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "崩溃重启策略",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            ServiceSupervisorCore.RestartPolicy.entries.forEach { p ->
                FilterChip(
                    selected = restart == p,
                    onClick = { restart = p },
                    label = { Text(p.wire) },
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
        }
        Text(
            "监听地址（对外选 0.0.0.0，默认只听本机回环）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            listOf("127.0.0.1", "0.0.0.0").forEach { h ->
                FilterChip(
                    selected = host == h,
                    onClick = { host = h },
                    label = { Text(h) },
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
        ) {
            Text("开机自启（随 upy worker 拉起）", modifier = Modifier.weight(1f))
            Switch(checked = autostart, onCheckedChange = { autostart = it })
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                enabled = !busy,
                onClick = {
                    val env = mutableMapOf<String, String>()
                    var envErr: String? = null
                    envText.lines().forEachIndexed { i, line ->
                        val t = line.trim()
                        if (t.isNotEmpty()) {
                            val eq = t.indexOf('=')
                            if (eq <= 0) envErr = "第 ${i + 1} 行须为 KEY=VALUE 形态：$t"
                            else env[t.substring(0, eq).trim()] = t.substring(eq + 1)
                        }
                    }
                    envErr?.let { error = it; return@TextButton }
                    val def = ServiceSupervisorCore.ServiceDef(
                        name = name.trim(),
                        cmd = cmd.trim(),
                        workdir = workdir.trim().ifBlank { ServiceSupervisorCore.DEFAULT_WORKDIR },
                        env = env,
                        autostart = autostart,
                        restart = restart,
                        host = host,
                        bins = binsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    )
                    val err = ServiceSupervisorCore.validateDef(def)
                    if (err != null) error = err else onSubmit(def)
                }
            ) { Text("保存") }
        }
        }
    }
}

/** 日志查看对话框：tail 200 行，可手动刷新。 */
@Composable
private fun ServiceLogDialog(svc: ServicesManager, name: String, onDismiss: () -> Unit) {
    var lines by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadTick by remember { mutableStateOf(0) }

    LaunchedEffect(name, reloadTick) {
        lines = null
        error = null
        try {
            lines = svc.tailLog(name, 200)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message
        }
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("日志 · $name（尾 200 行）") },
        text = {
            val logScroll = rememberScrollState()
            LaunchedEffect(lines) { logScroll.scrollTo(logScroll.maxValue) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 320.dp)
                    .verticalScroll(logScroll)
            ) {
                SelectionContainer {
                    Text(
                        when {
                            error != null -> "✗ $error"
                            lines == null -> "加载中…"
                            lines!!.isEmpty() -> "（空）"
                            else -> lines!!.joinToString("\n")
                        },
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = { TextButton(onClick = { reloadTick++ }) { Text("刷新") } }
    )
}

/** docker 服务行：状态灯 + 名称/镜像 + 状态描述 + 低端口提醒 + 启停/重启/日志/自启/删除。 */
@Composable
private fun DockerRow(
    d: DockerRuntime.DockerInfo,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onLog: () -> Unit,
    onEdit: () -> Unit,
    onToggleAutostart: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val dotColor = when (d.state) {
        DockerRuntime.RunState.RUNNING -> MaterialTheme.colorScheme.primary
        DockerRuntime.RunState.WAITING -> MaterialTheme.colorScheme.tertiary
        DockerRuntime.RunState.FAILED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val stateText = when {
        d.defError != null -> "定义错误：${d.defError}"
        d.state == DockerRuntime.RunState.RUNNING ->
            "运行中 · ${ServiceSupervisorCore.formatUptime(d.uptimeS)}" +
                (d.pid?.let { " · pid $it" } ?: "") +
                if (d.totalRestarts > 0) " · 重拉 ${d.totalRestarts} 次" else ""
        d.state == DockerRuntime.RunState.WAITING ->
            "崩溃待重拉（${d.nextRetryInS}s 后第 ${d.consecutiveRestarts} 次）"
        d.state == DockerRuntime.RunState.FAILED ->
            "失败：连崩超限（退出码 ${d.lastExitCode ?: "?"}），手动启动可复活"
        else ->
            "已停止" + (d.lastExitCode?.let { " · 上次退出码 $it" } ?: "")
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(d.name, style = MaterialTheme.typography.bodyMedium)
            if (d.def?.autostart == true) {
                Spacer(Modifier.width(6.dp))
                Text(
                    "自启",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        Text(
            (d.def?.image ?: "（定义损坏）") +
                if (d.exposedPorts.isNotEmpty()) " · 端口 ${d.exposedPorts.joinToString()}" else "",
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2
        )
        Text(stateText, style = MaterialTheme.typography.bodySmall, color = dotColor)
        if (d.imageMissing) {
            Text(
                "镜像 rootfs 缺失——请重新拉取",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        DockerImageCore.lowPortHint(d.lowPorts)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = StatusColors.warning)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (d.state == DockerRuntime.RunState.RUNNING || d.state == DockerRuntime.RunState.WAITING) {
                TextButton(onClick = onStop, enabled = !busy) { Text("停止") }
            } else {
                TextButton(onClick = onStart, enabled = !busy && d.def != null && !d.imageMissing) { Text("启动") }
            }
            TextButton(onClick = onRestart, enabled = !busy && d.def != null) { Text("重启") }
            TextButton(onClick = onLog, enabled = !busy) { Text("日志") }
            Spacer(Modifier.weight(1f))
            // 溢出菜单：自启开关/修改/删除（主按钮+⋮——窄屏塞不下 6 钮+开关曾被挤出删除）
            var menuOpen by remember { mutableStateOf(false) }
            if (d.def != null) {
                Box {
                    TextButton(onClick = { menuOpen = true }, enabled = !busy) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                    }
                    com.pyassist.ui.theme.GlassDropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false }
                    ) {
                        // 自启开关放菜单内（点击切换并保持菜单开；行头有「自启」徽标提示当前态）
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (d.def.autostart) "开机自启：开（点击关闭）"
                                    else "开机自启：关（点击开启）"
                                )
                            },
                            enabled = !busy,
                            onClick = { onToggleAutostart(!d.def.autostart) }
                        )
                        DropdownMenuItem(
                            text = { Text("修改") },
                            enabled = !busy,
                            onClick = { menuOpen = false; onEdit() }
                        )
                        DropdownMenuItem(
                            text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                            enabled = !busy,
                            onClick = { menuOpen = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

/**
 * 拉取镜像对话框：镜像名（可带 :tag）/服务名（默认=镜像名）/启动命令（留空=镜像默认）/环境变量/自启；
 * 「探测配置」只取 inspect（端口/默认命令预览，含低端口提醒）；「拉取并登记」关闭对话框，
 * 拉取进度进页面输出区，拉完自动登记。
 */
@Composable
private fun DockerPullDialog(
    busy: Boolean,
    probeEnabled: Boolean,
    onProbe: suspend (String) -> DockerImageManager.ProbeResult?,
    onDismiss: () -> Unit,
    onSubmit: (imageInput: String, defSeed: DockerImageCore.DockerDef) -> Unit
) {
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameTouched by remember { mutableStateOf(false) }
    var cmd by remember { mutableStateOf("") }
    var envText by remember { mutableStateOf("") }
    var autostart by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<DockerImageManager.ProbeResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    GlassDialog(onDismissRequest = onDismiss) {
        // 表单+探测结果可能超半屏：可滚动包裹（同 ServiceDefDialog 惯例）
        Column(modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
        Text("拉取 Docker 镜像", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = image,
            onValueChange = {
                image = it; error = null; probeResult = null
                if (!nameTouched) {
                    name = runCatching {
                        DockerImageCore.defaultServiceName(DockerImageCore.normalizeImage(it).display)
                    }.getOrDefault(name)
                }
            },
            label = { Text("镜像名（可带 :tag，缺省 latest）") },
            placeholder = { Text("如 nginx 或 nginx:1.27") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it; nameTouched = true; error = null },
            label = { Text("服务名（字母/数字/_/-）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = cmd, onValueChange = { cmd = it; error = null },
            label = { Text("启动命令（留空 = 镜像默认 entrypoint/cmd）") },
            placeholder = { Text("如 nginx -g 'daemon off;' -c /etc/nginx/nginx.conf") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = envText, onValueChange = { envText = it; error = null },
            label = { Text("环境变量（可选，每行 KEY=VALUE）") },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
        ) {
            Text("开机自启（App 冷启动重拉）", modifier = Modifier.weight(1f))
            Switch(checked = autostart, onCheckedChange = { autostart = it })
        }
        probeResult?.let { p ->
            Text(
                "配置（源 ${p.ref}）：",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
            Text(
                "默认命令：${p.config.defaultCommand ?: "（无——须填启动命令）"}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (p.config.exposedPorts.isNotEmpty()) {
                Text(
                    "暴露端口：${p.config.exposedPorts.joinToString()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (p.config.env.isNotEmpty()) {
                Text(
                    "镜像环境变量 ${p.config.env.size} 项（启动时自动注入）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DockerImageCore.lowPortHint(p.config.lowPorts)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = StatusColors.warning)
            }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                enabled = probeEnabled && !busy && !probing && image.isNotBlank(),
                onClick = {
                    scope.launch {
                        probing = true
                        error = null
                        probeResult = null
                        try {
                            probeResult = onProbe(image)
                            if (probeResult == null) error = "探测失败（详见输出区）"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = "探测失败：${e.message ?: e.javaClass.simpleName}"
                        } finally {
                            probing = false
                        }
                    }
                }
            ) { Text(if (probing) "探测中…" else "探测配置") }
            TextButton(
                enabled = !busy && !probing,
                onClick = {
                    val env = mutableMapOf<String, String>()
                    var envErr: String? = null
                    envText.lines().forEachIndexed { i, line ->
                        val t = line.trim()
                        if (t.isNotEmpty()) {
                            val eq = t.indexOf('=')
                            if (eq <= 0) envErr = "第 ${i + 1} 行须为 KEY=VALUE 形态：$t"
                            else env[t.substring(0, eq).trim()] = t.substring(eq + 1)
                        }
                    }
                    envErr?.let { error = it; return@TextButton }
                    val ref = runCatching { DockerImageCore.normalizeImage(image) }
                        .getOrElse { error = it.message; return@TextButton }
                    val def = DockerImageCore.DockerDef(
                        name = name.trim(),
                        image = ref.display,
                        cmd = cmd.trim(),
                        env = env,
                        autostart = autostart
                    )
                    val err = DockerImageCore.validateDockerDef(def)
                    if (err != null) error = err else onSubmit(image, def)
                }
            ) { Text("拉取并登记") }
        }
        }
    }
}

/**
 * docker 服务编辑对话框：名称（可改名）/启动命令/环境变量/自启，预填现有定义；镜像不可改（要换镜像重新拉取）。
 * 命令修改对运行中的服务在下一次重启时生效（saveDef 只落盘定义，槽位跟随）。
 */
@Composable
private fun DockerEditDialog(
    d: DockerImageCore.DockerDef,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (DockerImageCore.DockerDef) -> Unit
) {
    var name by remember { mutableStateOf(d.name) }
    var cmd by remember { mutableStateOf(d.cmd) }
    var envText by remember { mutableStateOf(d.env.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    var autostart by remember { mutableStateOf(d.autostart) }
    var error by remember { mutableStateOf<String?>(null) }

    GlassDialog(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            Text("修改 docker 服务", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(
                "镜像：${d.image}（不可改——要换镜像请删除后重新拉取）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = name, onValueChange = { name = it; error = null },
                label = { Text("服务名（字母/数字/_/-，可改名）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = cmd, onValueChange = { cmd = it; error = null },
                label = { Text("启动命令（留空 = 镜像默认 entrypoint/cmd）") },
                placeholder = { Text("如 nginx -g 'daemon off;' -c /etc/nginx/nginx.conf") },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = envText, onValueChange = { envText = it; error = null },
                label = { Text("环境变量（可选，每行 KEY=VALUE）") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            ) {
                Text("开机自启（App 冷启动重拉）", modifier = Modifier.weight(1f))
                Switch(checked = autostart, onCheckedChange = { autostart = it })
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val env = mutableMapOf<String, String>()
                        var envErr: String? = null
                        envText.lines().forEachIndexed { i, line ->
                            val t = line.trim()
                            if (t.isNotEmpty()) {
                                val eq = t.indexOf('=')
                                if (eq <= 0) envErr = "第 ${i + 1} 行须为 KEY=VALUE 形态：$t"
                                else env[t.substring(0, eq).trim()] = t.substring(eq + 1)
                            }
                        }
                        envErr?.let { error = it; return@TextButton }
                        val newDef = DockerImageCore.DockerDef(
                            name = name.trim(),
                            image = d.image,
                            cmd = cmd.trim(),
                            env = env,
                            autostart = autostart,
                            createdAt = d.createdAt
                        )
                        val err = DockerImageCore.validateDockerDef(newDef)
                        if (err != null) error = err else onSubmit(newDef)
                    }
                ) { Text("保存") }
            }
        }
    }
}

/** docker 服务日志查看对话框：tail 200 行，可手动刷新。 */
@Composable
private fun DockerLogDialog(rt: DockerRuntime, name: String, onDismiss: () -> Unit) {
    var lines by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadTick by remember { mutableStateOf(0) }

    LaunchedEffect(name, reloadTick) {
        lines = null
        error = null
        try {
            lines = rt.tailLog(name, 200)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message
        }
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("日志 · $name（尾 200 行）") },
        text = {
            val logScroll = rememberScrollState()
            LaunchedEffect(lines) { logScroll.scrollTo(logScroll.maxValue) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 320.dp)
                    .verticalScroll(logScroll)
            ) {
                SelectionContainer {
                    Text(
                        when {
                            error != null -> "✗ $error"
                            lines == null -> "加载中…"
                            lines!!.isEmpty() -> "（空）"
                            else -> lines!!.joinToString("\n")
                        },
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = { TextButton(onClick = { reloadTick++ }) { Text("刷新") } }
    )
}
