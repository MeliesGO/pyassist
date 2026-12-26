package com.pyassist.data

import android.content.Context
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.ScriptEntity
import com.pyassist.data.db.TriggerDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 脚本仓库：正文真相源 = 工作区文件（`<ws>/scripts/<名称>.py|js`，见 WorkspaceManager），
 * Room scripts 表退化为索引（customPath 记绝对路径）；旧格式行（customPath 空）仍读 filesDir/scripts/{id}.py|js。
 */
@Singleton
class ScriptRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scriptDao: ScriptDao,
    private val triggerDao: TriggerDao,
    private val workspace: WorkspaceManager
) {
    private val scriptsDir get() = File(ctx.filesDir, "scripts").apply { mkdirs() }
    private val versionsDir get() = File(ctx.filesDir, "script_versions").apply { mkdirs() }

    /** 旧格式脚本正文目录 filesDir/scripts（仅存遗留 {id}.py|js 正文与未迁面板目录；P2 起面板扫描走 PanelDirs）。 */
    fun scriptsDirPath(): File = scriptsDir

    fun observeAll(): Flow<List<ScriptEntity>> = scriptDao.observeAll()

    suspend fun getById(id: Long): ScriptEntity? = scriptDao.getById(id)

    /** 按全局身份 uuid 精确查（备份还原去重用）。 */
    suspend fun getByUuid(uuid: String): ScriptEntity? = scriptDao.getByUuid(uuid)

    /** 某 WebApp 容器的全部登记行（WebAppScriptSync upsert/级联用）。 */
    suspend fun getByWebapp(webappId: String): List<ScriptEntity> = scriptDao.getByWebapp(webappId)

    /** 同名脚本是否已存在（备份恢复去重用；显示名允许重名，仅作导入去重判断）。 */
    suspend fun existsByName(name: String): Boolean = scriptDao.existsByName(name)

    /** 按脚本名查（面板本地引用兜底用，见 PanelScripts.resolve）。 */
    suspend fun getByName(name: String): ScriptEntity? = scriptDao.getByName(name)

    /** 建脚本（生成全局 uuid，正文写工作区 `<ws>/scripts/<名称>.<ext>`，DB 登记索引行）。 */
    suspend fun create(name: String, content: String = DEFAULT_TEMPLATE, language: String = "python"): Long =
        createWithMeta(name, content, language = language)

    /**
     * 建脚本并尽量保留备份里的全局元数据（Step 34）：
     * uuid 本机无冲突才沿用（冲突/空则新生成）；exposeName 同理，冲突时丢弃暴露设置。
     * language：python（默认）/ javascript——决定正文文件扩展名与实体 language 列。
     * 产物归工作区：先写 `<ws>/scripts/<名称>.<ext>`（身份行 + 重名 -2 递增），再登记索引行（customPath=绝对路径）。
     */
    suspend fun createWithMeta(
        name: String,
        content: String,
        uuid: String = "",
        exposeName: String = "",
        language: String = "python"
    ): Long {
        val finalUuid =
            if (uuid.isNotBlank() && scriptDao.getByUuid(uuid) == null) uuid
            else UUID.randomUUID().toString()
        val finalExpose =
            if (exposeName.isNotBlank() && isExposeNameValid(exposeName) && !scriptDao.existsExposeName(exposeName, 0)) exposeName
            else ""
        val finalLang = if (language == LANG_JS) LANG_JS else LANG_PYTHON
        val now = System.currentTimeMillis()
        // 门面通道落盘（File/SAF 透明）；File 通道记绝对路径，SAF 通道记 /saf/scripts/<名> 伪路径
        val bodyPath = withContext(Dispatchers.IO) {
            workspace.writeFamilyFile(
                "scripts", name, extOf(finalLang),
                WorkspaceManager.ensureUuidHeader(content, finalLang, finalUuid)
            )
        }
        return scriptDao.insert(
            ScriptEntity(
                name = name, createdAt = now, updatedAt = now, uuid = finalUuid, exposeName = finalExpose,
                language = finalLang, customPath = bodyPath
            )
        )
    }

    /** 暴露别名合法性：仅 ASCII 字母/数字/下划线/点/横线（URL 友好，跨端调用方省事）。 */
    fun isExposeNameValid(name: String): Boolean = Regex("^[A-Za-z0-9_.-]+$").matches(name)

    /**
     * 设置脚本对外暴露（exposeName 空串=关闭暴露）。
     * @return OK 成功；INVALID 别名非法；CONFLICT 别名已被其他脚本占用
     */
    suspend fun setExposure(id: Long, exposeName: String): ExposureResult {
        if (exposeName.isBlank()) {
            scriptDao.setExposure(id, "")
            return ExposureResult.OK
        }
        if (!isExposeNameValid(exposeName)) return ExposureResult.INVALID
        if (scriptDao.existsExposeName(exposeName, id)) return ExposureResult.CONFLICT
        scriptDao.setExposure(id, exposeName)
        return ExposureResult.OK
    }

    /** 读文件，不存在返回 ""。SAF 伪路径行经门面通道。 */
    suspend fun readContent(id: Long): String = withContext(Dispatchers.IO) {
        val saf = scriptDao.getById(id)?.customPath?.let { workspace.splitSafPath(it) }
        if (saf != null) {
            return@withContext runCatching { workspace.familyIo().readText(saf.first, saf.second) }.getOrDefault("")
        }
        val f = fileOf(id)
        if (f.exists()) f.readText() else ""
    }

    /** 写文件 + 更新 updatedAt。保存前自动创建版本备份。SAF 伪路径行经门面通道。 */
    suspend fun saveContent(id: Long, content: String) {
        val saf = scriptDao.getById(id)?.customPath?.let { workspace.splitSafPath(it) }
        if (saf != null) {
            withContext(Dispatchers.IO) {
                val io = workspace.familyIo()
                runCatching { saveVersion(id, io.readText(saf.first, saf.second)) }
                io.writeText(saf.first, saf.second, content)
            }
            scriptDao.touch(id, System.currentTimeMillis())
            return
        }
        withContext(Dispatchers.IO) {
            // 保存前先备份当前版本
            val current = fileOf(id)
            if (current.exists()) {
                saveVersion(id, current.readText())
            }
            fileOf(id).writeText(content)
        }
        scriptDao.touch(id, System.currentTimeMillis())
    }

    /** 改名；工作区行同步重命名正文文件并更新 customPath（webapp 登记行正文在容器内，不动；SAF 伪路径经门面）。 */
    suspend fun rename(id: Long, newName: String) {
        val entity = scriptDao.getById(id)
        val now = System.currentTimeMillis()
        var renamedPath: String? = null
        if (entity != null && entity.webappId.isBlank() && entity.customPath.isNotBlank()) {
            val saf = workspace.splitSafPath(entity.customPath)
            renamedPath = withContext(Dispatchers.IO) {
                if (saf != null) {
                    val io = workspace.familyIo()
                    val ext = saf.second.substringAfterLast('.', "py")
                    val target = io.uniqueName(saf.first, newName, ext)
                    if (saf.second.substringBeforeLast('.') == newName) null
                    else if (io.rename(saf.first, saf.second, target)) {
                        WorkspaceManager.SAF_PATH_PREFIX + saf.first + "/" + target
                    } else null
                } else {
                    val old = File(entity.customPath)
                    if (!old.isFile || old.nameWithoutExtension == newName) return@withContext null
                    val dir = old.parentFile ?: return@withContext null
                    val target = WorkspaceManager.uniqueScriptFile(dir, newName, old.extension.ifBlank { extOf(entity.language) })
                    if (old.renameTo(target)) target.absolutePath else null
                }
            }
        }
        if (entity != null && renamedPath != null) {
            scriptDao.update(entity.copy(name = newName, customPath = renamedPath, updatedAt = now))
        } else {
            scriptDao.rename(id, newName, now)
        }
        // Step 45：小组件/磁贴按 id 关联，改名后刷新展示名；Step 46：收藏夹列表同步刷新
        com.pyassist.trigger.manual.ScriptWidgetProvider.refreshAll(ctx)
        com.pyassist.trigger.manual.BaseScriptTileService.requestRefreshAll(ctx)
        com.pyassist.trigger.manual.ScriptListWidgetProvider.notifyDataChanged(ctx)
    }

    /** 把脚本移入文件夹（folder 空串=未分类）。 */
    suspend fun setFolder(id: Long, folder: String) = scriptDao.setFolder(id, folder)

    /** 文件夹重命名（解散=传空串，该夹内脚本回到未分类）。 */
    suspend fun renameFolder(oldFolder: String, newFolder: String) =
        scriptDao.renameFolder(oldFolder, newFolder)

    /** 运行次数 +1（每次执行前调用）。 */
    suspend fun incrementRunCount(id: Long) = scriptDao.incrementRunCount(id)

    /** 收藏开关（Step 46）：收藏夹列表小组件的数据源，变更后刷新小组件列表。 */
    suspend fun setStarred(id: Long, starred: Boolean) {
        scriptDao.setStarred(id, starred)
        com.pyassist.trigger.manual.ScriptListWidgetProvider.notifyDataChanged(ctx)
    }

    /**
     * 从 assets/examples 导入内置示例脚本，同名脚本跳过。
     * @return (新导入数, 已存在跳过数)
     */
    suspend fun importExamples(): Pair<Int, Int> {
        var imported = 0
        var skipped = 0
        for ((fileName, displayName) in EXAMPLES) {
            if (scriptDao.existsByName(displayName)) {
                skipped++
                continue
            }
            val content = withContext(Dispatchers.IO) {
                ctx.assets.open("examples/$fileName").bufferedReader().use { it.readText() }
            }
            create(displayName, content)
            imported++
        }
        return imported to skipped
    }

    /**
     * 删元数据 + 删文件 + 级联删触发器与脚本数据。
     * 注意：残留的闹钟 PendingIntent 到点后 AlarmReceiver 查不到触发器会自然丢弃不续排，无需逐个取消。
     * webapp 登记行（webappId 非空）只摘登记：删 Room 行与附属数据（版本/scriptdata/触发器等），
     * 容器里的正文文件不动（归 WebAppStore 容器生命周期管）；工作区/旧格式脚本连正文文件一并删除。
     */
    suspend fun delete(id: Long) {
        val entity = scriptDao.getById(id)   // 行删前取实体：webapp 判定 + 兜底文件定位
        scriptDao.deleteById(id)
        triggerDao.deleteForScript(id)
        // Step 36：小爱语音入口（prefs + 动态 shortcut）一并注销
        com.pyassist.trigger.manual.VoiceIntentHelper.unregister(ctx, id)
        // Step 45：解除磁贴槽位/小组件上的绑定并刷新展示（避免出现点了哑火的残留入口）
        com.pyassist.trigger.manual.ShortcutBindingStore.unbindScript(ctx, id)
        com.pyassist.trigger.manual.ScriptWidgetProvider.refreshAll(ctx)
        com.pyassist.trigger.manual.BaseScriptTileService.requestRefreshAll(ctx)
        // Step 46：收藏夹列表小组件同步移除
        com.pyassist.trigger.manual.ScriptListWidgetProvider.notifyDataChanged(ctx)
        withContext(Dispatchers.IO) {
            // webapp 登记行的正文在容器内，不删；工作区行删 customPath 文件，旧格式删 scripts/{id}.py|js
            if (entity != null && entity.webappId.isBlank()) {
                val saf = workspace.splitSafPath(entity.customPath)
                if (saf != null) workspace.familyIo().delete(saf.first, saf.second)
                else resolveBody(scriptsDir, entity.id, entity.customPath).delete()
            }
            // pyext.dstore 的脚本专属数据一并清理
            File(ctx.filesDir, "scriptdata/$id.json").delete()
            // 清理版本历史
            versionDirOf(id).deleteRecursively()
        }
    }

    /** 脚本正文文件，供引擎使用。磁盘推断扩展名：{id}.js 存在即 JS（ExecutionBus 按后缀分流），否则 .py。
     *  创建路径不用本函数（创建时文件尚不存在），用 extOf(language)。
     *  登记行（webappId/customPath 非空）直返容器内正文——正文不复制，单源防双写不同步。 */
    fun fileOf(entity: ScriptEntity): File = resolveBody(scriptsDir, entity.id, entity.customPath)

    /** 按 id 解析正文文件（实体缺失时回落磁盘推断——删除收尾/孤儿文件场景仍可用）。 */
    suspend fun fileOf(id: Long): File =
        resolveBody(scriptsDir, id, scriptDao.getById(id)?.customPath.orEmpty())

    // ─── 版本管理 ───

    /** 脚本版本目录。 */
    private fun versionDirOf(id: Long): File = File(versionsDir, "$id").apply { mkdirs() }

    /** 保存一个版本快照（扩展名跟随脚本语言）。最多保留 MAX_VERSIONS 个。 */
    private suspend fun saveVersion(id: Long, content: String) {
        val dir = versionDirOf(id)
        val timestamp = System.currentTimeMillis()
        val versionFile = File(dir, "$timestamp.${fileOf(id).extension.ifBlank { "py" }}")
        versionFile.writeText(content)

        // 清理旧版本，保留最新 MAX_VERSIONS 个
        val versions = dir.listFiles()?.sortedByDescending { it.name } ?: return
        if (versions.size > MAX_VERSIONS) {
            versions.drop(MAX_VERSIONS).forEach { it.delete() }
        }
    }

    /** 获取脚本的版本列表（最新在前）。 */
    suspend fun getVersions(id: Long): List<ScriptVersion> = withContext(Dispatchers.IO) {
        val dir = versionDirOf(id)
        dir.listFiles()?.sortedByDescending { it.name }?.map { f ->
            val timestamp = f.nameWithoutExtension.toLongOrNull() ?: 0L
            ScriptVersion(
                timestamp = timestamp,
                content = f.readText()
            )
        } ?: emptyList()
    }

    /** 恢复到指定版本（按时间戳前缀找文件，扩展名跟随语言）。 */
    suspend fun revertToVersion(id: Long, timestamp: Long): Boolean = withContext(Dispatchers.IO) {
        val dir = versionDirOf(id)
        val versionFile = dir.listFiles()?.firstOrNull { it.nameWithoutExtension == timestamp.toString() }
        if (versionFile == null || !versionFile.exists()) return@withContext false

        // 保存当前版本（以便再次回滚）
        val current = fileOf(id)
        if (current.exists()) {
            saveVersion(id, current.readText())
        }

        // 恢复
        current.writeText(versionFile.readText())
        scriptDao.touch(id, System.currentTimeMillis())
        true
    }

    /** 清理脚本的所有版本历史。 */
    suspend fun clearVersions(id: Long) = withContext(Dispatchers.IO) {
        versionDirOf(id).deleteRecursively()
    }

    companion object {
        val DEFAULT_TEMPLATE = """
            |from pyassist import notify
            |
            |# 在这里写你的脚本
            |notify(title="PyAssist", text="脚本跑起来了")
            |""".trimMargin()

        /** JS 脚本模板（无头 WebView 引擎；宿主 API 见 engine/JsRunner.kt）。 */
        val DEFAULT_JS_TEMPLATE = """
            |// JS 脚本（WebView V8 引擎，支持 async/await 顶层写法）
            |// 宿主 API：console.log / pyassist.notify(title,text) / pyassist.toast(t)
            |//   pyassist.param(key, 默认值) 取参数 / pyassist.setState(k,v) 写面板状态
            |pyassist.notify("PyAssist", "JS 脚本跑起来了");
            |""".trimMargin()

        /**
         * 正文定位（纯函数，单测直调）：customPath 非空 → 该绝对路径（工作区脚本正文 / webapp 登记行的容器正文）；
         * 否则磁盘推断 scriptsDir/{id}.js（存在即 JS）→ {id}.py（旧格式只读兼容）。
         */
        internal fun resolveBody(scriptsDir: File, id: Long, customPath: String): File {
            if (customPath.isNotBlank()) return File(customPath)
            val js = File(scriptsDir, "$id.js")
            return if (js.isFile) js else File(scriptsDir, "$id.py")
        }

        const val LANG_PYTHON = "python"
        const val LANG_JS = "javascript"

        /** 语言 → 文件扩展名。 */
        fun extOf(language: String): String = if (language == LANG_JS) "js" else "py"

        /** 最多保留的版本数。 */
        private const val MAX_VERSIONS = 20

        /** 内置示例：assets/examples 文件名 → 列表显示中文名。 */
        val EXAMPLES = listOf(
            "weather_morning.py" to "每日天气播报",
            "clip_collector.py" to "剪贴板收集器",
            "charge_backup.py" to "充电自动备份",
            "pickup_code.py" to "取件码提取",
            "screen_save.py" to "屏幕文字速存",
            "band_vitals.py" to "小米手环心率",
            "daily_quote.py" to "每日一句",
            "charge_full_alarm.py" to "充电充满提醒",
            "headset_music.py" to "插耳机自动续播",
            "standup_reminder.py" to "久坐提醒",
            "device_report.py" to "设备状态日报",
            "tts_demo.py" to "TTS 朗读示例",
            "voice_demo.py" to "语音发声示例",
            "wechat_voice.py" to "微信语音播报",
            "popup_demo.py" to "全局弹窗示例",
            "delay_reminder.py" to "延时提醒",
            "money_log.py" to "极简记账",
            "cores3_dock.py" to "CoreS3 桌面搭子",
            "notify_forward_pc.py" to "通知转发到电脑",
            "batch_checkpoint.py" to "长任务断点续跑示例"
        )
    }
}

/** 脚本版本快照。 */
data class ScriptVersion(
    val timestamp: Long,
    val content: String
)

/** 对外暴露设置结果（ScriptRepository.setExposure）。 */
enum class ExposureResult { OK, INVALID, CONFLICT }
