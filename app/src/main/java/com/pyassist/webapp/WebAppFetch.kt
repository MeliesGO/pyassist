package com.pyassist.webapp

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * WebApp 页面受控网络出口（PyAssist.fetch 的原生侧）：manifest.net_hosts 域名白名单 +
 * "net" 权限双重门，HttpURLConnection 发起请求（原生侧无 CORS）。
 *
 * 安全边界（不可简化）：
 * 1. host 匹配语义与 net_allow 不同：精确 "example.com" 只等于自身；通配 "*.example.com" 覆盖
 *    apex 与全部子域。匹配前归一化（小写/去尾点/去 IPv6 方括号），端口由 URL 解析剥离——
 *    大小写、trailing dot、端口都不是绕过面
 * 2. https 强制；http 仅局域网/回环字面量放行（127/8、10/8、172.16/12、192.168/16、169.254/16、
 *    localhost、::1；只认字面量不做 DNS 解析，防 rebinding 与非常规 IP 写法绕过）
 * 3. 自动重定向关闭，逐跳人工跟随且每跳重新过白名单+协议校验（最多 5 跳）——跳转不是白名单逃逸口
 * 4. 请求/响应体各 10MB 上限；超时默认 30s（1..120 可调）
 */
object WebAppFetch {

    const val MAX_BODY_BYTES = 10 * 1024 * 1024
    const val DEFAULT_TIMEOUT_SEC = 30
    const val MAX_TIMEOUT_SEC = 120
    private const val MAX_REDIRECTS = 5
    private val METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")

    /** 一次请求的结果（body 与 bodyBase64 二选一：能严格 UTF-8 解码给文本，否则给 base64）。 */
    data class Result(
        val status: Int,
        val headers: Map<String, String>,
        val body: String?,
        val bodyBase64: String?,
        val url: String   // 最终 URL（重定向跟随后的落点）
    )

    /** host 归一化：小写 + 去尾部点 + 去 IPv6 方括号（"EXAMPLE.com." 与 "example.com" 同址，不归一就是绕过面）。 */
    fun normalizeHost(host: String): String =
        host.trim().lowercase().trimEnd('.').removePrefix("[").removeSuffix("]")

