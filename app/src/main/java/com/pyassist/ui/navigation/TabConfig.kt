package com.pyassist.ui.navigation

/**
 * 一级 Tab 配置（信息架构重构：五 Tab = 今日/助手/自动化/空间/我的）。
 * 全部纯函数（JVM 单测直调），PyNavHost 只负责读 prefs 后调这里。
 *
 * 迁移语义：
 * - scripts / workflows → automation（脚本+工作流合并，取两者靠前位次）
 * - workspace / apps → apps（「空间」宿主：应用/知识/足迹）
 * - ai_chat / ai_hub → ai_hub（「助手」：对话/自主）
 * - tools → 退休（功能归位到 助手/空间/我的），迁移时丢弃
 * - settings → settings（展示名「我的」）
 * - 缺的 today 补到首位（保证老用户升级后默认首页仍是今日），其余缺项按 DEFAULT_ORDER 补末尾
 */
object TabConfig {

    val TODAY = Routes.TODAY
    val AUTOMATION = Routes.AUTOMATION
    val APPS = Routes.APPS

    /** 自动化页分段 id（Segmented【总览｜脚本｜工作流】）。 */
    const val SEG_OVERVIEW = "overview"
    const val SEG_SCRIPTS = "scripts"
    const val SEG_WORKFLOWS = "workflows"

    /** 新一级 Tab 默认顺序：今日 / 助手 / 自动化 / 空间 / 我的。 */
    val DEFAULT_ORDER = listOf(TODAY, Routes.AI_HUB, AUTOMATION, APPS, Routes.SETTINGS)

    /** 旧 tab_order（逗号分隔路由列表）→ 新 5 项顺序；已是新格式的输入原样归一（幂等）。 */
    fun migrateTabOrder(old: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (item in old) {
            when (item) {
                Routes.TODAY -> if (TODAY !in out) out += TODAY
                Routes.SCRIPTS, Routes.WORKFLOW_LIST, AUTOMATION ->
                    if (AUTOMATION !in out) out += AUTOMATION
                Routes.WORKSPACE, APPS -> if (APPS !in out) out += APPS
                // 旧持久化 tab_order 里的字面量 "ai_chat"（聊天曾是 Tab 本体）迁移为 ai_hub
                "ai_chat", Routes.AI_HUB -> if (Routes.AI_HUB !in out) out += Routes.AI_HUB
                Routes.SETTINGS -> if (Routes.SETTINGS !in out) out += Routes.SETTINGS
                // tools 已下线；其余未知项丢弃
                else -> {}
            }
        }
        for (d in DEFAULT_ORDER) if (d !in out) {
            if (d == TODAY) out.add(0, d) else out += d
        }
        return out
    }

    /** 自动化页内分段显隐（设置页开关语义：显示脚本/工作流分段）；两段全隐 → 空表（调用方把自动化 Tab 整体隐藏）。 */
    fun automationSegments(showScripts: Boolean, showWorkflows: Boolean): List<String> {
        val out = mutableListOf<String>()
        if (showScripts) out += SEG_SCRIPTS
        if (showWorkflows) out += SEG_WORKFLOWS
        return out
    }

    /** 自动化宿主页分段列表：总览恒在，脚本/工作流按设置显隐。 */
    fun automationHostSegments(showScripts: Boolean, showWorkflows: Boolean): List<String> =
        listOf(SEG_OVERVIEW) + automationSegments(showScripts, showWorkflows)

    /** 可见 Tab 路由（已按 order 排序）：automation 仅当至少一段可见；其余恒见。 */
    fun visibleRoutes(order: List<String>, showScripts: Boolean, showWorkflows: Boolean): List<String> {
        val normalized = migrateTabOrder(order)
        val automationVisible = automationSegments(showScripts, showWorkflows).isNotEmpty()
        return normalized.filter { it != AUTOMATION || automationVisible }
    }

    /** 底栏交互闸：当前在一级 Tab 页时响应点按/拖动。 */
    fun tabBarInteractive(currentRoute: String?): Boolean =
        currentRoute in DEFAULT_ORDER

    /** 一级 Tab 目标路由归一：目标不在可见列表（自动化被整隐等）→ 可见首项兜底；
     *  可见表为空（理论上不会，5 个 destination 恒注册在图内）原样返回。 */
    fun resolveTabRoute(route: String, visible: List<String>): String =
        if (route in visible || visible.isEmpty()) route else visible.first()
}
