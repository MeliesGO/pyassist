package com.pyassist.data

import android.content.Context
import com.pyassist.data.db.JobDao
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.WorkflowDao
import com.pyassist.engine.JobPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 资源影响查询（UR 层 P2：删除前的反向依赖尽职调查）。
 *
 * 设计纪律（docs/统一资源与能力图方案.md §二.4）：**实时推导、不建边表**——引用关系全部从
 * 既有真相源现查（触发器表 targetType+scriptId / 任务队列 kind+targetKey / 插件登记表 FaceRefs），
 * 零漂移风险，无 reconcile 负担。调用方：脚本/WebApp 删除确认弹窗（ResourceImpactScreen 提示）、
 * agent 的 ur_deps 工具（经 AgentApi.impactOf 桥）、管家巡检。
 */
@Singleton
class ResourceImpact @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val triggerDao: TriggerDao,
    private val jobDao: JobDao,
    private val scriptDao: ScriptDao,
    private val workflowDao: WorkflowDao
) {

    /** 一条反向引用（kind 用于展示分组；label 人读；detail 补充）。 */
    data class Ref(val kind: String, val label: String, val detail: String) {
        fun toJson(): org.json.JSONObject = org.json.JSONObject()
            .put("kind", kind).put("label", label).put("detail", detail)
    }

    /** 脚本的反向引用：触发器（SCRIPT 型）+ 存活队列任务 + 插件登记面。 */
    suspend fun scriptRefs(scriptId: Long): List<Ref> = withContext(Dispatchers.IO) {
        val out = mutableListOf<Ref>()
        val scriptNames = runCatching {
            scriptDao.observeAll().first().associate { it.id to it.name }
        }.getOrDefault(emptyMap())
        runCatching {
            triggerDao.observeAll().first()
                .filter { it.targetType == "SCRIPT" && it.scriptId == scriptId }
                .forEach { t ->
                    out += Ref("trigger", "触发器「${scriptNames[scriptId] ?: t.id}」（${t.type}）",
                        if (t.enabled) "启用中，删除后此自动化失效" else "已停用")
                }
        }
        runCatching {
            (jobDao.getByStatus(JobPolicy.ST_PENDING) + jobDao.getByStatus(JobPolicy.ST_RUNNING))
                .filter { it.kind == "script" && it.targetKey == scriptId.toString() }
                .forEach { j ->
                    out += Ref("queue_job", "队列任务 #${j.id}（${j.displayName.ifBlank { "脚本任务" }}）",
                        "排队/运行中，删除后执行失败")
                }
        }
        out += pluginRefs { r -> r.faces.scripts.contains(scriptId) }
        out
    }

    /** WebApp 容器的反向引用：WEBAPP 型触发器（targetPath 前缀）+ 插件 webapp 面。 */
    suspend fun webappRefs(appId: String): List<Ref> = withContext(Dispatchers.IO) {
        val prefix = "webapps/$appId/"
        val out = mutableListOf<Ref>()
        runCatching {
            triggerDao.observeAll().first()
                .filter { it.targetType == "WEBAPP" && it.targetPath.startsWith(prefix) }
                .forEach { t ->
                    out += Ref("trigger", "容器触发器「${t.id}」（${t.type}）",
                        if (t.enabled) "启用中，删除后此自动化失效" else "已停用")
                }
        }
        out += pluginRefs { r -> r.faces.webapp == appId }
        out
    }

    /** 插件登记面反查（registry 可缺/可坏——插件面不是删除的硬阻塞，读失败只忽略）。 */
    private fun pluginRefs(pred: (PluginCore.PluginRecord) -> Boolean): List<Ref> {
        val f = pluginRegistryFile() ?: return emptyList()
        return runCatching {
            PluginCore.parseRegistry(f.readText())
                .filter { (_, r) -> pred(r) }
                .map { (id, r) -> Ref("plugin", "插件「$id」（v${r.version}）", "安装登记引用此资源，删除后插件面残缺") }
        }.getOrDefault(emptyList())
    }

    /** 插件登记表文件（`<ws>/plugins/.registry.json`；工作区根不存在返回 null）。 */
    private fun pluginRegistryFile(): File? = runCatching {
        val f = File(com.pyassist.data.WorkspaceManager.rootOf(ctx), "plugins/.registry.json")
        if (f.isFile) f else null
    }.getOrNull()
}