    /** 白名单匹配（纯函数，单测直调）：条目不带端口/路径；"*." 前缀 = 后缀通配（含 apex 自身）。 */
    fun hostAllowed(host: String, netHosts: List<String>): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty()) return false
        return netHosts.any { raw ->
            val p = normalizeHost(raw)
            if (p.startsWith("*.")) {
                val suffix = p.substring(2)
                suffix.isNotEmpty() && (h == suffix || h.endsWith(".$suffix"))
            } else {
                h == p
            }
        }
    }

    /** 严格 IPv4 字面量解析（只认四位十进制点分，拒前导零/超界——防 0177.1、0x7f.1 这类 SSRF 写法）。 */
    internal fun parseIpv4(host: String): LongArray? {
        val parts = host.split(".")
        if (parts.size != 4) return null
        val out = LongArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p.startsWith("0")) return null   // 前导零 = 非规范写法，保守拒
            val v = p.toLong()
            if (v > 255) return null
            out[i] = v
        }
        return out
    }

    /** 回环/局域网字面量判定（纯函数）：http 明文请求的放行范围。域名一律 false（不解析 DNS），
     *  唯一例外是 .local 后缀——mDNS 名字按标准（RFC 6762）只在链路本地解析，等价局域网。 */
    fun isLanOrLoopback(host: String): Boolean {
        val h = normalizeHost(host)
        if (h == "localhost" || h.endsWith(".localhost") || h == "::1" || h.endsWith(".local")) return true
        val ip = parseIpv4(h) ?: return false
        return when {
            ip[0] == 127L -> true                                    // 回环 127/8
            ip[0] == 10L -> true                                     // 私网 10/8
            ip[0] == 172L && ip[1] in 16..31 -> true                 // 私网 172.16/12
            ip[0] == 192L && ip[1] == 168L -> true                   // 私网 192.168/16
            ip[0] == 169L && ip[1] == 254L -> true                   // 链路本地 169.254/16
            ip[0] == 0L -> true                                      // 0.0.0.0 本机
            else -> false
        }
    }

    /**
     * URL 准入校验（纯函数，单测直调）：返回 null = 放行，否则中文错误（可直接回给页面）。
     * 每一跳重定向都重新过本校验。
     */
    fun check(url: String, netHosts: List<String>): String? {
        val u = try {
            URL(url)
        } catch (_: Exception) {
            return "非法 URL：$url"
        }
        val scheme = u.protocol?.lowercase() ?: ""
        if (scheme != "https" && scheme != "http") {
            return "仅支持 http/https 请求（收到 $scheme）"
        }
        val host = u.host ?: ""
        if (host.isBlank()) return "URL 缺少主机名：$url"
        if (netHosts.isEmpty()) {
            return "页面无可用网络白名单：manifest.json 需配置 \"net_hosts\": [\"${normalizeHost(host)}\"] 并声明 \"net\" 权限"
        }
        if (!hostAllowed(host, netHosts)) {
            return "域名不在白名单：${normalizeHost(host)}（manifest.json 的 net_hosts 加 \"${normalizeHost(host)}\" 或后缀通配）"
        }
        if (scheme == "http" && !isLanOrLoopback(host)) {
            return "http 明文仅允许局域网/回环地址，公网请用 https：${normalizeHost(host)}"
        }
        return null
    }

    /**
     * 执行请求（IO 线程调用，阻塞）：逐跳人工跟随重定向（每跳重新 check），体上限 10MB。
     * 失败抛 [FetchError]（message 为可直接回页面的中文）。
     */
    fun execute(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        timeoutSec: Int,
        netHosts: List<String>,
        binary: Boolean = false
    ): Result {
        val m = method.uppercase()
        if (m !in METHODS) throw FetchError("不支持的 HTTP 方法：$method")
        if (body != null && (m == "GET" || m == "HEAD")) throw FetchError("$m 请求不能带 body")
        if (body != null && body.size > MAX_BODY_BYTES) throw FetchError("请求体超 10MB 上限")
        val timeoutMs = timeoutSec.coerceIn(1, MAX_TIMEOUT_SEC) * 1000

        var cur = url
        var curMethod = m
        var curBody = body
        var hops = 0
        while (true) {
            check(cur, netHosts)?.let { throw FetchError(it) }
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false   // 自动跟随会绕过逐跳校验，必须人工跟
                requestMethod = curMethod
                // 覆盖 WebView 环境默认 UA，表明身份（服务端可按需区别对待）
                setRequestProperty("User-Agent", "PyAssist-WebApp/1.0")
            }
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            try {
                if (curBody != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(curBody) }
                }
                val status = conn.responseCode
                if (status in 300..399 && status != 304) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        if (++hops > MAX_REDIRECTS) throw FetchError("重定向超 $MAX_REDIRECTS 跳上限")
                        val next = try {
                            URL(URL(cur), loc).toString()   // 相对 Location 按当前 URL 解析
                        } catch (_: Exception) {
                            throw FetchError("非法重定向地址：$loc")
                        }
                        // 301/302/303 语义转 GET（丢 body）；307/308 保持方法与体
                        if (status == 301 || status == 302 || status == 303) {
                            curMethod = "GET"
                            curBody = null
                        }
                        cur = next
                        continue
                    }
                }
                val stream = if (status >= 400) conn.errorStream else conn.inputStream
                val bytes = readCapped(stream, MAX_BODY_BYTES)
                    ?: throw FetchError("响应体超 10MB 上限")
                val respHeaders = LinkedHashMap<String, String>()
                conn.headerFields?.forEach { (k, vs) ->
                    if (k != null && vs != null && respHeaders.size < 64) {
                        respHeaders[k.lowercase()] = vs.joinToString(", ")
                    }
                }
                if (binary) {
                    return Result(status, respHeaders, null, b64(bytes), cur)
                }
                val text = decodeUtf8Strict(bytes)
                return if (text != null) {
                    Result(status, respHeaders, text, null, cur)
                } else {
                    Result(status, respHeaders, null, b64(bytes), cur)   // 二进制 → base64
                }
            } catch (e: FetchError) {
                throw e
            } catch (e: java.net.SocketTimeoutException) {
                throw FetchError("请求超时（${timeoutMs / 1000}s）：${normalizeHost(URL(cur).host ?: cur)}")
            } catch (e: Exception) {
                throw FetchError("请求失败：${e.javaClass.simpleName}: ${e.message}")
            } finally {
                conn.disconnect()
            }
        }
    }

    /** 失败载体：message 即页面可读错误。 */
    class FetchError(message: String) : Exception(message)

    /** 上限读取：读超 max 返回 null（响应大小不可信，按实际读到的计）。 */
    private fun readCapped(input: java.io.InputStream?, max: Int): ByteArray? {
        if (input == null) return ByteArray(0)
        input.use {
            val out = ByteArrayOutputStream(minOf(max, 64 * 1024))
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > max) return null
            }
            return out.toByteArray()
        }
    }

    /** 严格 UTF-8 解码：有任何坏序列返回 null（调用方转 base64），不做替换字符猜测。 */
    internal fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        null
    }

    /** android.util.Base64（API 8+，本地单测不打这条路径——execute 属网络面，纯逻辑测试见 check/hostAllowed）。 */
    private fun b64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
}
