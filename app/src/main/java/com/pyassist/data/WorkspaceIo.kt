package com.pyassist.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * 工作区 IO 门面（产物归工作区 P2）：WorkspaceManager 的三族目录读写经它，两种通道对上层透明。
 * - [FileWorkspaceIo]：绝对路径根（默认/自定义路径/可映射的 SAF 树），性能与 Python 侧兼容最好；
 * - [SafWorkspaceIo]：SAF 树映射不出绝对路径时的兜底（DocumentsContract 直读写；执行链需要真实
 *   路径，该通道下脚本不可执行，只保证浏览/对账/编辑落盘）。
 */
interface WorkspaceIo {
    /** 通道根的可展示标签（绝对路径或 SAF tree uri）。 */
    val rootLabel: String

    /** 列出族目录顶层文件（不含子目录；目录不存在返回空表）。 */
    fun list(dir: String): List<WsIoEntry>

    /** 读文件首几行（身份行扫描用；读不到返回空表）。 */
    fun readHead(dir: String, name: String, lines: Int): List<String>

    /** 读全文（工作流镜像等；失败抛异常）。 */
    fun readText(dir: String, name: String): String

    /** 写全文（覆盖/新建；失败抛异常）。 */
    fun writeText(dir: String, name: String, content: String)

    /** 删除文件。 */
    fun delete(dir: String, name: String): Boolean

    /** 同目录重命名。 */
    fun rename(dir: String, from: String, to: String): Boolean

    /** 文件的真实路径（File 通道非空；SAF 通道 null——执行链据此判定不可执行）。 */
    fun realFile(dir: String, name: String): File?

    /** 在族目录内为 base.ext 分配唯一文件名（重名 -2 递增；只看目录现状）。 */
    fun uniqueName(dir: String, base: String, ext: String): String {
        val taken = list(dir).map { it.name }.toSet()
        return WorkspaceManager.uniqueFileName(taken, WorkspaceManager.sanitizeFileName(base), ext)
    }
}

/** 门面条目（只暴露门面语义需要的字段）。 */
data class WsIoEntry(val name: String, val isDir: Boolean)

/** 绝对路径通道：直接 File 读写（现有语义的搬运，行为不变）。 */
class FileWorkspaceIo(private val root: File) : WorkspaceIo {
    override val rootLabel: String get() = root.absolutePath

    private fun dirOf(dir: String): File = File(root, dir).apply { mkdirs() }

    override fun list(dir: String): List<WsIoEntry> =
        dirOf(dir).listFiles()?.filter { it.isFile }?.map { WsIoEntry(it.name, false) } ?: emptyList()

    override fun readHead(dir: String, name: String, lines: Int): List<String> = runCatching {
        File(dirOf(dir), name).bufferedReader().use { r ->
            (1..lines).mapNotNull { r.readLine() }
        }
    }.getOrDefault(emptyList())

    override fun readText(dir: String, name: String): String = File(dirOf(dir), name).readText()

    override fun writeText(dir: String, name: String, content: String) {
        File(dirOf(dir), name).writeText(content)
    }

    override fun delete(dir: String, name: String): Boolean = File(dirOf(dir), name).delete()

    override fun rename(dir: String, from: String, to: String): Boolean =
        File(dirOf(dir), from).renameTo(File(dirOf(dir), to))

    override fun realFile(dir: String, name: String): File = File(dirOf(dir), name)
}

/**
 * SAF 兜底通道：tree uri 经 DocumentsContract 读写（不引 DocumentFile 依赖；族目录按需创建）。
 * docId 约定：`<treeDocId>/<族>` 为族目录、`<treeDocId>/<族>/<文件名>` 为文件；每调用重建 uri，
 * 列表查询结果建 docId→uri 索引（rename/delete/create 需要真实文档 uri）。
 */
