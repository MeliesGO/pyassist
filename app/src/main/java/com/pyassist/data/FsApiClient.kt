package com.pyassist.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 远程设备 /api/fs 系列 HTTP 客户端（远程文件页/文件预览页共用）：
 * 统一端口探测（按 host 缓存，可 invalidate 重探测）、请求构造、流式上传/下载与错误分类。
 * 所有方法均为阻塞调用，调用方须自行切到 Dispatchers.IO。
 */
object FsApiClient {

    /** /api/fs 请求失败：httpCode>0 为服务端 HTTP 状态码；httpCode=0 为网络层失败（断网/拒绝连接/超时）。 */
    class FsApiException(val httpCode: Int, message: String) : Exception(message)

    /** 目录项（/api/fs/list 返回的一行）。 */
    data class FsEntry(val name: String, val size: Long, val isDir: Boolean, val mtime: Long)

    /** 目录列举结果；ok=false 时 error 为原因。 */
    data class FsListResult(val ok: Boolean, val path: String, val files: List<FsEntry>, val error: String)

    private val portCache = ConcurrentHashMap<String, String>()

    /** 地址已带显式端口则原样使用，否则补默认 8765。 */
    private fun hostWithPort(address: String) =
        if (':' in address && address.substringAfterLast(':', "").all { it.isDigit() }) address else "$address:8765"

    /**
     * 探测可用 host:port（候选：显式地址 → 裸 host:8765 → 裸 host:8766），
     * 以 GET /api/fs/list?path=/ 返回 200 为准；成功结果按 host 缓存，全部失败不缓存、返回第一候选。
     */
    fun resolveAddr(host: String, token: String): String {
        portCache[host]?.let { return it }
        val bh = host.substringBefore(':')
        val cands = mutableListOf(hostWithPort(host))
        if ("$bh:8765" !in cands) cands.add("$bh:8765")
        if ("$bh:8766" !in cands) cands.add("$bh:8766")
        for (a in cands) {
            try {
                val c = (URL("http://$a/api/fs/list?path=%2F").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 2000; readTimeout = 3000
                    if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
                }
                val code = c.responseCode; c.disconnect()
                if (code == 200) { portCache[host] = a; return a }
            } catch (_: Throwable) {}
        }
        return cands.first()
    }

    /** 清除某 host 的探测缓存（端口变更/缓存失效后调用，下次请求重新探测）。 */
    fun invalidate(host: String) { portCache.remove(host) }

    /** 构造 /api/fs/download 完整 URL（ExoPlayer 等外部播放器用，认证头由播放器侧加）。 */
    fun downloadUrl(host: String, token: String, path: String): String =
        "http://${resolveAddr(host, token)}/api/fs/download?path=${enc(path)}"

