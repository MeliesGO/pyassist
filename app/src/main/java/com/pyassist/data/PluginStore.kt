package com.pyassist.data

import android.content.Context
import android.util.Log
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.ScriptEntity
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerEntity
import com.pyassist.webide.McpClientStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 插件安装/登记/生命周期编排（P0 存储层）：目录 `<ws>/plugins/<id>/` + 登记表 `.registry.json`
 * （六面来源句柄，卸载反查）+ 升级快照 `.trash/<id>@<ts>/`。校验/打包纯逻辑在 [PluginCore]。
 * 六面登记复用既有接口（services/MCP/WebApp/触发器/脚本/人格），不重写各面。
 * ⚠️ 文档外决策（P0）：WebApp 面安装时把插件 `webapp/` 整目录拷贝为 `<ws>/webapps/<pluginId>/`
 * （容器目录=插件内 webapp/ 的原意是不拷贝；但 WebAppStore.scan 只认 webapps/ 根，扩展扫描面超出
 * P0 范围）——升级=整面重拷，与「插件内定义为准」一致；卸载删除拷贝件。
 */
@Singleton
class PluginStore @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scriptDao: ScriptDao,
    private val triggerDao: TriggerDao,
    private val services: ServicesManager,
    private val docker: DockerRuntime
) {

    /** 插件根目录（`<ws>/plugins/`）。 */
    val pluginsDir: File
        get() = File(WorkspaceManager.rootOf(ctx), "plugins").apply { mkdirs() }

    private val registryFile get() = File(pluginsDir, ".registry.json")
    private val trashDir get() = File(pluginsDir, ".trash")

    /** 安装/生命周期结果（ok=false 时 message 为中文错误）。 */
    data class Result(val ok: Boolean, val message: String = "") {
        companion object {
            fun ok(msg: String = "") = Result(true, msg)
            fun err(msg: String) = Result(false, msg)
        }
    }

    /** 列表行投影。 */
    data class PluginInfo(
        val id: String,
        val manifest: PluginCore.PluginManifest?,
        val manifestError: String?,
        val record: PluginCore.PluginRecord?
    ) {
        val enabled: Boolean get() = record?.enabled ?: true
        val version: String get() = record?.version ?: manifest?.version ?: ""
    }

    // ─── 登记表 ───

    private fun loadRegistry(): Map<String, PluginCore.PluginRecord> =
        runCatching { PluginCore.parseRegistry(registryFile.readText()) }.getOrDefault(emptyMap())

    private fun saveRegistry(records: Map<String, PluginCore.PluginRecord>) {
        registryFile.parentFile?.mkdirs()
        registryFile.writeText(PluginCore.registryToJson(records))
    }

    // ─── 查询 ───

    /** 插件列表（磁盘目录 ∪ 登记表；manifest 损坏也出列表带错误文案）。 */
    suspend fun list(): List<PluginInfo> = withContext(Dispatchers.IO) {
        val reg = loadRegistry()
        val dirs = pluginsDir.listFiles { f -> f.isDirectory && f.name != ".trash" }
            ?.map { it.name }?.toSet() ?: emptySet()
        val ids = (dirs + reg.keys).toSortedSet()
        ids.map { id ->
            val dir = File(pluginsDir, id)
            val mf = File(dir, "manifest.json")
            val manifest: PluginCore.PluginManifest?
            val manifestError: String?
            if (mf.isFile) {
                val text = runCatching { mf.readText() }.getOrNull()
                val parsed = text?.let {
                    runCatching { PluginCore.parseManifest(it) }.getOrNull()
                }
                if (parsed != null) {
                    manifest = parsed
                    manifestError = null
                } else {
                    manifest = null
                    manifestError = text?.let { PluginCore.validateManifest(it) } ?: "manifest.json 不可读"
                }
            } else {
                manifest = null
                manifestError = if (dir.isDirectory) "缺少 manifest.json" else "目录缺失（仅剩登记）"
            }
            PluginInfo(id = id, manifest = manifest, manifestError = manifestError, record = reg[id])
        }
    }

    /** 读当前 manifest；缺失/损坏返回 null。 */
    fun readManifest(id: String): PluginCore.PluginManifest? {
        val f = File(File(pluginsDir, id), "manifest.json")
        if (!f.isFile) return null
        return runCatching { PluginCore.parseManifest(f.readText()) }.getOrNull()
    }

    // ─── 安装 / 升级 ───

    /**
     * 从已展开的源目录安装（导入 .pypack 先 [PluginCore.unpack] 到临时目录再走这里）。
     * 同 id 已存在 = 升级：先快照到 `.trash/<id>@<ts>/`，再整面替换+重登记。
     * @param grantPerms 用户在权限确认弹窗勾选的权限（空=拒绝安装；调用方负责弹窗）
     */
    suspend fun install(srcDir: File, grantPerms: Set<String>): Result = withContext(Dispatchers.IO) {
        PluginCore.validateDir(srcDir)?.let { return@withContext Result.err(it) }
        val m = PluginCore.parseManifest(srcDir.resolve("manifest.json").readText())
        val declared = m.permWires()
        if (!declared.all { it in grantPerms }) {
            val missing = declared - grantPerms
            return@withContext Result.err("权限未获用户确认：${missing.joinToString()}——安装已取消")
        }
        val dest = File(pluginsDir, m.id)
        val isUpgrade = dest.isDirectory
        if (isUpgrade) {
            snapshot(m.id)
            // 升级前反登记旧面，避免残留
            unregisterFaces(m.id)
        }
        runCatching {
            dest.deleteRecursively()
            srcDir.copyRecursively(dest, overwrite = true)
        }.getOrElse {
            return@withContext Result.err("落盘失败：${it.message}")
        }
        // dataDir 保证存在（manifest 声明了就建）
        m.dataDir?.let { File(dest, it).mkdirs() }

        val faces = registerFaces(dest, m)
        val reg = loadRegistry().toMutableMap()
        reg[m.id] = PluginCore.PluginRecord(
            id = m.id,
            version = m.version,
            enabled = true,
            installedAt = System.currentTimeMillis(),
            faces = faces
        )
        saveRegistry(reg)
        Result.ok(if (isUpgrade) "已升级 ${m.id} → ${m.version}" else "已安装 ${m.id} ${m.version}")
    }

    /** 升级前把当前插件目录整份快照到 `.trash/<id>@<ts>/`。 */
    private fun snapshot(id: String) {
        val src = File(pluginsDir, id)
        if (!src.isDirectory) return
        val ts = System.currentTimeMillis()
        val dest = File(trashDir, "$id@$ts")
        runCatching {
            dest.parentFile?.mkdirs()
            src.copyRecursively(dest, overwrite = true)
        }.onFailure { Log.w(TAG, "升级快照失败 id=$id：${it.message}") }
    }

    // ─── 六面登记 / 反登记 ───

    /**
     * 注册六面，返回来源句柄（写进登记表，卸载反查）。
     * 任何一面失败不回滚已登记面（返回句柄照记；调用方可据此卸载重来）——v1 简单优先。
     */
    private suspend fun registerFaces(dir: File, m: PluginCore.PluginManifest): PluginCore.FaceRefs {
        val servicesOut = mutableListOf<String>()
        val mcpOut = mutableListOf<String>()
        val triggersOut = mutableListOf<Long>()
        val scriptsOut = mutableListOf<Long>()
        var webappOut: String? = null
        var personaOut: Long? = null

        // 脚本先登记（触发器要引用 scriptId）
        val scriptIdByRel = mutableMapOf<String, Long>()
        for (rel in m.scripts) {
            val f = File(dir, rel)
            if (!f.isFile) continue
            val name = PluginCore.qualifiedName(m.id, f.nameWithoutExtension)
            val lang = if (rel.endsWith(".js")) "javascript" else "python"
            val uuid = WorkspaceManager.parseUuidHeader(f.readText().lineSequence().take(3).toList(), lang) ?: ""
            val id = scriptDao.insert(
                ScriptEntity(
                    name = name,
                    description = "插件 ${m.id} 自带脚本",
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                    folder = m.id,
                    uuid = uuid.ifBlank { java.util.UUID.randomUUID().toString() },
                    language = lang,
                    customPath = f.absolutePath
                )
            )
            scriptsOut += id
            scriptIdByRel[rel] = id
        }

        for (ref in m.services) {
            val f = File(dir, ref.file)
            if (!f.isFile) continue
            val body = runCatching { f.readText() }.getOrNull() ?: continue
            when (ref.kind) {
                PluginCore.ServiceRef.KIND_UPY -> runCatching {
                    val def = ServiceSupervisorCore.parseDef(body)
                    val finalDef = def.copy(name = PluginCore.serviceKeyName(m.id, def.name))
                    services.saveService(finalDef)
                    servicesOut += finalDef.name
                }.onFailure { Log.w(TAG, "upy 服务登记失败 ${ref.file}：${it.message}") }
                PluginCore.ServiceRef.KIND_DOCKER -> runCatching {
                    val def = DockerImageCore.parseDockerDef(body)
                    val finalDef = def.copy(name = PluginCore.serviceKeyName(m.id, def.name))
                    docker.saveDef(finalDef)
                    servicesOut += finalDef.name
                }.onFailure { Log.w(TAG, "docker 服务登记失败 ${ref.file}：${it.message}") }
            }
        }

        m.mcpFile?.let { rel ->
            val f = File(dir, rel)
            val body = runCatching { f.readText() }.getOrNull() ?: return@let
            runCatching {
                val o = org.json.JSONObject(body)
                val base = o.optString("name")
                val name =
                    if (PluginCore.isOwnedName(m.id, base)) base
                    else PluginCore.qualifiedName(m.id, base.substringAfterLast(PluginCore.NAME_SEP))
                val remote = McpClientStore.McpRemote(
                    name = name,
                    url = o.optString("url"),
                    token = o.optString("token"),
                    enabled = o.optBoolean("enabled", true)
                )
                McpClientStore.add(ctx, remote)
                mcpOut += name
            }.onFailure { Log.w(TAG, "MCP 登记失败 $rel：${it.message}") }
        }

        m.webapp?.let { rel ->
            val src = File(dir, rel)
            if (!src.isDirectory) return@let
            runCatching {
                val dest = File(WorkspaceManager.rootOf(ctx), "webapps/${m.id}")
                dest.deleteRecursively()
                src.copyRecursively(dest, overwrite = true)
                // 补写 uuid（容器稳定身份，WebAppScriptSync 改名跟随先例）
                com.pyassist.webapp.WebAppStore.ensureUuid(dest)
                webappOut = m.id
            }.onFailure { Log.w(TAG, "WebApp 登记失败 $rel：${it.message}") }
        }

        for (rel in m.triggers) {
            val f = File(dir, rel)
            val body = runCatching { f.readText() }.getOrNull() ?: continue
            runCatching {
                val o = org.json.JSONObject(body)
                val scriptRel = o.optString("script").takeIf { it.isNotBlank() }
                val scriptId = scriptRel?.let { scriptIdByRel[it] } ?: 0L
                val entity = TriggerEntity(
                    scriptId = scriptId,
                    type = o.optString("type"),
                    configJson = o.optString("configJson").ifBlank {
                        o.optJSONObject("config")?.toString() ?: ""
                    },
                    enabled = o.optBoolean("enabled", true),
                    conditionsJson = o.optString("conditionsJson", ""),
                    targetType = o.optString("targetType").ifBlank { "SCRIPT" },
                    targetPath = o.optString("targetPath", ""),
                    createdAt = System.currentTimeMillis()
                )
                val id = triggerDao.insert(entity)
                triggersOut += id
            }.onFailure { Log.w(TAG, "触发器登记失败 $rel：${it.message}") }
        }

        m.persona?.let { rel ->
            val f = File(dir, rel)
            val body = runCatching { f.readText() }.getOrNull() ?: return@let
            runCatching {
                val o = org.json.JSONObject(body)
                val p = Persona(
                    id = 0,
                    name = PluginCore.qualifiedName(m.id, o.optString("name")),
                    avatar = o.optString("avatar").ifBlank { "🧩" },
                    tagline = o.optString("tagline"),
                    personality = o.optString("personality"),
                    greeting = o.optString("greeting"),
                    ttsVoice = o.optString("ttsVoice"),
                    builtin = false
                )
                personaOut = PersonaStore.save(ctx, p)
            }.onFailure { Log.w(TAG, "人格登记失败 $rel：${it.message}") }
        }

        return PluginCore.FaceRefs(
            services = servicesOut,
            mcp = mcpOut,
            webapp = webappOut,
            triggers = triggersOut,
            scripts = scriptsOut,
            persona = personaOut
        )
    }

    /** 按登记表反登记六面（升级/卸载共用）。 */
    private suspend fun unregisterFaces(id: String) {
        val rec = loadRegistry()[id] ?: return
        val faces = rec.faces

        // 触发器
        for (tid in faces.triggers) {
            runCatching { triggerDao.deleteById(tid) }
        }
        // 脚本
        for (sid in faces.scripts) {
            runCatching { scriptDao.deleteById(sid) }
        }
        // 服务
        for (name in faces.services) {
            runCatching {
                if (name.contains(PluginCore.NAME_SEP) && File(WorkspaceManager.rootOf(ctx), "services/docker/${name}.json").isFile) {
                    docker.remove(name, deleteRootfs = false)
                } else {
                    services.remove(name)
                }
            }
        }
        // MCP
        for (name in faces.mcp) {
            runCatching { McpClientStore.remove(ctx, name) }
        }
        // WebApp 拷贝件
        faces.webapp?.let { appId ->
            runCatching {
                com.pyassist.webapp.WebAppStore.delete(ctx, appId)
            }
        }
        // 人格
        faces.persona?.let { pid ->
            runCatching { PersonaStore.delete(ctx, pid) }
        }
    }

    // ─── 启停 / 卸载 ───

    /** 启用/停用整插件（停用=停服务+禁触发器，数据保留）。 */
    suspend fun setEnabled(id: String, enabled: Boolean): Result = withContext(Dispatchers.IO) {
        val reg = loadRegistry().toMutableMap()
        val rec = reg[id] ?: return@withContext Result.err("插件未登记：$id")
        val faces = rec.faces
        if (enabled) {
            for (name in faces.services) {
                runCatching {
                    if (File(WorkspaceManager.rootOf(ctx), "services/docker/${name}.json").isFile) docker.start(name)
                    else services.start(name)
                }
            }
            for (tid in faces.triggers) {
                runCatching {
                    triggerDao.getById(tid)?.let { triggerDao.update(it.copy(enabled = true)) }
                }
            }
        } else {
            for (name in faces.services) {
                runCatching {
                    if (File(WorkspaceManager.rootOf(ctx), "services/docker/${name}.json").isFile) docker.stop(name)
                    else services.stop(name)
                }
            }
            for (tid in faces.triggers) {
                runCatching {
                    triggerDao.getById(tid)?.let { triggerDao.update(it.copy(enabled = false)) }
                }
            }
        }
        reg[id] = rec.copy(enabled = enabled)
        saveRegistry(reg)
        Result.ok(if (enabled) "已启用 $id" else "已停用 $id")
    }

    /**
     * 卸载：停面 → 反登记 → 移目录到 `.trash/<id>@<ts>/`。
     * @param keepData true=保留 data/（快照里有）；false=快照也删
     */
    suspend fun uninstall(id: String, keepData: Boolean = true): Result = withContext(Dispatchers.IO) {
        val dest = File(pluginsDir, id)
        if (!dest.isDirectory && loadRegistry()[id] == null) {
            return@withContext Result.err("插件不存在：$id")
        }
        // 先停服务
        val rec = loadRegistry()[id]
        rec?.faces?.services?.forEach { name ->
            runCatching {
                if (File(WorkspaceManager.rootOf(ctx), "services/docker/${name}.json").isFile) docker.stop(name)
                else services.stop(name)
            }
        }
        unregisterFaces(id)
        val reg = loadRegistry().toMutableMap()
        reg.remove(id)
        saveRegistry(reg)
        if (dest.isDirectory) {
            if (keepData) {
                snapshot(id)
            }
            dest.deleteRecursively()
        }
        Result.ok("已卸载 $id" + if (keepData) "（已快照到 .trash）" else "")
    }

    /**
     * 启动对账（幂等）：扫 `plugins/<id>/manifest.json`，对新插件/版本变化的插件重登记；
     * 登记残留（目录已不在）按来源清除。权限清单变化不主动动（下次调用按新清单拦）。
     */
    suspend fun reconcile(): Int = withContext(Dispatchers.IO) {
        var changed = 0
        val reg = loadRegistry().toMutableMap()
        val dirs = pluginsDir.listFiles { f -> f.isDirectory && f.name != ".trash" } ?: emptyArray()
        val seen = mutableSetOf<String>()
        for (dir in dirs) {
            val id = dir.name
            seen += id
            val err = PluginCore.validateDir(dir)
            if (err != null) {
                Log.w(TAG, "reconcile 跳过 $id：$err")
                continue
            }
            val m = PluginCore.parseManifest(File(dir, "manifest.json").readText())
            val rec = reg[id]
            if (rec == null || rec.version != m.version) {
                // 新插件或版本变了：重登记（旧面先反登记）
                if (rec != null) unregisterFaces(id)
                val faces = registerFaces(dir, m)
                reg[id] = PluginCore.PluginRecord(
                    id = id, version = m.version,
                    enabled = rec?.enabled ?: true,
                    installedAt = rec?.installedAt ?: System.currentTimeMillis(),
                    faces = faces
                )
                changed++
            }
        }
        // 目录消失的登记残留
        val gone = reg.keys.filter { it !in seen }
        for (id in gone) {
            unregisterFaces(id)
            reg.remove(id)
            changed++
        }
        saveRegistry(reg)
        changed
    }

    private companion object {
        const val TAG = "PluginStore"
    }
}
