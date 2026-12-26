package com.pyassist

import com.pyassist.ui.navigation.Routes
import com.pyassist.ui.navigation.TabConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 一级 Tab 迁移单测（今日/助手/自动化/空间/我的）：旧排序映射/缺省/空表/幂等 + 分段显隐组合。 */
class TabConfigTest {

    @Test
    fun `旧六项默认顺序迁移为新五Tab且今日置首`() {
        val old = listOf("scripts", "workflows", "workspace", "ai_chat", "tools", "settings")
        assertEquals(
            listOf("today", "automation", "apps", "ai_hub", "settings"),
            TabConfig.migrateTabOrder(old)
        )
    }

    @Test
    fun `合并取靠前位次且工具项退休`() {
        val old = listOf("settings", "workflows", "workspace", "scripts", "tools", "ai_chat")
        assertEquals(
            listOf("today", "settings", "automation", "apps", "ai_hub"),
            TabConfig.migrateTabOrder(old)
        )
    }

    @Test
    fun `全空与缺省补默认`() {
        assertEquals(TabConfig.DEFAULT_ORDER, TabConfig.migrateTabOrder(emptyList()))
        assertEquals(TabConfig.DEFAULT_ORDER, TabConfig.migrateTabOrder(listOf("")))
        // 只有一项旧值：该项映射位次保留，today 置首，其余按默认序补末尾
        assertEquals(
            listOf("today", "settings", "ai_hub", "automation", "apps"),
            TabConfig.migrateTabOrder(listOf("settings"))
        )
    }

    @Test
    fun `未知项丢弃且迁移幂等`() {
        val migrated = TabConfig.migrateTabOrder(listOf("bogus", "workspace", "tools", "tools"))
        assertEquals(listOf("today", "apps", "ai_hub", "automation", "settings"), migrated)
        assertEquals(migrated, TabConfig.migrateTabOrder(migrated))
    }

    @Test
    fun `自动化分段显隐组合`() {
        assertEquals(listOf("scripts", "workflows"), TabConfig.automationSegments(true, true))
        assertEquals(listOf("scripts"), TabConfig.automationSegments(true, false))
        assertEquals(listOf("workflows"), TabConfig.automationSegments(false, true))
        assertEquals(emptyList<String>(), TabConfig.automationSegments(false, false))
    }

    @Test
    fun `自动化宿主分段总览恒在`() {
        assertEquals(listOf("overview", "scripts", "workflows"), TabConfig.automationHostSegments(true, true))
        assertEquals(listOf("overview", "scripts"), TabConfig.automationHostSegments(true, false))
        assertEquals(listOf("overview", "workflows"), TabConfig.automationHostSegments(false, true))
        assertEquals(listOf("overview"), TabConfig.automationHostSegments(false, false))
    }

    @Test
    fun `可见路由合成（两段全隐则自动化 Tab 整体隐藏）`() {
        val all = TabConfig.visibleRoutes(emptyList(), true, true)
        assertEquals(TabConfig.DEFAULT_ORDER, all)
        assertEquals(TabConfig.DEFAULT_ORDER, TabConfig.visibleRoutes(emptyList(), false, true))
        assertEquals(
            listOf("today", "ai_hub", "apps", "settings"),
            TabConfig.visibleRoutes(emptyList(), false, false)
        )
        assertEquals(
            listOf("today", "settings", "ai_hub", "apps"),
            TabConfig.visibleRoutes(listOf("tools", "settings"), false, false)
        )
    }

    @Test
    fun `底栏交互闸（一级 Tab 页才可点拖，旧工具页已不是一级页）`() {
        assertTrue(TabConfig.tabBarInteractive(Routes.TODAY))
        assertTrue(TabConfig.tabBarInteractive(Routes.AUTOMATION))
        assertTrue(TabConfig.tabBarInteractive(Routes.SETTINGS))
        assertTrue(TabConfig.tabBarInteractive(Routes.AI_HUB))
        assertTrue(TabConfig.tabBarInteractive(Routes.APPS))
        assertFalse(TabConfig.tabBarInteractive(Routes.TOOLS))
        assertFalse(TabConfig.tabBarInteractive("editor/1"))
        assertFalse(TabConfig.tabBarInteractive("tabs"))
        assertFalse(TabConfig.tabBarInteractive(null))
    }

    @Test
    fun `不可见 Tab 目标兜底可见首项`() {
        val visible = TabConfig.visibleRoutes(emptyList(), false, false)
        assertEquals(listOf("today", "ai_hub", "apps", "settings"), visible)
        assertEquals("apps", TabConfig.resolveTabRoute("apps", visible))
        assertEquals("today", TabConfig.resolveTabRoute("automation", visible))
        assertEquals("automation", TabConfig.resolveTabRoute("automation", emptyList()))
    }
}
