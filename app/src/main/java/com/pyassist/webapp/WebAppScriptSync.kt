package com.pyassist.webapp

import android.content.Context
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.ScriptEntity
import com.pyassist.data.db.TriggerDao
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WebApp 容器脚本登记同步器：扫描容器内 .py/.js，把登记行 upsert 进脚本库（Room scripts 表），
 * 让容器脚本在脚本页可见/可编辑/可运行/可对外暴露。正文留在容器目录不动（登记行 customPath
 * 指过去，不复制——单源，杜绝双写不同步）。
 *
 * 幂等契约：uuid = "webapp:<appId>:<相对路径>" 规范串即稳定唯一身份，重复同步零写入；
 * 容器里已删的文件 → 对应登记行摘除（连带触发器/语音/小组件级联，容器文件已不在无需删）；
 * 用户在脚本页主动删登记行 → 记墓碑（按容器相对路径），文件还在时同步不再复活；
 * 文件消失后墓碑自动过期——重建同路径文件会重新登记。
 *
 * 产物归工作区 P1 起容器同时是工作区产物族：reconcileContainers 承担启动对账——
 * manifest.uuid 缺则补写；uuid 命中旧 appId 但目录已改名 → 跟随（登记行/状态/授权/置顶/触发器
 * targetPath 全部改键，appId 维持=目录名）。
 */
