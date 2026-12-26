package com.pyassist.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** meta.json 中单个备份文件的记录（path = zip 内条目路径，sha256 小写 hex）。 */
@Serializable
data class BackupFileEntry(val path: String, val size: Long, val sha256: String)

/** 全量备份包 meta.json（.pabackup 的清单与校验信息；加密备份整个 zip 被加密，meta 不可裸读）。 */
@Serializable
data class FullBackupMeta(
    val format: String = FullBackupCore.FORMAT,
    val formatVersion: Int = FullBackupCore.FORMAT_VERSION,
    val createdAt: Long,
    val appVersionCode: Int,
    val appVersionName: String,
    val dbSchemaVersion: Int,
    val deviceModel: String,
    val includeWorkspace: Boolean,
    val categories: Map<String, Long> = emptyMap(),
    val files: List<BackupFileEntry> = emptyList()
)

/** 备份文件种类（恢复入口据此分流：加密 → 密码框；旧版脚本 zip → 走 BackupHelper 仅脚本恢复）。 */
enum class BackupKind { ENCRYPTED, FULL, LEGACY_SCRIPTS, UNKNOWN }

/** 恢复前预检结果：meta + 包内实际出现的类目（决定恢复时清空哪些本地目录）。 */
class BackupPreflight(
    val meta: FullBackupMeta,
    /** 出现的类目键："db" / "prefs" / 白名单条目 relPath（如 "scripts"、"webapps"、"workspace"）。 */
    val presentCategories: Set<String>
)

/** 备份包结构/完整性非法（非全量包、条目缺失、SHA-256 不符等）。 */
class BackupFormatException(msg: String) : Exception(msg)

/** 解密失败：密码错误或文件已损坏（GCM 认证不过）。 */
class WrongPasswordException : Exception("密码错误或备份文件已损坏")

/**
 * 全量备份核心纯逻辑（无 Android 依赖，JVM 单测直测）：白名单采集、zip 构建（含每文件 SHA-256
 * 与 meta.json）、恢复前预检（格式/完整性/schema）、恢复落盘、AES-GCM 加解密、自动备份轮转。
 * Android 粘合（Context/权限/Room 检查点/SAF）在 [FullBackupHelper]。
 *
 * .pabackup = zip：meta.json + db/pyassist.db + prefs/ 下全部 xml + files/<白名单相对路径>。
 * 加密形态：文件头 magic "PABK1" + salt(16) + iv(12) + AES-GCM 密文（整个 zip 字节流）。
 */
object FullBackupCore {

    const val FORMAT = "pyassist-full"
    const val FORMAT_VERSION = 1
    const val META_ENTRY = "meta.json"
    const val MAGIC = "PABK1"

    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 100_000

    // encodeDefaults=true：format/formatVersion 等默认值字段也必须落盘，识别与预检要靠它们
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /**
     * filesDir 下的备份白名单（dir=true 递归整目录；不存在的条目静默跳过——全新安装可能还没有）。
     * 排除纪律：chaquopy/pylibs（Python 环境）与 webpkgs（npm 缓存，可重下）永不入列；
     * 任何 *.lock 文件全局排除；产物目录（workspace/outbox/ 与 workspace/artifacts/outbox/）全局排除。
     * 产物归工作区 P1：webapps/nodes/workflows 三族产物实体在 `<工作区根>/<族>`，
     * 采集从当前工作区根优先（旧 filesDir 位置合并兜底），zip 内路径恒为 files/<族>/…（包内结构不变）。
     * P2：workspace 类目本体（config.json/shared/panels 等）同样从当前工作区根采集（旧位置合并兜底）。
     * 白名单条目与备份归属唯一来源 = [StateRegistry.backupWhitelist]（Phase 0 起，禁止在此另写清单）。
     */
    val WHITELIST: List<String> = StateRegistry.backupWhitelist()

    private const val DIR_DB = "db"
    private const val CAT_PREFS = "prefs"
    private const val WORKSPACE = "workspace"

    /** 三族工作区产物：实体在 `<工作区根>/<族>`（旧位置只读兼容），zip 条目路径恒 files/<族>/…。 */
    private val ARTIFACT_FAMILIES = setOf("webapps", "nodes", "workflows")