class SafWorkspaceIo(
    ctx: Context,
    private val treeUri: Uri
) : WorkspaceIo {
    private val appCtx = ctx.applicationContext
    private val resolver get() = appCtx.contentResolver
    private val treeDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    override val rootLabel: String get() = treeUri.toString()

    private fun docUri(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    private fun childrenUri(docId: String): Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)

    /** 族目录 docId（不存在则创建；创建失败抛异常，调用方按空目录语义降级不崩）。 */
    private fun ensureDir(dir: String): String {
        val id = "$treeDocId/$dir"
        val found = queryChildren(treeDocId).firstOrNull { it.name == dir && it.isDir }
        if (found != null) return found.docId
        runCatching {
            DocumentsContract.createDocument(resolver, docUri(treeDocId), DocumentsContract.Document.MIME_TYPE_DIR, dir)
        }
        return id
    }

    /** 目录条目（docId/名称/是否目录）。 */
    private data class SafEntry(val docId: String, val name: String, val isDir: Boolean)

    private fun queryChildren(parentDocId: String): List<SafEntry> = runCatching {
        resolver.query(
            childrenUri(parentDocId),
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ), null, null, null
        )?.use { c ->
            val out = mutableListOf<SafEntry>()
            while (c.moveToNext()) {
                out += SafEntry(c.getString(0), c.getString(1) ?: continue, c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
            out
        } ?: emptyList()
    }.getOrDefault(emptyList())

    override fun list(dir: String): List<WsIoEntry> =
        queryChildren(ensureDir(dir)).filter { !it.isDir }.map { WsIoEntry(it.name, false) }

    private fun docUriOf(dir: String, name: String): Uri? =
        queryChildren(ensureDir(dir)).firstOrNull { !it.isDir && it.name == name }?.let { docUri(it.docId) }

    override fun readHead(dir: String, name: String, lines: Int): List<String> = runCatching {
        val uri = docUriOf(dir, name) ?: return emptyList()
        resolver.openInputStream(uri)?.bufferedReader()?.use { r ->
            (1..lines).mapNotNull { r.readLine() }
        } ?: emptyList()
    }.getOrDefault(emptyList())

    override fun readText(dir: String, name: String): String {
        val uri = docUriOf(dir, name) ?: throw java.io.FileNotFoundException(name)
        return resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw java.io.FileNotFoundException(name)
    }

    override fun writeText(dir: String, name: String, content: String) {
        val dirId = ensureDir(dir)
        val uri = docUriOf(dir, name) ?: runCatching {
            DocumentsContract.createDocument(resolver, docUri(dirId), "application/octet-stream", name)
        }.getOrNull() ?: throw java.io.IOException("SAF 创建文件失败: $dir/$name")
        resolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            ?: throw java.io.IOException("SAF 写文件失败: $dir/$name")
    }

    override fun delete(dir: String, name: String): Boolean {
        val uri = docUriOf(dir, name) ?: return false
        return runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
    }

    override fun rename(dir: String, from: String, to: String): Boolean {
        val uri = docUriOf(dir, from) ?: return false
        return runCatching { DocumentsContract.renameDocument(resolver, uri, to) != null }.getOrDefault(false)
    }

    override fun realFile(dir: String, name: String): File? = null
}

/**
 * SAF tree uri → 绝对路径映射（纯函数，JVM 单测直调）。
 * treeDocumentId 形如 "primary:Documents/PyAssist"（内置共享存储）或 "1234-5678:Docs"（可移动卷）；
 * 映射不出（非文档树 uri、未知卷/home）返回空表，调用方回落 SAF 通道。
 */
object SafRootMapper {

    /** treeDocumentId → 候选绝对路径（有序，首个可用者胜；"primary" → /storage/emulated/0，其他卷 → /storage/<volume>）。 */
    fun candidatesForDocId(docId: String): List<String> {
        val volume = docId.substringBefore(':', "")
        val rel = docId.substringAfter(':', "").trim('/')
        if (volume.isBlank()) return emptyList()
        val base = when {
            volume.equals("primary", ignoreCase = true) -> "/storage/emulated/0"
            volume.equals("home", ignoreCase = true) -> return emptyList()   // 文档提供器主目录，无稳定映射
            else -> "/storage/$volume"
        }
        return listOf(if (rel.isEmpty()) base else "$base/$rel")
    }

    /** tree uri → 候选绝对路径（纯函数，不探测文件系统；isTreeUri/docId 解析由调用方注入以便单测）。 */
    fun candidates(treeDocumentId: String?): List<String> =
        treeDocumentId?.let { candidatesForDocId(it) } ?: emptyList()

    /** tree uri → 首个可用的绝对路径：已存在的可读写目录优先，其次「父目录存在、可新建」的路径；都不行 null（→ SAF 通道兜底）。 */
    fun mapToPath(treeDocumentId: String?): File? {
        val cands = candidates(treeDocumentId)
        return cands.asSequence().map { File(it) }
            .firstOrNull { it.isDirectory && it.canRead() && it.canWrite() }
            ?: cands.asSequence().map { File(it) }
                .firstOrNull { !it.exists() && it.parentFile?.isDirectory == true }
    }
}
