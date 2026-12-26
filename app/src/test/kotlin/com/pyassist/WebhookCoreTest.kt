package com.pyassist

import com.pyassist.data.WebhookCore
import com.pyassist.scene.SceneAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebhookCore（URL 校验 / 模板展开 / SceneAction webhook 形态）用例。 */
class WebhookCoreTest {

    // ─── URL 校验 ───

    @Test
    fun urlValidate() {
        assertNull(WebhookCore.validateUrl("http://127.0.0.1:5678/webhook/from-phone"))
        assertNull(WebhookCore.validateUrl("https://example.com/hook"))
        assertNotNull(WebhookCore.validateUrl(""))
        assertNotNull(WebhookCore.validateUrl("ftp://x/"))
        assertNotNull(WebhookCore.validateUrl("http://"))
        assertNotNull(WebhookCore.validateUrl("not a url"))
    }

    // ─── 模板展开 ───

    @Test
    fun expandBasicVars() {
        val vars = WebhookCore.buildVars(1700000000000L, trigger = "schedule", name = "t1")
        val out = WebhookCore.expandTemplate(
            """{"ts":"{{ts}}","trigger":"{{trigger}}","name":"{{name}}"}""", vars
        )
        assertEquals("""{"ts":"1700000000000","trigger":"schedule","name":"t1"}""", out)
    }

    @Test
    fun expandExtrasVars() {
        val out = WebhookCore.expandTemplate(
            """{"pkg":"{{extras.pkg}}","miss":"{{extras.nope}}"}""",
            emptyMap(),
            mapOf("pkg" to "com.tencent.mm")
        )
        assertEquals("""{"pkg":"com.tencent.mm","miss":""}""", out)
    }

    @Test
    fun expandUnknownVarKeptAsIs() {
        val out = WebhookCore.expandTemplate("{{unknown}}", emptyMap())
        assertEquals("{{unknown}}", out)
    }

    @Test
    fun expandUnclosedPlaceholder() {
        val out = WebhookCore.expandTemplate("pre {{ts", mapOf("ts" to "1"))
        assertEquals("pre {{ts", out)
    }

    @Test
    fun expandEmptyTemplate() {
        assertEquals("", WebhookCore.expandTemplate("", emptyMap()))
    }

    @Test
    fun expandIsoPresent() {
        val vars = WebhookCore.buildVars(0L)
        assertTrue(vars["iso"]!!.isNotBlank())
        assertEquals("0", vars["ts"])
    }

    // ─── SceneAction webhook 形态 ───

    @Test
    fun sceneActionWebhookRoundTrip() {
        val a = SceneAction(
            type = SceneAction.TYPE_WEBHOOK,
            url = "http://127.0.0.1:5678/webhook/from-phone",
            body = """{"ts":"{{ts}}"}"""
        )
        assertTrue(a.isValid())
        val json = a.toJson()
        assertEquals("webhook", json.getString("type"))
        val list = SceneAction.parseList("""[${json}]""")
        assertEquals(1, list.size)
        assertEquals(a.url, list[0].url)
        assertEquals(a.body, list[0].body)
    }

    @Test
    fun sceneActionWebhookInvalidUrlDropped() {
        val a = SceneAction(type = SceneAction.TYPE_WEBHOOK, url = "ftp://x")
        assertFalse(a.isValid())
        val list = SceneAction.parseList("""[${a.toJson()}]""")
        assertTrue(list.isEmpty())
    }

    @Test
    fun sceneActionAllTypesListIncludesWebhook() {
        assertTrue(SceneAction.TYPE_WEBHOOK in SceneAction.ALL_TYPES)
        assertEquals("Webhook", SceneAction.labelOf(SceneAction.TYPE_WEBHOOK))
    }
}
