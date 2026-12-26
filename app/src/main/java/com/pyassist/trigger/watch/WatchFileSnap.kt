package com.pyassist.trigger.watch

import java.io.File

/**
 * file:// 观察的纯文件面（无 android.* import，JVM 单测直测）：工作区根解析、观察目标合法性、
 * 目录快照。根解析与 WorkspaceManager/pyext/workspace 同源——filesDir/workspace_root.json 标记
 * `{"root":"<绝对路径>"}` 优先，缺省 filesDir/workspace。
 * 观察目标两形态：`ws/<相对目录>`（沙箱限工作区根内）与绝对路径（白名单限共享存储根
 * /storage/emulated/0 及其软链别名 /sdcard——App 持 MANAGE_EXTERNAL_STORAGE，系统下载目录
 * 等真实场景用；越界/白名单外一律拒绝）。SAF 伪路径根（/saf/…）没有本地目录，dirSnapshot
 * 返回 null（观察失败记 evidence），观察器也不会挂载。
 */
object WatchFileSnap {

    private const val MARKER = "workspace_root.json"
    private const val DEFAULT_DIR = "workspace"

    /** 绝对路径观察白名单根（App 持全存储权限；/sdcard 为 /storage/emulated/0 的软链别名）。 */
    private val ALLOWED_ABS_ROOTS = listOf("/storage/emulated/0", "/sdcard")

    /** 工作区根：标记文件优先，损坏/缺失回落 filesDir/workspace。 */
    fun resolveWsRoot(filesDir: File): File {
        val marker = File(filesDir, MARKER)
        return try {
            val root = marker.readText().trim()
                .let { s -> Regex("\"root\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(s)?.groupValues?.get(1) }
                ?.replace("\\\\", "\\").orEmpty()
            if (root.isNotBlank()) File(root) else File(filesDir, DEFAULT_DIR)
        } catch (_: Exception) {
            File(filesDir, DEFAULT_DIR)
        }
    }

    /**
     * 观察目标 → 目录 File。`ws/<相对>` 沙箱限工作区根内；绝对路径白名单限共享存储根
     * （canonical 对比，`..`/软链逃逸天然拦截）；其余形态/越界 → null。
     * 不检查存在性（观察器挂载与快照各自判定）。
     */
    fun resolveTarget(root: File, target: String): File? {
        val t = target.trim().replace("\\", "/")
        return when {
            t.startsWith("ws/") -> {
                val rel = t.removePrefix("ws/")
                if (rel.contains("..") || rel.startsWith("/")) return null
                val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return null
                val dir = if (rel.isEmpty()) rootCanonical else File(rootCanonical, rel)
                val canonical = runCatching { dir.canonicalFile }.getOrNull() ?: return null
                canonical.takeIf {
                    it == rootCanonical || it.path.startsWith(rootCanonical.path + File.separator)
                }
            }
            t.startsWith("/") -> {
                val canonical = runCatching { File(t).canonicalFile }.getOrNull() ?: return null
                val allowed = ALLOWED_ABS_ROOTS.any { r ->
                    val rc = runCatching { File(r).canonicalFile.path }.getOrDefault(r)
                    canonical.path == rc || canonical.path.startsWith(rc + File.separator)
                }
                canonical.takeIf { allowed }
            }
            else -> null
        }
    }

    /**
     * 目录快照（轮询兜底与事件路径共用）：file_count / latest_name / latest_mtime（取最后修改者）。
     * 目录不存在 → null（观察失败）；空目录 → count=0 其余空串。
     */
    fun dirSnapshot(dir: File): Map<String, String>? {
        if (!dir.isDirectory) return null
        val files = dir.listFiles() ?: return null
        val latest = files.maxByOrNull { it.lastModified() }
        return mapOf(
            "file_count" to files.size.toString(),
            "latest_name" to (latest?.name ?: ""),
            "latest_mtime" to (latest?.lastModified()?.toString() ?: ""),
        )
    }
}