    // ─── 文件名 ───

    /** 备份文件名时间戳（与旧脚本备份同格式，文件名即排序键）。 */
    fun timestamp(now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))

    fun fullName(ts: String) = "pyassist_full_$ts.pabackup"
    fun autoName(ts: String) = "pyassist_auto_$ts.pabackup"
    fun prerestoreName(ts: String) = "pyassist_prerestore_$ts.pabackup"
    fun preVdbRebuildName(ts: String) = "pyassist_prevdbrebuild_$ts.pabackup"

    private val BACKUP_NAME_RE = Regex("^pyassist_(full|auto|prerestore|prevdbrebuild)_\\d{8}_\\d{6}\\.pabackup$")
    private val AUTO_NAME_RE = Regex("^pyassist_auto_\\d{8}_\\d{6}\\.pabackup$")

    /** 是否本应用全量备份文件名（列表页过滤用）。 */
    fun isBackupName(name: String): Boolean = BACKUP_NAME_RE.matches(name)

    /** 轮转受害者：自动备份按文件名时间戳降序保留最近 keep 份，返回应删除的文件名（纯函数）。 */
    fun rotationVictims(names: List<String>, keep: Int): List<String> =
        names.filter { AUTO_NAME_RE.matches(it) }.sortedDescending().drop(keep.coerceAtLeast(0))

    // ─── 构建 ───

    /**
     * 采集白名单文件 → (源文件, zip 条目路径 "files/<rel>") 列表（按条目路径排序，产物确定性）。
     * onlyCategories 非 null 时只收这些类目（vdbrebuild 轻量快照用：setOf("zvec_vdb","zvec_vdb_sem")）。
     * 三族产物（webapps/nodes/workflows）：当前工作区根优先、旧 filesDir 位置合并兜底（同名顶层条目
     * 工作区根优先，与运行时 appDir 语义一致）；workspace 类目遍历时跳过这三族子目录（防重复入包）。
     */
    fun collectFiles(
        filesDir: File,
        includeWorkspace: Boolean,
        onlyCategories: Set<String>? = null,
        workspaceRoot: File = File(filesDir, "workspace")
    ): List<Pair<File, String>> {
        val out = mutableListOf<Pair<File, String>>()
        for (rel in WHITELIST) {
            if (rel == WORKSPACE && !includeWorkspace) continue
            if (onlyCategories != null && rel !in onlyCategories) continue
            if (rel in ARTIFACT_FAMILIES) {
                val seenTops = HashSet<String>()
                for (src in listOf(File(workspaceRoot, rel), File(filesDir, rel))) {
                    if (!src.isDirectory) continue
                    src.walkTopDown().filter { it.isFile }.forEach { f ->
                        if (f.name.endsWith(".lock")) return@forEach
                        val fr = f.relativeTo(src).invariantSeparatorsPath
                        if (!seenTops.add(fr.substringBefore('/'))) return@forEach
                        out += f to "files/$rel/$fr"
                    }
                }
                continue
            }
            if (rel == WORKSPACE) {
                // workspace 类目本体：当前工作区根优先、旧 filesDir/workspace 合并兜底（顶层去重，当前根优先）。
                // 产物目录（outbox/ 与 artifacts/outbox/）与三族子目录（族类目单独采集）不入本类目。
                val seenTops = HashSet<String>()
                val roots = listOf(workspaceRoot, File(filesDir, WORKSPACE)).distinctBy { it.absolutePath }
                for (src in roots) {
                    if (!src.isDirectory) continue
                    src.walkTopDown().filter { it.isFile }.forEach { f ->
                        if (f.name.endsWith(".lock")) return@forEach
                        val fr = f.relativeTo(src).invariantSeparatorsPath
                        val top = fr.substringBefore('/')
                        if (top == "outbox" || fr.startsWith("artifacts/outbox/") || top in ARTIFACT_FAMILIES) return@forEach
                        if (!seenTops.add(top)) return@forEach
                        out += f to "files/workspace/$fr"
                    }
                }
                continue
            }
            // 语义库类目（P5）：老库 + 按维度分库 zvec_vdb_sem_d* 一起收（zip 内各按目录名归位，
            // 恢复时按 files/<目录名>/ 原样落回 filesDir）
            val srcs = if (rel == "zvec_vdb_sem") {
                filesDir.listFiles()?.filter { it.isDirectory && (it.name == rel || it.name.startsWith("${rel}_d")) }
                    ?: emptyList()
            } else {
                listOf(File(filesDir, rel))
            }
            for (src in srcs) {
                if (!src.exists()) continue
                if (src.isDirectory) {
                    src.walkTopDown().filter { it.isFile }.forEach { f ->
                        if (f.name.endsWith(".lock")) return@forEach
                        val fr = f.relativeTo(filesDir).invariantSeparatorsPath
                        out += f to "files/$fr"
                    }
                } else {
                    out += src to "files/${src.name}"
                }
            }
        }
        return out.sortedBy { it.second }
    }

    /**
     * 构建备份 zip 到 outZip，返回 meta（同时写入 zip 末尾 META_ENTRY）。
     * @param dbFile Room 库文件（databases/pyassist.db）；调用方先经 [beforeDbCopy] 做 WAL 检查点。
     * @param prefsDir shared_prefs 目录（只收 *.xml）。
     * @param onlyCategories 非 null = 轻量快照模式（只含指定 files 类目 + db，prefs 不收）。
     */
    fun buildZip(
        filesDir: File,
        dbFile: File,
        prefsDir: File,
        outZip: File,
        includeWorkspace: Boolean,
        schemaVersion: Int,
        versionCode: Int,
        versionName: String,
        deviceModel: String,
        createdAt: Long = System.currentTimeMillis(),
        onlyCategories: Set<String>? = null,
        workspaceRoot: File = File(filesDir, "workspace"),
        beforeDbCopy: () -> Unit = {}
    ): FullBackupMeta {
        val entries = mutableListOf<BackupFileEntry>()
        val categories = sortedMapOf<String, Long>()
        outZip.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            // db（含残留 -wal：检查点没截断干净时一并带走，SQLite 开库可自行恢复）
            if (dbFile.exists()) {
                beforeDbCopy()
                addFile(zos, dbFile, "db/${dbFile.name}", entries)
                categories[DIR_DB] = dbFile.length()
                val wal = File(dbFile.parentFile, dbFile.name + "-wal")
                if (wal.exists() && wal.length() > 0) {
                    addFile(zos, wal, "db/${dbFile.name}-wal", entries)
                    categories[DIR_DB] = categories.getValue(DIR_DB) + wal.length()
                }
            }
            // prefs（轻量快照模式不收）
            if (onlyCategories == null) {
                prefsDir.listFiles()?.filter { it.isFile && it.extension == "xml" }?.sortedBy { it.name }?.forEach { f ->
                    addFile(zos, f, "prefs/${f.name}", entries)
                    categories[CAT_PREFS] = (categories[CAT_PREFS] ?: 0) + f.length()
                }
            }
            // files 白名单
            for ((src, zipPath) in collectFiles(filesDir, includeWorkspace, onlyCategories, workspaceRoot)) {
                addFile(zos, src, zipPath, entries)
                var top = zipPath.removePrefix("files/").substringBefore('/')
                if (top.startsWith("zvec_vdb_sem_d")) top = "zvec_vdb_sem"  // P5 分库归语义库类目
                categories[top] = (categories[top] ?: 0) + src.length()
            }
            val meta = FullBackupMeta(
                createdAt = createdAt,
                appVersionCode = versionCode,
                appVersionName = versionName,
                dbSchemaVersion = schemaVersion,
                deviceModel = deviceModel,
                includeWorkspace = includeWorkspace,
                categories = categories,
                files = entries
            )
            zos.putNextEntry(ZipEntry(META_ENTRY))
            zos.write(json.encodeToString(meta).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            return meta
        }
    }

    /** 单文件写入 zip 并登记 sha256（边读边算，一次 IO）。 */
    private fun addFile(zos: ZipOutputStream, src: File, entryPath: String, entries: MutableList<BackupFileEntry>) {
        val md = MessageDigest.getInstance("SHA-256")
        var written = 0L
        zos.putNextEntry(ZipEntry(entryPath))
        BufferedInputStream(FileInputStream(src)).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                zos.write(buf, 0, n)
                written += n
            }
        }
        zos.closeEntry()
        // #L9：meta 记流式字节数而非流后 src.length()——备份途中文件被 :py 并发写（panel_state/dataspace），
        // 两者不符会让恢复预检「条目大小不符」把整份备份拒掉
        entries += BackupFileEntry(entryPath, written, md.digest().toHex())
    }

    // ─── 识别与预检 ───

    /** 读文件头识别种类（加密 magic → ENCRYPTED；zip 读 meta.json 判 FULL/LEGACY_SCRIPTS）。 */
    fun detectKind(file: File): BackupKind {
        if (!file.isFile) return BackupKind.UNKNOWN
        try {
            BufferedInputStream(FileInputStream(file)).use { ins ->
                val head = ByteArray(MAGIC.length)
                if (ins.read(head) == MAGIC.length && head.decodeToString() == MAGIC) return BackupKind.ENCRYPTED
            }
            if (!isZipFile(file)) return BackupKind.UNKNOWN
            ZipFile(file).use { zf ->
                val metaEntry = zf.getEntry(META_ENTRY) ?: return BackupKind.UNKNOWN
                val metaBytes = zf.getInputStream(metaEntry).use { it.readBytes() }
                return when (parseMetaOrNull(metaBytes)) {
                    null -> {
                        // meta.json 存在但不是全量格式：旧版脚本备份的 meta 是脚本元数据数组
                        val el = runCatching { Json.parseToJsonElement(metaBytes.decodeToString()) }.getOrNull()
                        if (el is JsonArray) BackupKind.LEGACY_SCRIPTS else BackupKind.UNKNOWN
                    }
                    else -> if (zf.getEntry("db/pyassist.db") != null ||
                        zf.entries().asSequence().any { it.name.startsWith("files/") || it.name.startsWith("prefs/") }
                    ) BackupKind.FULL else BackupKind.UNKNOWN
                }
            }
        } catch (_: Exception) {
            return BackupKind.UNKNOWN
        }
    }

    private fun isZipFile(file: File): Boolean = try {
        BufferedInputStream(FileInputStream(file)).use { ins ->
            val sig = ByteArray(4)
            ins.read(sig) == 4 && sig[0] == 'P'.code.toByte() && sig[1] == 'K'.code.toByte()
        }
    } catch (_: Exception) {
        false
    }

    /** meta.json  tolerant 解析：是全量格式（format 字段命中）返回 meta，否则 null。 */
    private fun parseMetaOrNull(bytes: ByteArray): FullBackupMeta? {
        val el = runCatching { Json.parseToJsonElement(bytes.decodeToString()) }.getOrNull()
        if (el !is JsonObject) return null
        val fmt = (el["format"] as? JsonPrimitive)?.content ?: return null
        if (fmt != FORMAT) return null
        return runCatching { json.decodeFromString<FullBackupMeta>(bytes.decodeToString()) }.getOrNull()
    }

    /**
     * 恢复前预检：解析 meta + 逐文件 SHA-256 校验 + 统计出现的类目。
     * @throws BackupFormatException 非全量包/条目缺失/校验不符
     */
    fun preflight(zipFile: File): BackupPreflight {
        ZipFile(zipFile).use { zf ->
            val metaEntry = zf.getEntry(META_ENTRY)
                ?: throw BackupFormatException("缺少 meta.json，不是全量备份包")
            val meta = parseMetaOrNull(metaEntry.let { zf.getInputStream(it).use { s -> s.readBytes() } })
                ?: throw BackupFormatException("meta.json 不是全量备份格式（旧版仅脚本备份请从脚本页恢复）")
            if (meta.formatVersion > FORMAT_VERSION) {
                throw BackupFormatException("备份格式版本 ${meta.formatVersion} 高于本 App 支持的 $FORMAT_VERSION，请升级 App")
            }
            val present = mutableSetOf<String>()
            for (rec in meta.files) {
                val e = zf.getEntry(rec.path)
                    ?: throw BackupFormatException("备份包缺少条目：${rec.path}")
                if (e.size != rec.size) throw BackupFormatException("条目大小不符：${rec.path}")
                val md = MessageDigest.getInstance("SHA-256")
                zf.getInputStream(e).use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                }
                if (md.digest().toHex() != rec.sha256) {
                    throw BackupFormatException("文件校验失败（SHA-256 不符）：${rec.path}")
                }
                when {
                    rec.path.startsWith("db/") -> present += DIR_DB
                    rec.path.startsWith("prefs/") -> present += CAT_PREFS
                    rec.path.startsWith("files/") -> {
                        // 顶层段即白名单类目（目录收顶层名，顶层文件收文件名，与白名单粒度对齐）；
                        // P5 语义库按维度分库（zvec_vdb_sem_d*）归并到语义库类目
                        var top = rec.path.removePrefix("files/").substringBefore('/')
                        if (top.startsWith("zvec_vdb_sem_d")) top = "zvec_vdb_sem"
                        present += top
                    }
                }
            }
            return BackupPreflight(meta, present)
        }
    }

    /** schema 校验：不一致返回给用户的说明文案，一致返回 null（纯函数）。 */
    fun schemaError(meta: FullBackupMeta, currentSchemaVersion: Int): String? =
        if (meta.dbSchemaVersion != currentSchemaVersion) {
            "数据库结构版本不一致（备份=${meta.dbSchemaVersion}，本机=$currentSchemaVersion）。\n" +
                "跨版本恢复可能损坏数据，已拒绝。请将 App 升到与备份相同版本后再恢复。"
        } else null

    // ─── 恢复落盘 ───

    /**
     * 执行恢复：按预检出现的类目清空本地对应目标（db 三件套 / prefs 的 *.xml / 白名单目录），
     * 再从 zip 流式解包。workspace 类目清空跟随当前工作区根（保留 outbox/ 与 artifacts/ 产物目录，
     * ⚠️ 文档外决策），旧 filesDir/workspace 一并清（同样保留产物目录）。
     * 三族产物（webapps/nodes/workflows）与 workspace 类目条目（config.json/shared/panels 等）
     * 都落到当前工作区根（备份包内相对结构不变，恢复时改道；P0 遗留缺口修复——此前 workspace
     * 条目恒落 filesDir/workspace，自定义根下 config.json/shared 恢复不到位）：
     * 清空三族时同时覆盖旧 filesDir 位置与当前工作区根两处，解包 files/<族>/… → `<工作区根>/<族>/…`。
     * zip-slip 防护：所有落盘路径做 canonical 围栏。
     * 调用方负责：恢复前关 Room 实例，恢复后杀进程重启（含 :py 进程）。
     */
    fun applyRestore(
        zipFile: File, filesDir: File, dbFile: File, prefsDir: File, preflight: BackupPreflight,
        workspaceRoot: File = File(filesDir, "workspace")
    ) {
        val present = preflight.presentCategories
        // 1) 清空出现的类目
        if (DIR_DB in present) {
            dbFile.delete()
            File(dbFile.parentFile, dbFile.name + "-wal").delete()
            File(dbFile.parentFile, dbFile.name + "-shm").delete()
        }
        if (CAT_PREFS in present) {
            prefsDir.listFiles()?.filter { it.isFile && it.extension == "xml" }?.forEach { it.delete() }
        }
        for (rel in WHITELIST) {
            if (rel !in present) continue
            if (rel in ARTIFACT_FAMILIES) {
                // 三族：旧位置与当前工作区根两处都清（恢复=回到备份时状态，两处都可能有残留）
                File(filesDir, rel).deleteRecursively()
                File(workspaceRoot, rel).deleteRecursively()
                continue
            }
            if (rel == WORKSPACE) {
                // 工作区清空跟随当前根 + 旧位置（两处都可能有残留）；产物目录从未入备份，恢复也不应灭失
                listOf(workspaceRoot, File(filesDir, WORKSPACE)).distinctBy { it.absolutePath }.forEach { t ->
                    if (t.isDirectory) {
                        t.listFiles()?.forEach { if (it.name != "outbox" && it.name != "artifacts") it.deleteRecursively() }
                    }
                }
                continue
            }
            if (rel == "zvec_vdb_sem") {
                // P5：按维度分库一并清（恢复=回到备份时状态，残留的旧分库不清会混回索引）
                filesDir.listFiles()
                    ?.filter { it.isDirectory && (it.name == rel || it.name.startsWith("${rel}_d")) }
                    ?.forEach { it.deleteRecursively() }
                continue
            }
            File(filesDir, rel).deleteRecursively()
        }
        // 2) 解包
        val filesRoot = filesDir.canonicalFile
        val wsRoot = workspaceRoot.canonicalFile
        ZipFile(zipFile).use { zf ->
            for (e in zf.entries()) {
                if (e.isDirectory) continue
                val name = e.name
                val target: File? = when {
                    name == "db/${dbFile.name}" -> dbFile
                    name == "db/${dbFile.name}-wal" -> File(dbFile.parentFile, dbFile.name + "-wal")
                    name.startsWith("prefs/") -> {
                        val fn = name.removePrefix("prefs/")
                        if (fn.isNotEmpty() && '/' !in fn && fn.endsWith(".xml")) File(prefsDir, fn) else null
                    }
                    name.startsWith("files/") -> {
                        val rel = name.removePrefix("files/")
                        val family = rel.substringBefore('/')
                        when {
                            family in ARTIFACT_FAMILIES -> {
                                // 三族产物落当前工作区根（canonical 围栏按工作区根）
                                val f = File(wsRoot, rel).canonicalFile
                                if (f.path.startsWith(wsRoot.path + File.separator)) f else null
                            }
                            rel.startsWith("$WORKSPACE/") -> {
                                // workspace 类目条目落当前工作区根（config.json/shared/panels 等）
                                val f = File(wsRoot, rel.removePrefix("$WORKSPACE/")).canonicalFile
                                if (f.path.startsWith(wsRoot.path + File.separator)) f else null
                            }
                            else -> {
                                val f = File(filesDir, rel).canonicalFile
                                if (f.path.startsWith(filesRoot.path + File.separator)) f else null
                            }
                        }
                    }
                    else -> null // meta.json 与其他意外条目一律跳过
                }
                if (target != null) {
                    target.parentFile?.mkdirs()
                    zf.getInputStream(e).use { ins ->
                        BufferedOutputStream(FileOutputStream(target)).use { ins.copyTo(it) }
                    }
                }
            }
        }
    }

    // ─── 加解密（P2）───

    /** 是否加密备份（magic 头探测）。 */
    fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size > MAGIC.length && bytes.copyOfRange(0, MAGIC.length).decodeToString() == MAGIC

    /** 加密整个 zip 字节流：PABK1 + salt + iv + AES-GCM 密文（密钥 PBKDF2-HmacSHA256 10 万次派生）。 */
    fun encrypt(plain: ByteArray, password: String): ByteArray {
        require(password.isNotEmpty()) { "加密密码不能为空" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherBytes = cipher.doFinal(plain)
        return MAGIC.toByteArray(Charsets.US_ASCII) + salt + iv + cipherBytes
    }

    /** 解密（[encrypt] 的逆）；密码错误或文件损坏抛 [WrongPasswordException]。 */
    fun decrypt(bytes: ByteArray, password: String): ByteArray {
        if (!isEncrypted(bytes)) throw BackupFormatException("不是加密备份（缺少 PABK1 头）")
        if (password.isEmpty()) throw WrongPasswordException()
        val headerLen = MAGIC.length + SALT_LEN + IV_LEN
        if (bytes.size <= headerLen + GCM_TAG_BITS / 8) throw WrongPasswordException()
        val salt = bytes.copyOfRange(MAGIC.length, MAGIC.length + SALT_LEN)
        val iv = bytes.copyOfRange(MAGIC.length + SALT_LEN, headerLen)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(GCM_TAG_BITS, iv))
        return try {
            cipher.doFinal(bytes, headerLen, bytes.size - headerLen)
        } catch (e: AEADBadTagException) {
            throw WrongPasswordException()
        } catch (e: javax.crypto.IllegalBlockSizeException) {
            throw WrongPasswordException()
        }
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(key, "AES")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
