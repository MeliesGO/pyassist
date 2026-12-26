package com.pyassist.ui.packages

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.PackageRepository
import com.pyassist.data.db.PackageEntity
import com.pyassist.engine.ExecutionBus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** 运行时安装的包（来自 pip_manager.list_runtime 扫描 pylibs 的 dist-info）。 */
@Serializable
data class RuntimePackage(val name: String, val version: String = "")

/** pip 包管理页 ViewModel：预装清单入库展示 + 运行时安装/卸载（经 ExecutionBus 走 :py 进程）。 */
@HiltViewModel
class PackageViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val ctx: android.content.Context,
    private val packageRepository: PackageRepository,
    private val executionBus: ExecutionBus
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }

    private val prefs = ctx.getSharedPreferences("pyassist_prefs", android.content.Context.MODE_PRIVATE)

    /** pip 镜像源地址（空=PyPI 官方；如 https://pypi.tuna.tsinghua.edu.cn/simple）。 */
    val mirrorUrl = MutableStateFlow(prefs.getString(KEY_PIP_MIRROR, "") ?: "")

    /** 保存镜像源：prefs + 同步写 filesDir/pip_index_url.txt（:py 进程 pip_manager 统一读取，AI/语音安装同享）。 */
    fun setMirror(url: String) {
        val v = url.trim()
        mirrorUrl.value = v
        prefs.edit().putString(KEY_PIP_MIRROR, v).apply()
        try {
            java.io.File(ctx.filesDir, "pip_index_url.txt").writeText(v)
        } catch (_: Throwable) {
        }
    }

    /** packages 表全量（预装区取 source=PRESET；运行时记录用于留存安装历史）。 */
    val packages: StateFlow<List<PackageEntity>> = packageRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 运行时包列表，权威来源是文件系统扫描（list_runtime），不是 Room。 */
    val runtimePackages = MutableStateFlow<List<RuntimePackage>>(emptyList())

    /** 输入框内容（支持 `包名` / `包名==版本`）。 */
    val input = MutableStateFlow("")

    /** 安装进行中（按钮禁用 + 进度条）。 */
    val installing = MutableStateFlow(false)

    /** 一次性提示消息（Snackbar 展示后由界面调 clearMessage）。 */
    val message = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch { packageRepository.syncPreset() }
        refreshList()
        setMirror(mirrorUrl.value)  // 配置文件与 prefs 对齐（防文件丢失场景）
    }

    /** 发起 pip 安装；结果经 PIP_RESULT 返回，成功后刷新列表并落 Room 记录。 */
    fun install() {
        val spec = input.value.trim()
        if (spec.isEmpty() || installing.value) return
        viewModelScope.launch {
            installing.value = true
            message.value = null
            val result = executionBus.installPackage(spec)
            installing.value = false
            if (result.listJson.isNotEmpty()) {
                runtimePackages.value = parseList(result.listJson)
            } else {
                refreshList()
            }
            if (result.ok) {
                val reqName = spec.substringBefore("==").trim()
                val matched = runtimePackages.value.firstOrNull { normalize(it.name) == normalize(reqName) }
                packageRepository.recordRuntimeInstall(
                    matched?.name ?: reqName,
                    matched?.version.orEmpty()
                )
                input.value = ""
                message.value = "安装成功：${matched?.let { "${it.name} ${it.version}" } ?: reqName}"
            } else {
                message.value = "安装失败：${result.message}"
            }
        }
    }

    /** 左滑卸载：删 pylibs 下对应目录 + 删 Room 记录，再刷新列表。 */
    fun uninstall(pkg: RuntimePackage) {
        viewModelScope.launch {
            packageRepository.uninstallFiles(pkg.name)
            packageRepository.deleteRecord(pkg.name)
            refreshList()
            message.value = "已卸载 ${pkg.name}"
        }
    }

    fun clearMessage() {
        message.value = null
    }

    private fun refreshList() {
        viewModelScope.launch {
            runtimePackages.value = parseList(executionBus.listRuntimePackages())
        }
    }

    private fun parseList(listJson: String): List<RuntimePackage> =
        try {
            json.decodeFromString<List<RuntimePackage>>(listJson).sortedBy { it.name.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }

    /** PEP 503 风格归一化：大小写与 -/_/. 视为同一包名。 */
    private fun normalize(name: String): String =
        name.lowercase().replace(Regex("[-_.]+"), "-")

    private companion object {
        const val KEY_PIP_MIRROR = "pip_index_url"
    }
}
