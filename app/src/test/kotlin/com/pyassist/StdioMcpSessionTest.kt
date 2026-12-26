package com.pyassist

import com.pyassist.webide.StdioMcpSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * StdioMcpSession（MCP stdio 行分帧会话）用例：PipedStreams 模拟被托管进程，
 * 覆盖行分帧（拆包/粘连）、id 回配（通知/噪声行跳过）、超时与迟到响应不串台、
 * 进程死亡（挂起请求失败、后续请求立即 null、onDead 回调）、通知只写不等。
 */
class StdioMcpSessionTest {

    /** 测试线束：session 的 stdin/stdout 各接一根管道，测试线程扮演"被托管进程"。 */
    private class Harness(onDead: () -> Unit = {}) {
        private val serverReads = PipedInputStream()          // session 写 → 假进程读
        private val sessionStdin = PipedOutputStream(serverReads)
        private val sessionStdout = PipedInputStream()        // 假进程写 → session 读
        val serverWrites = PipedOutputStream(sessionStdout)

        val session = StdioMcpSession(sessionStdin, sessionStdout, null, onDead)

        /** 假进程收到的请求行队列。 */
        val received = LinkedBlockingQueue<String>()

        init {
            Thread {
                runCatching {
                    serverReads.bufferedReader().forEachLine { received.put(it) }
                }
            }.apply { isDaemon = true; name = "fake-mcp-server" }.start()
        }

        /** 假进程侧原样写字节（可拆包/粘连）。 */
        fun writeRaw(text: String) {
            serverWrites.write(text.toByteArray())
            serverWrites.flush()
        }

        fun nextRequest(): String =
            received.poll(3, TimeUnit.SECONDS) ?: error("假进程没等到请求行")
    }

    @Test
    fun `行分帧 拆包与粘连都能回配响应`() = runBlocking {
        val h = Harness()
        // 拆包：响应分两次写，中间 flush
        val r1 = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""", "1", 3000) }
        assertEquals("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""", h.nextRequest())
        val full = """{"jsonrpc":"2.0","id":1,"result":{"ok":1}}"""
        h.writeRaw(full.substring(0, 15))
        Thread.sleep(80)
        h.writeRaw(full.substring(15) + "\n")
        assertEquals(full, r1.await())
        // 粘连：响应行与噪声尾随行一次写出
        val r2 = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", "2", 3000) }
        h.nextRequest()
        val resp2 = """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""
        h.writeRaw(resp2 + "\nnpm warn some noise\n")
        assertEquals(resp2, r2.await())
        h.session.close()
    }

    @Test
    fun `id 回配 服务端通知行跳过`() = runBlocking {
        val h = Harness()
        val r = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":7,"method":"tools/call"}""", "7", 3000) }
        h.nextRequest()
        // 通知（有 method）与别人的响应（别的 id）都不该截胡
        h.writeRaw("""{"jsonrpc":"2.0","method":"notifications/progress","params":{"p":1}}""" + "\n")
        h.writeRaw("""{"jsonrpc":"2.0","id":99,"result":{}}""" + "\n")
        val resp = """{"jsonrpc":"2.0","id":7,"result":{"content":[]}}"""
        h.writeRaw(resp + "\n")
        assertEquals(resp, r.await())
        h.session.close()
    }

    @Test
    fun `超时 返回 null 且迟到响应不串台`() = runBlocking {
        val h = Harness()
        // id=1 不应答 → 300ms 超时 null
        val r1 = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":1,"method":"x"}""", "1", 300) }
        h.nextRequest()
        assertNull(r1.await())
        assertTrue(h.session.alive)   // 超时不是死亡
        // id=2 正常应答，但先混入 id=1 的迟到响应 → 必须拿到自己的
        val r2 = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":2,"method":"x"}""", "2", 3000) }
        h.nextRequest()
        val resp2 = """{"jsonrpc":"2.0","id":2,"result":{}}"""
        h.writeRaw("""{"jsonrpc":"2.0","id":1,"result":{"late":true}}""" + "\n" + resp2 + "\n")
        assertEquals(resp2, r2.await())
        h.session.close()
    }

    @Test
    fun `进程死亡 挂起请求失败 后续请求立即 null onDead 回调`() = runBlocking {
        val latch = CountDownLatch(1)
        val h = Harness(onDead = { latch.countDown() })
        val r1 = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":1,"method":"x"}""", "1", 10_000) }
        h.nextRequest()
        h.serverWrites.close()   // 进程退出 = stdout EOF
        assertNull(r1.await())   // 挂起请求被失败
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertFalse(h.session.alive)
        // 后续请求不再写管道，立即 null
        assertNull(h.session.request("""{"jsonrpc":"2.0","id":2,"method":"x"}""", "2", 1000))
    }

    @Test
    fun `通知 只写不等响应 会话保持存活`() = runBlocking {
        val h = Harness()
        h.session.notify("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", h.nextRequest())
        assertTrue(h.session.alive)
        // 通知之后的正常请求不受干扰
        val r = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":3,"method":"ping"}""", "3", 3000) }
        h.nextRequest()
        val resp = """{"jsonrpc":"2.0","id":3,"result":{}}"""
        h.writeRaw(resp + "\n")
        assertEquals(resp, r.await())
        h.session.close()
    }

    @Test
    fun `非 JSON 噪声行丢弃不误配`() = runBlocking {
        val h = Harness()
        val r = async(Dispatchers.IO) { h.session.request("""{"jsonrpc":"2.0","id":5,"method":"x"}""", "5", 3000) }
        h.nextRequest()
        val resp = """{"jsonrpc":"2.0","id":5,"result":{}}"""
        h.writeRaw("npm notice\n> package@1.0.0 start\n" + resp + "\n")
        assertEquals(resp, r.await())
        h.session.close()
    }
}
