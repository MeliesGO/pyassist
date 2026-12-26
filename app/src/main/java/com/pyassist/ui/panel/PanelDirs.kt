package com.pyassist.ui.panel

import android.content.Context
import com.pyassist.data.WorkspaceManager
import java.io.File

/**
 * 面板定义目录解析（产物归工作区 P2）：
 * 新根 = `<ws>/panels`（写入唯一落点）；旧根 = filesDir/scripts（存量面板目录只读兼容，
 * 启动时 WorkspaceManager.adoptLegacyPanels 逐个迁入，未迁的经合并扫描仍可见）。
 * 面板状态 filesDir/panel_state 不动（按目录名键）。全部面板扫描/新建入口统一走本对象，
 * 禁止再直接拿 ScriptRepository.scriptsDirPath() 当面板根。
 */
object PanelDirs {

    /** 新根 `<ws>/panels`（mkdirs 保证存在）。 */
    fun root(ctx: Context): File =
        File(WorkspaceManager.rootOf(ctx), "panels").apply { mkdirs() }

    /** 旧根 filesDir/scripts（只读兼容；不再作为写入落点）。 */
    fun legacyRoot(ctx: Context): File = File(ctx.filesDir, "scripts")

    /** 合并扫描（新根优先；旧根目录与新根同名被遮蔽——与迁入冲突保留语义一致）。 */
    fun scan(ctx: Context): List<Triple<String, String, File>> =
        mergeScans(PanelStore.scanPanels(root(ctx)), PanelStore.scanPanels(legacyRoot(ctx)))

    /** 合并两次扫描结果（纯函数，单测直调）：同目录名取 primary。 */
    fun mergeScans(
        primary: List<Triple<String, String, File>>,
        legacy: List<Triple<String, String, File>>
    ): List<Triple<String, String, File>> {
        val seen = HashSet<String>()
        val out = mutableListOf<Triple<String, String, File>>()
        for (p in primary + legacy) {
            val dirName = p.third.parentFile?.name ?: continue
            if (seen.add(dirName)) out += p
        }
        return out
    }

    /**
     * 面板文件兜底解析（绑定存绝对路径的存量入口用：卡级小组件绑定/深链）：
     * 路径还在 → 原样；失踪（面板已迁入 `<ws>/panels` 等）→ 按目录名在新根/旧根找 panel.json|yaml。
     */
    fun resolvePanelFile(ctx: Context, path: String): File {
        val f = File(path)
        if (f.isFile) return f
        val dirName = f.parentFile?.name ?: return f
        return fallbackByDirName(root(ctx), legacyRoot(ctx), dirName, f.name) ?: f
    }

    /** 按目录名在新根/旧根找同名定义文件（纯函数，单测直调；找不到 null）。 */
    fun fallbackByDirName(root: File, legacy: File, dirName: String, fileName: String): File? {
        for (base in listOf(root, legacy)) {
            val cand = File(File(base, dirName), fileName)
            if (cand.isFile) return cand
            // yaml 迁移源兜底（请求的是 panel.json 但只有 yaml 的场景）
            if (fileName == "panel.json") {
                val yaml = File(File(base, dirName), "panel.yaml")
                if (yaml.isFile) return yaml
            }
        }
        return null
    }
}
