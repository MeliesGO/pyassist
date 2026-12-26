package com.pyassist.ui.packages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.StatusChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.pyassist.data.PackageRepository
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar

/** pip 包管理页（底部导航一级 tab，无返回键）：API 文档入口 + 预装包清单 + 运行时安装（输入包名、进度、list_runtime 列表、左滑卸载）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackageScreen(
    onOpenDocs: () -> Unit,
    onBack: () -> Unit = {},
    viewModel: PackageViewModel = hiltViewModel()
) {
    val packages by viewModel.packages.collectAsState()
    val runtimePackages by viewModel.runtimePackages.collectAsState()
    val input by viewModel.input.collectAsState()
    val installing by viewModel.installing.collectAsState()
    val message by viewModel.message.collectAsState()

    val presetPackages = packages.filter { it.source == PackageRepository.SOURCE_PRESET }

    val snackbarHostState = remember { SnackbarHostState() }
    // 卸载确认目标（非空时弹确认框）
    var uninstallTarget by remember { mutableStateOf<RuntimePackage?>(null) }
    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "pip 包管理",
                onBack = onBack
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(16.dp)
        ) {
            item { DocsEntryCard(onClick = onOpenDocs) }

            item { SectionHeader("预装包（随应用打包，构建期确定）") }
            items(presetPackages, key = { "preset_${it.id}" }) { pkg ->
                PresetItem(name = pkg.name)
            }

            item { SectionHeader("运行时安装（装入 files/pylibs）") }
            item {
                InstallPanel(
                    input = input,
                    installing = installing,
                    onInputChange = { viewModel.input.value = it },
                    onInstall = { viewModel.install() }
                )
            }
            // 镜像源配置（国内加速；语音/AI 安装同一镜像，经文件共享给 :py 进程）
            item {
                val mirror by viewModel.mirrorUrl.collectAsState()
                var mirrorInput by remember(mirror) { mutableStateOf(mirror) }
                OutlinedTextField(
                    value = mirrorInput,
                    onValueChange = { mirrorInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("pip 镜像源（可选）") },
                    placeholder = { Text("https://pypi.tuna.tsinghua.edu.cn/simple") },
                    singleLine = true,
                    trailingIcon = {
                        TextButton(
                            onClick = { viewModel.setMirror(mirrorInput) },
                            enabled = mirrorInput.trim() != mirror
                        ) { Text("保存") }
                    }
                )
                Text(
                    "留空用 PyPI 官方源；国内网络建议配置镜像加速",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (runtimePackages.isEmpty()) {
                item {
                    Text(
                        "还没有运行时安装的包",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(runtimePackages, key = { "runtime_${it.name}" }) { pkg ->
                    RuntimeItem(pkg = pkg, onUninstall = { uninstallTarget = pkg })
                }
            }
        }
    }

    // 卸载二次确认（左滑即删不可逆，目录删除无法恢复）
    uninstallTarget?.let { pkg ->
        GlassDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载 ${pkg.name}？") },
            text = { Text("将从 files/pylibs 删除该包的文件，卸载后需重装才能用；正在使用它的脚本会报 ImportError。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.uninstall(pkg)
                    uninstallTarget = null
                }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { uninstallTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp)
    )
}

/** API 文档入口卡片：跳转 assets/pyassist_skill.md 的全屏文档页。 */
@Composable
private fun DocsEntryCard(onClick: () -> Unit) {
    ContentCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Text(
                "pyext/pyassist API 文档",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 预装包列表项：名称 + “预装”标签，不可卸载。 */
@Composable
private fun PresetItem(name: String) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            StatusChip("预装", MaterialTheme.colorScheme.primary)
        }
    }
}

/** 安装面板：输入框 + 安装按钮 + 常驻支持范围提示 + 安装进度。 */
@Composable
private fun InstallPanel(
    input: String,
    installing: Boolean,
    onInputChange: (String) -> Unit,
    onInstall: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                enabled = !installing,
                singleLine = true,
                placeholder = { Text("包名 或 包名==版本") }
            )
            Button(onClick = onInstall, enabled = !installing && input.isNotBlank()) {
                Text("安装")
            }
        }
        // 常驻提示：纯 Python 包直接装；含 C 扩展的包自动尝试 Chaquopy 官方预编译 wheel
        Text(
            "支持纯 Python 包；numpy/pandas 等原生库会自动尝试 Chaquopy 官方预编译版本（仅主流库），装不上只能改 build.gradle 预装重新打包",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (installing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                "正在安装 $input，pip 联网下载可能需要 1-2 分钟，请耐心等待…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** 运行时包列表项：左滑出红色删除背景即卸载（删 pylibs 目录 + 删记录）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RuntimeItem(pkg: RuntimePackage, onUninstall: () -> Unit) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                onUninstall()
                false   // 不真正滑走，列表刷新后该项自然消失
            } else true
        }
    )
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer),
                contentAlignment = Alignment.CenterEnd
            ) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "卸载",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
    ) {
        ContentCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(pkg.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    pkg.version,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
