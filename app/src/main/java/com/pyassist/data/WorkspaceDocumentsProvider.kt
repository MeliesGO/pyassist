package com.pyassist.data

import android.database.Cursor
import android.database.MatrixCursor
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.pyassist.R
import java.io.File
import java.io.FileNotFoundException

/**
 * 工作区 DocumentsProvider（产物归工作区 P2）：把当前工作区根以「PyAssist 工作区」卷名暴露给
 * 系统文件选择器/文档 UI（Android 11+ 第三方 provider 默认可浏览，无需特殊权限）。
 * documentId = 相对工作区根的路径（根=ROOT_ID）；读=映射工作区文件树，
 * 写（create/rename/delete）走与普通 File 一致的落盘路径（FileObserver/reconcile 自然感知）。
 * 写操作后 notifyChange，让文档 UI 与对账及时刷新。
 */
class WorkspaceDocumentsProvider : DocumentsProvider() {

    override fun onCreate(): Boolean = true

    private fun wsRoot(): File = WorkspaceManager.rootOf(context!!).apply { mkdirs() }

    /** documentId → 工作区内文件（canonical 围栏，越界拒绝）。 */
    private fun fileOf(documentId: String): File {
        val root = wsRoot().canonicalFile
        val f = if (documentId == ROOT_ID) root else File(root, documentId).canonicalFile
        if (f != root && !f.path.startsWith(root.path + File.separator)) {
            throw FileNotFoundException("越界路径: $documentId")
        }
        return f
    }

    private fun docIdOf(file: File): String {
        val root = wsRoot().canonicalFile
        val f = file.canonicalFile
        return if (f == root) ROOT_ID else f.relativeTo(root).invariantSeparatorsPath
    }

    /** 目标文件围栏（displayName 类外部输入可带 ../——fileOf 只管 documentId 源，目标须单独拦，#15）。 */
    private fun fenceInRoot(target: File) {
        val root = wsRoot().canonicalFile
        val t = target.canonicalFile
        if (t != root && !t.path.startsWith(root.path + File.separator)) {
            throw FileNotFoundException("越界路径: ${target.path}")
        }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val row = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        row.newRow().apply {
            add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
            add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_ID)
            add(DocumentsContract.Root.COLUMN_TITLE, "PyAssist 工作区")
            add(DocumentsContract.Root.COLUMN_SUMMARY, wsRoot().absolutePath)
            add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(DocumentsContract.Root.COLUMN_MIME_TYPES, null)
            add(
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_LOCAL_ONLY
            )
        }
        return row
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val f = fileOf(documentId)
        if (!f.exists()) throw FileNotFoundException(documentId)
        val c = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        addRow(c, f)
        return c
    }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor {
        val dir = fileOf(parentDocumentId)
        if (!dir.isDirectory) throw FileNotFoundException("不是目录: $parentDocumentId")
        val c = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))?.forEach {
            addRow(c, it)
        }
        return c
    }

    private fun addRow(c: MatrixCursor, f: File) {
        c.newRow().apply {
            add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, docIdOf(f))
            add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, if (f == wsRoot().canonicalFile) "PyAssist 工作区" else f.name)
            add(DocumentsContract.Document.COLUMN_MIME_TYPE, mimeOf(f))
            add(DocumentsContract.Document.COLUMN_SIZE, if (f.isFile) f.length() else null)
            add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, f.lastModified())
            add(DocumentsContract.Document.COLUMN_ICON, null)
            add(DocumentsContract.Document.COLUMN_FLAGS, flagsOf(f))
        }
    }

    private fun mimeOf(f: File): String {
        if (f.isDirectory) return DocumentsContract.Document.MIME_TYPE_DIR
        val ext = f.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {   // MimeTypeMap 常见缺口补齐（脚本/工作流定义）
                "py" -> "text/x-python"
                "js" -> "application/javascript"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
    }

    private fun flagsOf(f: File): Int {
        if (f.isDirectory) return DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        var flags = DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        if (mimeOf(f).startsWith("image/")) flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
        return flags
    }

    override fun openDocument(documentId: String, mode: String, signal: android.os.CancellationSignal?): ParcelFileDescriptor {
        val f = fileOf(documentId)
        if (!f.isFile) throw FileNotFoundException(documentId)
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        // 写模式打开后内容变化由文档 UI 侧感知（reconcile/FileObserver 走同一落盘路径）
        return ParcelFileDescriptor.open(f, pfdMode)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val dir = fileOf(parentDocumentId)
        if (!dir.isDirectory) throw FileNotFoundException("父目录不存在: $parentDocumentId")
        fenceInRoot(File(dir, displayName))   // displayName 带 ../ 越界即拒（#15）
        val target = if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
            File(dir, displayName).apply { if (!mkdirs() && !isDirectory) throw FileNotFoundException("建目录失败: $displayName") }
        } else {
            // 重名自动加序号（与 SAF 语义一致：createDocument 不覆盖已有文件）
            var f = File(dir, displayName)
            var seq = 2
            while (f.exists()) {
                f = File(dir, "${displayName.substringBeforeLast('.')} ($seq).${displayName.substringAfterLast('.')}")
                seq++
            }
            f.apply { if (!createNewFile()) throw FileNotFoundException("建文件失败: $displayName") }
        }
        notifyChanged(docIdOf(target))
        return docIdOf(target)
    }

    override fun renameDocument(documentId: String, displayName: String): String? {
        val f = fileOf(documentId)
        val target = File(f.parentFile ?: return null, displayName)
        fenceInRoot(target)   // #15：目标越界（../）即拒
        if (target.exists() || !f.renameTo(target)) throw FileNotFoundException("重命名失败: $documentId")
        notifyChanged(docIdOf(target))
        return docIdOf(target)
    }

    override fun deleteDocument(documentId: String) {
        // #15：根文档不可删——持根授权的调用方一个 delete 就能 deleteRecursively 清空整个工作区
        if (documentId == ROOT_ID) throw FileNotFoundException("根目录不可删除")
        val f = fileOf(documentId)
        if (!f.deleteRecursively()) throw FileNotFoundException("删除失败: $documentId")
        notifyChanged(documentId)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId == parentDocumentId ||
            documentId.startsWith(if (parentDocumentId == ROOT_ID) "" else "$parentDocumentId/")

    /** 写操作后通知文档 UI（uri 为被影响的文档自身；监听器按需要刷新父目录）。 */
    private fun notifyChanged(documentId: String) {
        val uri = DocumentsContract.buildDocumentUri(AUTHORITY, documentId)
        context?.contentResolver?.notifyChange(uri, null)
    }

    companion object {
        const val AUTHORITY = "com.pyassist.workspace.documents"
        private const val ROOT_ID = "ws"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
            DocumentsContract.Root.COLUMN_FLAGS
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_ICON,
            DocumentsContract.Document.COLUMN_FLAGS
        )
    }
}
