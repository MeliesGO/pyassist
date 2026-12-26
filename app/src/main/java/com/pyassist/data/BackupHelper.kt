package com.pyassist.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 备份导出结果：成功（带文件路径）/未授权所有文件访问/失败。 */
sealed class ExportResult {
    data class Success(val path: String) : ExportResult()
    data object NoPermission : ExportResult()
    data class Error(val msg: String) : ExportResult()
}

/** meta.json 中单个脚本的元数据（file = 该脚本正文在 zip 内的条目路径）。 */
@Serializable
internal data class ScriptMeta(
    val id: Long,
    val name: String,
    val description: String = "",
    val folder: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val runCount: Int = 0,
    val uuid: String = "",           // Step 34：全局身份，还原时无冲突则保留（跨设备稳定寻址）
    val exposeName: String = "",     // Step 34：对外暴露别名，冲突时丢弃
    val language: String = "python", // v16：python/javascript（旧备份无此字段，默认 python）
    val file: String
)

/** 待导入脚本（meta.json 或条目文件名推导而来）。 */
private data class ImportItem(
    val name: String,
    val bytes: ByteArray,
    val folder: String,
    val uuid: String,
    val exposeName: String,
    val language: String
)

/**
 * 脚本备份助手：全部脚本（正文 + 文件夹归属等元数据）打成 zip 导出到 /sdcard/Documents；
 * 或从 zip 恢复（按脚本名去重，同名跳过）。触发器/日志/包数据不纳入备份。
 * 纯 Kotlin 侧文件操作，与 Chaquopy 无关，无调用方向约束。
 */
@Singleton
class BackupHelper @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: ScriptRepository
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /**
     * 导出全部脚本到 /sdcard/Documents/pyassist_backup_<yyyyMMdd_HHmmss>.zip。
     * zip 结构：scripts/{name}_{id}.py（每脚本一个条目）+ meta.json（元数据数组）。
     */
    suspend fun exportBackup(): ExportResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            return ExportResult.NoPermission
        }
        return withContext(Dispatchers.IO) {
            try {
                val scripts = repository.observeAll().first()
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                dir.mkdirs()
                val outFile = File(dir, "pyassist_backup_$ts.zip")
                val metas = mutableListOf<ScriptMeta>()
                ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zos ->
                    for (script in scripts) {
                        // 扩展名跟语言走（.py/.js），v16 起备份收 JS 脚本
                        val ext = ScriptRepository.extOf(script.language)
                        val entryPath = "scripts/${sanitizeFileName(script.name)}_${script.id}.$ext"
                        zos.putNextEntry(ZipEntry(entryPath))
                        zos.write(repository.readContent(script.id).toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                        metas.add(
                            ScriptMeta(
                                id = script.id,
                                name = script.name,
                                description = script.description,
                                folder = script.folder,
                                createdAt = script.createdAt,
                                updatedAt = script.updatedAt,
                                runCount = script.runCount,
                                uuid = script.uuid,
                                exposeName = script.exposeName,
                                language = script.language,
                                file = entryPath
                            )
                        )
                    }
                    zos.putNextEntry(ZipEntry(META_ENTRY))
                    zos.write(json.encodeToString(metas).toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                ExportResult.Success(outFile.absolutePath)
            } catch (e: Exception) {
                ExportResult.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * 从备份 zip 恢复脚本：按 meta.json 逐个导入。
     * 去重顺序：uuid 命中（同一全局身份，Step 34）→ 同名，均跳过。
     * @return (新导入数, 已存在跳过数)
     */
    suspend fun importBackup(uri: Uri): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val entries = mutableMapOf<String, ByteArray>()
        ctx.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "无法读取所选文件" }
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) entries[entry.name] = zis.readBytes()
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        val metaBytes = entries[META_ENTRY]
        // meta.json 缺失时退化为从条目文件名推导（无 uuid/暴露信息，按全新脚本导入）
        val items: List<ImportItem> = if (metaBytes != null) {
            val metas = json.decodeFromString<List<ScriptMeta>>(metaBytes.decodeToString())
            metas.mapNotNull { meta ->
                entries[meta.file]?.let {
                    ImportItem(meta.name, it, meta.folder, meta.uuid, meta.exposeName, meta.language)
                }
            }
        } else {
            // 无 meta 退化路径：.py/.js 都收，语言按扩展名推导
            entries.filterKeys { it.startsWith("scripts/") && (it.endsWith(".py") || it.endsWith(".js")) }
                .map { (path, bytes) ->
                    val lang = if (path.endsWith(".js")) ScriptRepository.LANG_JS else ScriptRepository.LANG_PYTHON
                    ImportItem(path.removePrefix("scripts/").removeSuffix(".py").removeSuffix(".js"), bytes, "", "", "", lang)
                }
        }
        var imported = 0
        var skipped = 0
        for (item in items) {
            if ((item.uuid.isNotBlank() && repository.getByUuid(item.uuid) != null) ||
                repository.existsByName(item.name)
            ) {
                skipped++
                continue
            }
            val id = repository.createWithMeta(item.name, item.bytes.decodeToString(), item.uuid, item.exposeName, item.language)
            if (item.folder.isNotBlank()) repository.setFolder(id, item.folder)
            imported++
        }
        imported to skipped
    }

    /** zip 条目名安全化：替换文件系统保留字符。 */
    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_")

    companion object {
        private const val META_ENTRY = "meta.json"
    }
}
