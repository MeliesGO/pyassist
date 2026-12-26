package com.pyassist.data

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import com.pyassist.data.db.AppDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 备份用途（决定文件名与内容范围）。 */
enum class BackupPurpose {
    /** 手动全量：pyassist_full_<ts>.pabackup */
    MANUAL,

    /** 自动周期：pyassist_auto_<ts>.pabackup（轮转保留最近 5 份） */
    AUTO,

    /** 恢复前快照：pyassist_prerestore_<ts>.pabackup */
    PRERESTORE,

    /** 向量库重建前轻量快照（仅 zvec_vdb/zvec_vdb_sem + db）：pyassist_prevdbrebuild_<ts>.pabackup */
    PRE_VDB_REBUILD
}

/** 恢复预检结论（UI 确认弹窗的数据源）。 */
class RestorePlan(
    val stagingZip: File,
    val preflight: BackupPreflight
)

/**
 * 全量备份 Android 粘合层：Room 检查点/schema 版本/版本号/设备型号采集、SAF 与 Documents 落地、
 * 恢复执行（先自动做 prerestore 快照 → 关 Room → 落盘 → 由调用方杀进程重启）。
 * 纯逻辑全部在 [FullBackupCore]（JVM 可测）；本类只做 IO 粘合，与 Chaquopy 无关。
 */
