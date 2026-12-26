package com.pyassist

import com.pyassist.webapp.WebAppFetch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebAppFetch 纯逻辑单测：host 白名单匹配（精确/通配/归一化）、回环/局域网判定、URL 准入校验（https 强制/http 仅内网）。 */
class WebAppFetchTest {

    // ─── hostAllowed：匹配语义（精确 + *. 后缀通配含 apex） ───

    @Test
    fun `host 白名单匹配（精确 通配 拼接防绕过）`() {
        // 精确匹配：只等于自身
        assertTrue(WebAppFetch.hostAllowed("api.example.com", listOf("api.example.com")))
        assertFalse(WebAppFetch.hostAllowed("example.com", listOf("api.example.com")))
        assertFalse(WebAppFetch.hostAllowed("other.example.com", listOf("api.example.com")))
        // 后缀通配：覆盖子域（任意深度）与 apex 自身
        assertTrue(WebAppFetch.hostAllowed("api.example.com", listOf("*.example.com")))
        assertTrue(WebAppFetch.hostAllowed("deep.api.example.com", listOf("*.example.com")))
        assertTrue(WebAppFetch.hostAllowed("example.com", listOf("*.example.com")))
        // 拼接绕过防：后缀必须带点
        assertFalse(WebAppFetch.hostAllowed("evilx.com", listOf("*.x.com")))
        assertFalse(WebAppFetch.hostAllowed("notexample.com", listOf("*.example.com")))
        assertFalse(WebAppFetch.hostAllowed("example.com.evil.com", listOf("example.com")))
        assertFalse(WebAppFetch.hostAllowed("example.com.evil.com", listOf("*.example.com")))
        // 空表白名单全拒
        assertFalse(WebAppFetch.hostAllowed("a.com", emptyList()))
    }

    @Test
    fun `host 归一化（大小写 trailing dot IPv6 方括号都不是绕过面）`() {
        // 大小写：DNS 不敏感，归一后同址
        assertTrue(WebAppFetch.hostAllowed("API.Example.COM", listOf("api.example.com")))
        assertTrue(WebAppFetch.hostAllowed("api.example.com", listOf("API.EXAMPLE.COM")))
        // trailing dot：FQDN 写法等价，不归一就会被当成不同 host
        assertTrue(WebAppFetch.hostAllowed("api.example.com.", listOf("api.example.com")))
        assertTrue(WebAppFetch.hostAllowed("api.example.com", listOf("api.example.com.")))
        // 通配条目自身大小写/尾点也归一
        assertTrue(WebAppFetch.hostAllowed("API.example.com.", listOf("*.Example.COM.")))
        // IPv6 方括号归一
        assertTrue(WebAppFetch.hostAllowed("[::1]", listOf("::1")))
    }

    // ─── isLanOrLoopback：http 明文的放行范围（字面量，不做 DNS） ───

    @Test
    fun `回环与局域网判定`() {
        for (lan in listOf(
            "127.0.0.1", "127.5.6.7", "localhost", "foo.localhost", "::1",
            "nas.local", "printer.local",                 // mDNS 链路本地名（RFC 6762）
            "10.0.0.1", "10.255.255.255",
            "172.16.0.1", "172.31.255.255",
            "192.168.0.1", "192.168.31.1",
            "169.254.1.1"
        )) {
            assertTrue("$lan 应判为回环/局域网", WebAppFetch.isLanOrLoopback(lan))
        }
        for (pub in listOf(
            "8.8.8.8", "172.15.0.1", "172.32.0.1",   // 172.16/12 边界外
            "1.1.1.1", "example.com", "192.167.1.1", "193.168.1.1"
        )) {
            assertFalse("$pub 不应判为回环/局域网", WebAppFetch.isLanOrLoopback(pub))
        }
        // 非常规 IP 写法保守拒（前导零/超界/非点分——防 0177.1 这类 SSRF 写法被误判内网）
        assertFalse(WebAppFetch.isLanOrLoopback("010.0.0.1"))
        assertFalse(WebAppFetch.isLanOrLoopback("256.0.0.1"))
        assertFalse(WebAppFetch.isLanOrLoopback("127.1"))
    }

    // ─── check：URL 准入（白名单 + https 强制 + 端口剥离 + userinfo 防绕过） ───

    @Test
    fun `URL 校验放行白名单内 https`() {
        val hosts = listOf("api.example.com", "*.cdn.net")
        assertNull(WebAppFetch.check("https://api.example.com/v1/data?q=1", hosts))
        assertNull(WebAppFetch.check("https://img.cdn.net/a.png", hosts))
        assertNull(WebAppFetch.check("https://cdn.net/a.png", hosts))          // 通含 apex
        // 端口剥离：URL 解析后 host 不含端口
        assertNull(WebAppFetch.check("https://api.example.com:8443/x", hosts))
        // 大小写 + trailing dot 不归一就会误拒/误放
        assertNull(WebAppFetch.check("https://API.Example.COM./x", hosts))
    }

    @Test
    fun `URL 校验拒绝白名单外与非 http 协议`() {
        val hosts = listOf("api.example.com")
        val denied = WebAppFetch.check("https://evil.com/x", hosts)
        assertNotNull(denied)
        assertTrue(denied!!.contains("白名单") && denied.contains("net_hosts"))
        // userinfo 不是绕过面：https://api.example.com@evil.com/ 的 host 是 evil.com
        val ui = WebAppFetch.check("https://api.example.com@evil.com/x", hosts)
        assertNotNull(ui)
        assertTrue(ui!!.contains("evil.com"))
        // userinfo + 尾点组合拳
        assertNotNull(WebAppFetch.check("https://api.example.com.@evil.com/x", hosts))
        // 协议白名单：ftp/file 一律拒
        assertNotNull(WebAppFetch.check("ftp://api.example.com/x", hosts))
        assertNotNull(WebAppFetch.check("file:///etc/passwd", hosts))
        // 空白名单：报写法提示
        val empty = WebAppFetch.check("https://api.example.com/x", emptyList())
        assertNotNull(empty)
        assertTrue(empty!!.contains("net_hosts"))
        // 非法 URL
        assertNotNull(WebAppFetch.check("not a url", hosts))
    }

    @Test
    fun `http 明文仅放行局域网与回环`() {
        val hosts = listOf("192.168.1.10", "*.local", "localhost", "api.example.com", "172.16.5.5")
        assertNull(WebAppFetch.check("http://192.168.1.10:8080/api", hosts))   // 内网 IP + 端口
        assertNull(WebAppFetch.check("http://nas.local/", hosts))              // mDNS 后缀通配
        assertNull(WebAppFetch.check("http://localhost:3000/", hosts))
        val pub = WebAppFetch.check("http://api.example.com/x", hosts)
        assertNotNull(pub)
        assertTrue(pub!!.contains("https"))                                    // 公网 http 拒，提示换 https
        // 172.16/12 边界内放行，边界外拒
        assertNull(WebAppFetch.check("http://172.16.5.5/", hosts))
        val out = WebAppFetch.check("http://172.32.5.5/", listOf("172.32.5.5"))
        assertNotNull(out)
        // 白名单外的内网照样拒（两道门都要过）
        assertNotNull(WebAppFetch.check("http://10.0.0.9/", hosts))
    }
}