@Singleton
class WebAppScriptSync @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scriptDao: ScriptDao,
    private val triggerDao: TriggerDao,
    private val repository: ScriptRepository
) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 全量同步：逐容器 upsert + 孤儿登记行清扫（容器已删的行摘登记）。脚本列表 ON_RESUME 调。 */
    suspend fun syncAll() {
        val apps = WebAppStore.scan(ctx)
        apps.forEach { syncApp(it.appId, it.name) }
        val live = apps.mapTo(HashSet()) { it.appId }
        scriptDao.getWebappRegistered().forEach { row ->
            if (row.webappId !in live) repository.delete(row.id)
        }
    }

    /**
     * 容器族启动对账（PyAssistApp 紧随 WorkspaceManager.reconcile 调用，幂等）：
     * ① 每个容器 manifest.uuid 缺则补写；② uuid→appId 映射表比对出外部改名 → 跟随
     * （登记行 webappId/uuid/customPath 改键 + 状态/授权/置顶/墓碑/触发器 targetPath 随迁）；
     * ③ 走一遍全量同步。返回补写 uuid 的容器数。
     */
    suspend fun reconcileContainers(): Int {
        val apps = WebAppStore.scan(ctx)
        var patched = 0
        val uuids = mutableMapOf<String, String>()   // uuid → appId（本次扫描实况）
        apps.forEach { info ->
            val before = runCatching { WebAppStore.readManifest(info.dir) }.getOrNull() ?: return@forEach
            val m = if (before.uuid.isBlank()) {
                patched++
                WebAppStore.ensureUuid(info.dir) ?: return@forEach
            } else before
            uuids[m.uuid] = info.appId
        }
        // 改名跟随：映射表里的旧 appId 与实况不同且旧目录已不在 → 同一容器换了目录名
        val known = loadUuidMap()
        val renames = mutableMapOf<String, String>()   // oldId → newId
        uuids.forEach { (uuid, appId) ->
            val old = known[uuid] ?: return@forEach
            if (old == appId || old in renames) return@forEach
            val oldExists = File(WebAppStore.rootDir(ctx), old).isDirectory ||
                File(WebAppStore.legacyRootDir(ctx), old).isDirectory
            if (!oldExists) renames[old] = appId
        }
        renames.forEach { (old, new) -> followRename(old, new) }
        if (uuids.isNotEmpty() || known.isNotEmpty()) saveUuidMap(uuids)
        syncAll()
        return patched
    }

    /** 改名跟随（reconcileContainers 内部）：把按旧 appId 键控的一切改到新 appId。 */
    private suspend fun followRename(oldId: String, newId: String) {
        // scripts 登记行改键（uuid 规范串与 customPath 按新容器目录重算）
        val dir = WebAppStore.appDir(ctx, newId)
        scriptDao.getByWebapp(oldId).forEach { row ->
            val rel = row.uuid.removePrefix("webapp:$oldId:")
            if (rel == row.uuid) return@forEach   // uuid 不是规范串（异常行）不动
            scriptDao.update(
                row.copy(
                    webappId = newId,
                    uuid = uuidOf(newId, rel),
                    customPath = File(dir, rel).absolutePath
                )
            )
        }
        // 触发器 targetPath 前缀改写（webapps/<old>/ → webapps/<new>/）
        triggerDao.getForWebapp("webapps/$oldId/").forEach { t ->
            triggerDao.update(t.copy(targetPath = "webapps/$newId/" + t.targetPath.removePrefix("webapps/$oldId/")))
        }
        // 墓碑键随迁
        val tombs = prefs.getStringSet(keyOf(oldId), null)
        if (tombs != null) {
            prefs.edit().remove(keyOf(oldId)).putStringSet(keyOf(newId), tombs).apply()
        }
        // 状态文件/授权/置顶（WebAppStore 侧）
        WebAppStore.renameContainerRefs(ctx, oldId, newId)
    }

    /** 存量迁入（「迁入 WebApp/工作流/节点」动作的容器族）：旧位置容器搬进 `<ws>/webapps` 后全量重登记。 */
    suspend fun adoptLegacyContainers(): Int {
        val moved = WebAppStore.adoptLegacyContainers(ctx)
        if (moved > 0) syncAll()
        return moved
    }

    /** uuid→appId 映射表（prefs JSON 对象；改名跟随的比对基准）。 */
    private fun loadUuidMap(): Map<String, String> {
        val raw = prefs.getString(KEY_UUID_MAP, null) ?: return emptyMap()
        return runCatching {
            val obj = org.json.JSONObject(raw)
            obj.keys().asSequence().associateWith { obj.getString(it) }
        }.getOrDefault(emptyMap())
    }

    private fun saveUuidMap(map: Map<String, String>) {
        val obj = org.json.JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_UUID_MAP, obj.toString()).apply()
    }

    /** 单容器同步（displayName 空时读 manifest，再回落 appId）。 */
    suspend fun syncApp(appId: String, displayName: String = "") {
        val dir = WebAppStore.appDir(ctx, appId)
        if (!dir.isDirectory) return
        val appName = displayName.ifBlank {
            runCatching { WebAppStore.readManifest(dir).name }.getOrDefault("").ifBlank { appId }
        }
        pruneSuppressed(appId, dir)
        val plan = planRegistrations(
            appId = appId, appName = appName,
            files = scanContainerScripts(dir),
            existing = scriptDao.getByWebapp(appId),
            suppressed = suppressed(appId),
            now = System.currentTimeMillis()
        )
        plan.inserts.forEach { scriptDao.insert(it) }
        plan.updates.forEach { scriptDao.update(it) }
        plan.stale.forEach { repository.delete(it.id) }
    }

    /** 用户在脚本页删除登记行时压墓碑（在删行之前调；非登记行零操作）。 */
    fun suppress(entity: ScriptEntity) {
        if (entity.webappId.isBlank() || entity.customPath.isBlank()) return
        val dir = WebAppStore.appDir(ctx, entity.webappId)
        val rel = runCatching { File(entity.customPath).relativeTo(dir).invariantSeparatorsPath }
            .getOrNull() ?: return
        prefs.edit().putStringSet(keyOf(entity.webappId), suppressed(entity.webappId) + rel).apply()
    }

    /** 容器删除时清掉其全部墓碑（容器没了墓碑无意义；重建同名容器恢复登记语义）。 */
    fun clearSuppressionsFor(appId: String) {
        prefs.edit().remove(keyOf(appId)).apply()
    }

    private fun keyOf(appId: String) = "suppressed:$appId"

    private fun suppressed(appId: String): Set<String> =
        prefs.getStringSet(keyOf(appId), emptySet()) ?: emptySet()

    /** 墓碑过期清理：指向文件已不在的墓碑丢弃（同路径文件重建 → 恢复登记）。 */
    private fun pruneSuppressed(appId: String, dir: File) {
        val cur = suppressed(appId)
        val keep = cur.filterTo(mutableSetOf()) { File(dir, it).isFile }
        if (keep.size != cur.size) prefs.edit().putStringSet(keyOf(appId), keep).apply()
    }

    /** 登记同步计划（纯函数产物，单测直调）。 */
    internal data class RegPlan(
        val inserts: List<ScriptEntity>,
        val updates: List<ScriptEntity>,
        val stale: List<ScriptEntity>
    )

    companion object {
        private const val PREFS = "webapp_script_reg"
        private const val KEY_UUID_MAP = "uuid_to_appid"

        /** 登记行 uuid：webapp:<appId>:<相对路径> 规范串即稳定唯一身份（免哈希，便于调试/对账）。 */
        internal fun uuidOf(appId: String, rel: String): String = "webapp:$appId:$rel"

        /**
         * 扫描容器内全部 .py/.js（相对路径 → 文件；分隔符归一为 /）。
         * 跳过 node_modules 与 . 开头隐藏目录——依赖/缓存目录不是用户脚本。
         */
        internal fun scanContainerScripts(appDir: File): Map<String, File> {
            val out = sortedMapOf<String, File>()
            appDir.walkTopDown()
                .onEnter { d -> d == appDir || (!d.name.startsWith(".") && d.name != "node_modules") }
                .filter { it.isFile && (it.extension == "py" || it.extension == "js") }
                .forEach { out[it.relativeTo(appDir).invariantSeparatorsPath] = it }
            return out
        }

        /**
         * 由容器脚本文件清单 + 既有登记行算同步计划（纯函数，幂等核心）：
         * - 新文件 → 插登记行（name=应用名/相对路径，folder=webapp:<应用名>，脚本页按 folder 分组）
         * - 已登记行结构字段漂移（customPath/language/webappId）→ 纠偏更新；
         *   name/folder 保留用户改动，不随同步覆盖
         * - 既有行对应文件已不在 → stale（调用方摘登记，不删文件——文件已不在）
         * - suppressed（用户在脚本页删过登记）→ 不插入
         */
        internal fun planRegistrations(
            appId: String,
            appName: String,
            files: Map<String, File>,
            existing: List<ScriptEntity>,
            suppressed: Set<String>,
            now: Long
        ): RegPlan {
            val inserts = mutableListOf<ScriptEntity>()
            val updates = mutableListOf<ScriptEntity>()
            val byUuid = existing.associateBy { it.uuid }
            for ((rel, f) in files) {
                if (rel in suppressed) continue
                val lang = if (rel.endsWith(".js")) ScriptRepository.LANG_JS else ScriptRepository.LANG_PYTHON
                val row = byUuid[uuidOf(appId, rel)]
                if (row == null) {
                    inserts += ScriptEntity(
                        name = "$appName/$rel",
                        description = "来自 WebApp 应用「$appName」；正文在容器内（webapps/$appId/$rel），编辑即改容器文件",
                        createdAt = now, updatedAt = now,
                        folder = "webapp:$appName",
                        uuid = uuidOf(appId, rel),
                        language = lang,
                        webappId = appId,
                        customPath = f.absolutePath
                    )
                } else if (row.customPath != f.absolutePath || row.language != lang || row.webappId != appId) {
                    updates += row.copy(customPath = f.absolutePath, language = lang, webappId = appId)
                }
            }
            val liveUuids = files.keys.mapTo(HashSet()) { uuidOf(appId, it) }
            val stale = existing.filter { it.uuid !in liveUuids }
            return RegPlan(inserts, updates, stale)
        }
    }
}