@Singleton
class FullBackupHelper @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val workspaceManager: WorkspaceManager
) {
    private val stagingDir get() = File(ctx.cacheDir, "backup_staging").apply { mkdirs() }

    /**
     * 创建备份到 /sdcard/Documents（文件名按用途）。成功同时触发自动备份轮转（仅 AUTO 用途）。
     * 需要「所有文件访问」权限，未授权返回 [ExportResult.NoPermission]。
     */
    suspend fun createBackup(
        purpose: BackupPurpose,
        includeWorkspace: Boolean = true,
        password: String = ""
    ): ExportResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            return ExportResult.NoPermission
        }
        val dir = backupsDir()
        dir.mkdirs()
        val ts = FullBackupCore.timestamp()
        val name = when (purpose) {
            BackupPurpose.MANUAL -> FullBackupCore.fullName(ts)
            BackupPurpose.AUTO -> FullBackupCore.autoName(ts)
            BackupPurpose.PRERESTORE -> FullBackupCore.prerestoreName(ts)
            BackupPurpose.PRE_VDB_REBUILD -> FullBackupCore.preVdbRebuildName(ts)
        }
        val result = buildToFile(purpose, includeWorkspace, password, File(dir, name))
        if (result is ExportResult.Success && purpose == BackupPurpose.AUTO) rotateAutoBackups()
        return result
    }

    /** 创建备份到 SAF 用户自选位置（CreateDocument 返回的 uri，无需存储权限）。 */
    suspend fun createBackupToUri(
        uri: Uri,
        purpose: BackupPurpose = BackupPurpose.MANUAL,
        includeWorkspace: Boolean = true,
        password: String = ""
    ): ExportResult = withContext(Dispatchers.IO) {
        val staging = File(stagingDir, "build_tmp.zip")
        try {
            val meta = buildStaging(purpose, includeWorkspace, staging)
            val bytes = staging.readBytes()
            val out = if (password.isNotBlank()) FullBackupCore.encrypt(bytes, password) else bytes
            ctx.contentResolver.openOutputStream(uri, "wt")?.use { os -> os.write(out) }
                ?: return@withContext ExportResult.Error("无法写入所选位置")
            ExportResult.Success("已备份 ${meta.files.size} 个文件到所选位置")
        } catch (e: Exception) {
            ExportResult.Error(e.message ?: e.javaClass.simpleName)
        } finally {
            staging.delete()
        }
    }

    /** 构建到指定文件（内部共用：staging → 可选加密 → 改名落盘）。 */
    private suspend fun buildToFile(
        purpose: BackupPurpose,
        includeWorkspace: Boolean,
        password: String,
        target: File
    ): ExportResult = withContext(Dispatchers.IO) {
        val staging = File(stagingDir, "build_tmp.zip")
        try {
            buildStaging(purpose, includeWorkspace, staging)
            val bytes = staging.readBytes()
            val out = if (password.isNotBlank()) FullBackupCore.encrypt(bytes, password) else bytes
            target.writeBytes(out)
            ExportResult.Success(target.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "备份失败", e)
            ExportResult.Error(e.message ?: e.javaClass.simpleName)
        } finally {
            staging.delete()
        }
    }

    /** 构建 zip 到 staging 文件：先 WAL 检查点（运行中可做，不停库），再按白名单打包。 */
    private fun buildStaging(purpose: BackupPurpose, includeWorkspace: Boolean, staging: File): FullBackupMeta {
        staging.delete()
        val versionCode = runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
        }.getOrDefault(0)
        val versionName = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        }.getOrDefault("")
        return FullBackupCore.buildZip(
            filesDir = ctx.filesDir,
            dbFile = ctx.getDatabasePath(DB_NAME),
            prefsDir = prefsDir(),
            outZip = staging,
            includeWorkspace = includeWorkspace,
            schemaVersion = currentSchemaVersion(),
            versionCode = versionCode,
            versionName = versionName,
            deviceModel = Build.MODEL ?: "unknown",
            onlyCategories = if (purpose == BackupPurpose.PRE_VDB_REBUILD) VDB_SNAPSHOT_CATEGORIES else null,
            workspaceRoot = workspaceManager.root(),
            beforeDbCopy = { checkpointWal() }
        )
    }

    /** 当前 Room 库 schema 版本（PRAGMA user_version，即数据库文件的真实版本）。 */
    private fun currentSchemaVersion(): Int = try {
        db.openHelper.readableDatabase.query("PRAGMA user_version").use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    } catch (e: Exception) {
        Log.w(TAG, "读取 schema 版本失败", e)
        0
    }

    /** WAL 检查点截断（尽力而为：:py 进程持读时可能截不断，残留 -wal 会一并入包，SQLite 可自愈）。 */
    private fun checkpointWal() {
        runCatching {
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { }
        }.onFailure { Log.w(TAG, "WAL 检查点失败（继续备份，残留 -wal 一并入包）: $it") }
    }

    // ─── 恢复 ───

    /**
     * 恢复第 1 步：把选定文件读进 staging 并识别种类。
     * 返回 (种类, staging 文件)；ENCRYPTED 由 UI 弹密码框后走 [decryptStaged]。
     */
    suspend fun stageAndDetect(uri: Uri): Pair<BackupKind, File?> = withContext(Dispatchers.IO) {
        val staging = File(stagingDir, "restore_tmp.pabackup")
        staging.delete()
        try {
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                BufferedOutputStream(FileOutputStream(staging)).use { ins.copyTo(it) }
            } ?: return@withContext BackupKind.UNKNOWN to null
            FullBackupCore.detectKind(staging) to staging
        } catch (e: Exception) {
            staging.delete()
            Log.w(TAG, "读取所选备份失败", e)
            BackupKind.UNKNOWN to null
        }
    }

    /** 本地文件（备份列表点击）直接识别，不复制。 */
    fun detectLocal(file: File): BackupKind = FullBackupCore.detectKind(file)

    /**
     * 解密 staging 中的加密备份（原地替换为解密后的 zip）。
     * @throws WrongPasswordException 密码错误
     */
    suspend fun decryptStaged(staging: File, password: String): Unit = withContext(Dispatchers.IO) {
        val plain = FullBackupCore.decrypt(staging.readBytes(), password)
        staging.writeBytes(plain)
    }

    /**
     * 恢复第 2 步：预检（格式/SHA-256/schema 版本）。
     * @throws BackupFormatException 包非法或 schema 版本不一致（文案直接给用户看）
     */
    suspend fun preflight(zipFile: File): BackupPreflight = withContext(Dispatchers.IO) {
        val pf = FullBackupCore.preflight(zipFile)
        FullBackupCore.schemaError(pf.meta, currentSchemaVersion())?.let { throw BackupFormatException(it) }
        pf
    }

    /**
     * 恢复第 3 步：执行。先自动做当前状态的 prerestore 快照（失败则中止恢复，防误恢复无退路），
     * 再关 Room、清类目、解包。成功后 App 必须重启（调用 [killAllAndExit] 或用户手动杀）。
     */
    suspend fun applyRestore(zipFile: File, preflight: BackupPreflight): ExportResult {
        // 先快照：快照失败（含未授权存储）直接中止，不做没有退路的覆盖
        val snap = createBackup(BackupPurpose.PRERESTORE, includeWorkspace = true, password = "")
        if (snap !is ExportResult.Success) {
            return when (snap) {
                ExportResult.NoPermission -> ExportResult.Error("恢复前自动快照需要「所有文件访问」权限，未授权，已中止恢复")
                is ExportResult.Error -> ExportResult.Error("恢复前自动快照失败，已中止恢复：${snap.msg}")
                else -> ExportResult.Error("恢复前自动快照失败，已中止恢复")
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                // 关 Room（Flush WAL + 释放句柄）；进程随后即杀，Hilt 单例不再复用
                db.close()
                FullBackupCore.applyRestore(
                    zipFile, ctx.filesDir, ctx.getDatabasePath(DB_NAME), prefsDir(), preflight,
                    workspaceRoot = workspaceManager.root()
                )
                ExportResult.Success(snap.path)
            } catch (e: Exception) {
                Log.w(TAG, "恢复落盘失败", e)
                ExportResult.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** 恢复成功后收尾：杀 :py 引擎进程（持有 zvec/db 句柄，防写已替换文件），再杀主进程让用户手动重开。 */
    fun killAllAndExit() {
        val myPid = android.os.Process.myPid()
        val am = ctx.getSystemService(ActivityManager::class.java)
        am?.runningAppProcesses
            ?.filter { it.pid != myPid && it.processName.startsWith(ctx.packageName) }
            ?.forEach { runCatching { android.os.Process.killProcess(it.pid) } }
        Runtime.getRuntime().halt(0)
    }

    /** 清理 staging 残留（恢复取消/完成后调用，幂等）。 */
    fun clearStaging() {
        stagingDir.listFiles()?.forEach { it.delete() }
    }

    private fun prefsDir(): File =
        File(ctx.applicationInfo.dataDir, "shared_prefs")

    /** 自动备份轮转：保留最近 5 份 pyassist_auto_*.pabackup，删除更老的。 */
    private fun rotateAutoBackups(keep: Int = AUTO_KEEP) {
        val victims = FullBackupCore.rotationVictims(
            backupsDir().listFiles()?.map { it.name }.orEmpty(), keep
        )
        victims.forEach { File(backupsDir(), it).delete() }
        if (victims.isNotEmpty()) Log.i(TAG, "自动备份轮转删除 ${victims.size} 份：$victims")
    }

    companion object {
        private const val TAG = "FullBackup"
        private const val DB_NAME = "pyassist.db"

        /** 自动备份保留份数（轮转）。 */
        const val AUTO_KEEP = 5

        /** 向量库重建前轻量快照的 files 类目（+ db，prefs 不收；zvec_vdb_sem 类目含 P5 按维度分库与绑定文件）。 */
        private val VDB_SNAPSHOT_CATEGORIES = setOf("zvec_vdb", "zvec_vdb_sem", "state.db")

        /** 备份落地目录（/sdcard/Documents）。 */
        fun backupsDir(): File =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)

        /** 最近备份列表（新→旧）；无权限/目录不存在返回空。 */
        fun listBackups(): List<File> = try {
            backupsDir().listFiles()
                ?.filter { it.isFile && FullBackupCore.isBackupName(it.name) }
                ?.sortedByDescending { it.name }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        /** 最近一份全量备份（HTTP /backup/latest 用）；优先全量/自动/恢复前快照，不含 vdb 轻量快照。 */
        fun latestBackupFile(): File? = listBackups().firstOrNull {
            !it.name.startsWith("pyassist_prevdbrebuild_")
        } ?: listBackups().firstOrNull()
    }
}
