package com.pyassist.data

import java.io.File

/** 旧位置残留清扫计划（产物归工作区 P3；纯数据）：三族各自判定为「已迁出的副本」的文件/目录列表。 */
data class CleanupPlan(
    val scripts: List<File>,
    val webapps: List<File>,
    val nodes: List<File>
) {
    /** 可删项总数（UI 可见性/结果统计用）。 */
    val total: Int get() = scripts.size + webapps.size + nodes.size
}

/**
 * 旧位置残留检测纯函数（JVM 单测直调）：只选「已迁出」的副本——
 * 脚本/节点要求 DB 行新路径非空、不在旧位置、且目标文件存在；webapp 要求 manifest uuid 命中工作区容器。
 * 边界（不满足一律不动）：customPath 为空的脚本行对应旧文件、无 manifest 的杂散容器目录、
 * 未被任何 nodes 行引用的 files/nodes 孤儿文件。
 */
object WorkspaceCleanup {

    /**
     * files/scripts 旧格式正文残留：文件名须为 {id}.py|js（数字 id 对应 scripts 表行），
     * 行 customPath 非空（已指向工作区/容器）且该目标文件存在 → 旧文件是迁出后的副本，可删。
     */
    fun planScripts(
        legacyFiles: List<String>,
        customPaths: Map<Long, String>,
        pathExists: (String) -> Boolean
    ): List<String> = legacyFiles.filter { name ->
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext != "py" && ext != "js") return@filter false
        val id = name.substringBeforeLast('.').toLongOrNull() ?: return@filter false
        val cp = customPaths[id] ?: return@filter false
        cp.isNotBlank() && pathExists(cp)
    }.sorted()

    /**
     * files/nodes 旧节点文件残留：文件名须为 {id}.py（数字 id 对应 nodes 表行；无行孤儿不动），
     * 行 scriptPath 非空、不在旧 nodes 目录下（已迁到 `<ws>/nodes`）且目标文件存在 → 可删。
     */
    fun planNodes(
        legacyFiles: List<String>,
        scriptPaths: Map<Long, String>,
        legacyPrefix: String,
        pathExists: (String) -> Boolean
    ): List<String> = legacyFiles.filter { name ->
        if (!name.endsWith(".py")) return@filter false
        val id = name.removeSuffix(".py").toLongOrNull() ?: return@filter false
        val sp = scriptPaths[id] ?: return@filter false
        sp.isNotBlank() && !sp.startsWith(legacyPrefix) && pathExists(sp)
    }.sorted()

    /**
     * files/webapps 旧容器残留：目录 manifest uuid 命中工作区容器 uuid 集 → 已迁入可删；
     * 无 manifest/读坏/uuid 空（调用方以 null 表达）一律不动。
     */
    fun planWebapps(
        legacyContainers: Map<String, String?>,
        workspaceUuids: Set<String>
    ): List<String> = legacyContainers
        .filterValues { uuid -> !uuid.isNullOrBlank() && uuid in workspaceUuids }
        .keys.sorted()
}