    /** 列举目录；HTTP 非 200 或业务 ok=false 时以 FsListResult.error 返回原因，网络异常向外抛。 */
    fun list(host: String, token: String, path: String): FsListResult {
        val c = open(host, token, "/api/fs/list?path=${enc(path)}")
        try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code != 200) return FsListResult(false, path, emptyList(), "HTTP $code")
            val j = JSONObject(body)
            if (!j.optBoolean("ok")) return FsListResult(false, path, emptyList(), j.optString("error"))
            val arr = j.optJSONArray("files") ?: JSONArray()
            val l = mutableListOf<FsEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                l.add(FsEntry(o.optString("name"), o.optLong("size", 0), o.optBoolean("is_dir", false), o.optLong("mtime", 0)))
            }
            return FsListResult(true, j.optString("path", path), l, "")
        } finally { c.disconnect() }
    }

    /** 文件详情；任何失败（含网络/非 200）返回 null。 */
    fun info(host: String, token: String, path: String): JSONObject? {
        val c = open(host, token, "/api/fs/info?path=${enc(path)}")
        return try {
            val code = c.responseCode
            val body = c.inputStream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 200) JSONObject(body) else null
        } catch (_: Throwable) { null } finally { c.disconnect() }
    }

    /** 拉取文件全部字节；失败抛 FsApiException（区分网络/超时/HTTP 状态码）。 */
    fun getBytes(host: String, token: String, path: String): ByteArray {
        val c = open(host, token, "/api/fs/download?path=${enc(path)}", connectTimeout = 10000, readTimeout = 120000)
        return guarded(c) {
            val code = it.responseCode
            if (code != 200) throw FsApiException(code, httpError(code))
            it.inputStream.use { ins -> ins.readBytes() }
        }
    }

    /** 流式下载到 output（带进度回调 dl/total，total 取 Content-Length 可能为 -1）；失败抛 FsApiException。 */
    fun download(host: String, token: String, path: String, output: OutputStream, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val c = open(host, token, "/api/fs/download?path=${enc(path)}", connectTimeout = 10000, readTimeout = 120000)
        c.useCaches = false
        guarded(c) {
            val code = it.responseCode
            if (code != 200) throw FsApiException(code, httpError(code))
            val total = it.contentLengthLong
            it.inputStream.use { ins ->
                output.use { out ->
                    val buf = ByteArray(8192); var dl = 0L
                    while (true) { val n = ins.read(buf); if (n == -1) break; out.write(buf, 0, n); dl += n; onProgress(dl, total) }
                }
            }
        }
    }

    /** JSON POST（delete/rename/mkdir/move 等），返回是否 2xx；网络异常向外抛。 */
    fun post(host: String, token: String, endpoint: String, body: JSONObject): Boolean {
        val c = open(host, token, endpoint, method = "POST")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        return try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            c.responseCode in 200..299
        } finally { c.disconnect() }
    }

    /**
     * 流式上传：body 为 input 原始字节流（octet-stream），length>=0 用定长模式、否则分块；
     * 返回是否 2xx，网络异常向外抛。调用方负责关闭 input。
     */
    fun upload(host: String, token: String, path: String, input: InputStream, length: Long): Boolean {
        val c = open(host, token, "/api/fs/upload?path=${enc(path)}", method = "POST", connectTimeout = 10000, readTimeout = 120000)
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        if (length >= 0) c.setFixedLengthStreamingMode(length) else c.setChunkedStreamingMode(64 * 1024)
        return try {
            c.outputStream.use { input.copyTo(it) }
            c.responseCode in 200..299
        } finally { c.disconnect() }
    }

    // ---------- 内部 ----------

    private fun enc(path: String) = URLEncoder.encode(path, "UTF-8")

    private fun open(host: String, token: String, pathAndQuery: String, method: String = "GET", connectTimeout: Int = 5000, readTimeout: Int = 10000): HttpURLConnection {
        val a = resolveAddr(host, token)
        return (URL("http://$a$pathAndQuery").openConnection() as HttpURLConnection).apply {
            requestMethod = method; this.connectTimeout = connectTimeout; this.readTimeout = readTimeout
            if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
        }
    }

    /** 统一异常分类与连接释放：FsApiException 透传，超时/IO 异常包装为 httpCode=0 的 FsApiException。 */
    private fun <T> guarded(c: HttpURLConnection, block: (HttpURLConnection) -> T): T {
        try { return block(c) }
        catch (e: FsApiException) { throw e }
        catch (e: SocketTimeoutException) { throw FsApiException(0, "网络超时: ${e.message ?: "连接或读取超时"}") }
        catch (e: IOException) { throw FsApiException(0, "网络异常: ${e.message ?: e.javaClass.simpleName}") }
        finally { c.disconnect() }
    }

    private fun httpError(code: Int) = when (code) {
        404 -> "HTTP 404: 文件不存在或路径不可访问"
        401, 403 -> "HTTP $code: 认证失败或无权限"
        in 500..599 -> "HTTP $code: 服务端错误"
        else -> "HTTP $code"
    }
}
