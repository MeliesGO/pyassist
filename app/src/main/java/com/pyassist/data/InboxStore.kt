package com.pyassist.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.URLConnection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** 收件箱里的一条产物（跨端调用获得，持久化在 workspace/inbox/ 下）。 */
data class InboxItem(
    val file: File,
    val source: String,     // 来源分组（inbox 下的子目录名，通常是设备名；根目录散文件为 ""）
    val name: String,
    val size: Long,
    val mtime: Long,
    val isImage: Boolean
)

/**
 * 跨端产物收件箱（Step 42）：workspace/inbox/<来源>/<时间戳>_原名 落盘与列举。
 * 设备管理页「能力调用」拿到的 artifacts 自动存这里；脚本侧 remote.call_file 的 save_dir
 * 指到 inbox/ 下（如 "inbox/我的电脑"）也会出现在收件箱页。
 */
@Singleton
class InboxStore @Inject constructor(@ApplicationContext ctx: Context) {

    private val root: File = File(ctx.filesDir, "workspace/inbox")

    /** 保存产物：source 子目录（空串落根目录），文件名加时间戳前缀防覆盖；返回落盘文件。 */
    fun save(source: String, name: String, bytes: ByteArray): File {
        val dir = if (source.isBlank()) root else File(root, source)
        dir.mkdirs()
        val base = name.substringAfterLast('/').ifBlank { "unnamed" }
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var f = File(dir, "${ts}_$base")
        var i = 2
        while (f.exists()) {
            f = File(dir, "${ts}_${i}_$base")
            i++
        }
        f.writeBytes(bytes)
        return f
    }

    /** 递归列出全部产物，按修改时间倒序。 */
    fun list(): List<InboxItem> {
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile }
            .map { f ->
                val rel = f.relativeTo(root).path
                val source = if (File.separator in rel) rel.substringBeforeLast(File.separator) else ""
                InboxItem(
                    file = f,
                    source = source,
                    name = f.name,
                    size = f.length(),
                    mtime = f.lastModified(),
                    isImage = isImageName(f.name)
                )
            }
            .sortedByDescending { it.mtime }
            .toList()
    }

    /** 删除一条（限定 inbox 根内，防穿越）。 */
    fun delete(item: InboxItem): Boolean {
        val canonical = item.file.canonicalFile
        if (!canonical.path.startsWith(root.canonicalPath + File.separator)) return false
        return canonical.delete()
    }

    companion object {
        /** 按扩展名判断是否图片（与服务端 mime 猜测同源）。 */
        fun isImageName(name: String): Boolean =
            URLConnection.guessContentTypeFromName(name)?.startsWith("image/") == true
    }
}
