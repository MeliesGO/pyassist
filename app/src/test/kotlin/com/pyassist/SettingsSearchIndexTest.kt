package com.pyassist

import com.pyassist.ui.navigation.Routes
import com.pyassist.ui.settings.SettingsSearchIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置内搜索索引完整性单测（设置体系重构 P1）：覆盖数/路由存在/标题不重复/同义词非空。 */
class SettingsSearchIndexTest {

    /** 索引允许指向的全部路由（白名单 = NavHost 已注册路由 + 主页自身）。新增索引项路由必须先在此登记。 */
    private val knownRoutes = setOf(
        Routes.SETTINGS, Routes.MY_SETTINGS,
        Routes.AI_ENGINE_SETTINGS, Routes.AI_LLM_SETTINGS, Routes.AI_API_KEYS, Routes.AI_TTS_SETTINGS,
        Routes.LOCAL_MODELS, Routes.OPENAI_PROFILES, Routes.VOICE_WAKE_SETTINGS, Routes.AI_HUB,
        Routes.VECTOR_MEMORY, Routes.BODY_SETTINGS, Routes.INTERCONNECT_SETTINGS, Routes.SHORTCUT_CENTER,
        Routes.MODEL_ROUTING,
        Routes.REMOTE_FILES, Routes.REMOTE_EXECUTE, Routes.DEVICES,
        Routes.ENV_SETTINGS, Routes.UBUNTU_ENV, Routes.UBUNTU_TOOLS, Routes.SERVICES,
        Routes.MCP_CLIENT, Routes.PLUGINS, Routes.CAPABILITY,
        Routes.PERMISSIONS_SETTINGS, Routes.KEEPALIVE_GUIDE,
        Routes.BACKUP_SETTINGS, Routes.WORKSPACE_SETTINGS, Routes.DATA_SETTINGS,
        Routes.LOGS, Routes.TRIGGER_OVERVIEW, Routes.SCENES, Routes.NODE_LIBRARY,
        Routes.SKILLS, Routes.GOALS, Routes.SMART_TASKS,
    )

    @Test
    fun `覆盖数不少于 40 项`() {
        assertTrue("索引项不足 40：${SettingsSearchIndex.ALL.size}", SettingsSearchIndex.ALL.size >= 40)
    }

    @Test
    fun `路由全部已注册且不带参数模板`() {
        SettingsSearchIndex.ALL.forEach { e ->
            assertTrue("未知路由：${e.route}（${e.title}）", e.route in knownRoutes)
            assertFalse("路由含未填参数模板：${e.route}（${e.title}）", e.route.contains("{"))
        }
    }

    @Test
    fun `标题无重复`() {
        val titles = SettingsSearchIndex.ALL.map { it.title }
        assertEquals("标题重复：${titles.groupBy { it }.filter { it.value.size > 1 }.keys}", titles.size, titles.distinct().size)
    }

    @Test
    fun `同义词非空且无空白串`() {
        SettingsSearchIndex.ALL.forEach { e ->
            assertTrue("同义词为空：${e.title}", e.synonyms.isNotEmpty())
            e.synonyms.forEach { s ->
                assertTrue("同义词含空白串：${e.title}", s.isNotBlank())
            }
        }
    }

    @Test
    fun `过滤忽略大小写且命中标题与同义词`() {
        assertTrue(SettingsSearchIndex.filter("timeout").any { it.title == "请求超时" })
        assertTrue(SettingsSearchIndex.filter("深色").any { it.title == "深色模式" })
        assertTrue(SettingsSearchIndex.filter("SHIZUKU").any { it.title == "Shizuku" })
        assertTrue(SettingsSearchIndex.filter("不存在的词xyz").isEmpty())
    }

    @Test
    fun `空查询返回全量`() {
        assertEquals(SettingsSearchIndex.ALL.size, SettingsSearchIndex.filter("").size)
        assertEquals(SettingsSearchIndex.ALL.size, SettingsSearchIndex.filter("   ").size)
    }
}
