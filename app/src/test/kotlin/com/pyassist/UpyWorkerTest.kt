package com.pyassist

import com.pyassist.data.UpyWorkerCore
import com.pyassist.webide.EnsureGate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** upy worker（Ubuntu 常驻 Python + 本地 embedding）纯逻辑用例：常量护栏 / 脚本安装判定 / EnsureGate 生命周期语义。 */
class UpyWorkerTest {

    private fun assetScript(): String {
        val root = File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")
        val f = File(root, UpyWorkerCore.WORKER_ASSET)
        assertTrue("找不到 worker 脚本 assets：${f.path}", f.isFile)
        return f.readText()
    }

    @Test
    fun `模型下载常量 钉死 hf-mirror 实证值`() {
        // 2026-09-17 实证：Xenova/bge-small-zh-v1.5（BAAI 官方仓无 onnx 文件，Xenova 导出单文件无外部 data）
        assertEquals(
            "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model.onnx",
            UpyWorkerCore.MODEL_URL
        )
        assertEquals(94851877L, UpyWorkerCore.MODEL_SIZE)      // x-linked-size 实证
        assertEquals("model.onnx", UpyWorkerCore.MODEL_FILE)
        assertEquals(
            "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/tokenizer.json",
            UpyWorkerCore.TOKENIZER_URL
        )
        assertEquals(439125L, UpyWorkerCore.TOKENIZER_SIZE)
        assertEquals("tokenizer.json", UpyWorkerCore.TOKENIZER_FILE)
        assertEquals("root/models/bge-small-zh-v1.5", UpyWorkerCore.MODEL_DIR_REL)
        assertEquals(512, UpyWorkerCore.LOCAL_EMBED_DIMS)      // bge-small-zh hidden=512
        assertEquals(
            "pip3 install --break-system-packages onnxruntime",
            UpyWorkerCore.ONNX_INSTALL_CMD
        )
    }

    @Test
    fun `worker 进程常量 端口 8899 启动命令钉死`() {
        assertEquals(8899, UpyWorkerCore.WORKER_PORT)
        assertEquals("http://127.0.0.1:8899/health", UpyWorkerCore.HEALTH_URL)
        assertEquals("python3 /root/upy_worker.py", UpyWorkerCore.WORKER_START_CMD)
        assertEquals("root/upy_worker.py", UpyWorkerCore.WORKER_SCRIPT_REL)
        assertEquals("upy/upy_worker.py", UpyWorkerCore.WORKER_ASSET)
        assertEquals(30_000L, UpyWorkerCore.HEALTH_BUDGET_MS)
    }

    @Test
    fun `worker 脚本护栏 协议关键面钉死`() {
        val s = assetScript()
        // 协议端点与端口（双端契约：pyext.upy 与 Kotlin 共用 8899）
        assertTrue(s.contains("\"UPY_PORT\", \"8899\""))
        assertTrue(s.contains("\"/call\""))
        assertTrue(s.contains("\"/health\""))
        // 调用形态：code（eval/exec）+ func（getattr 命名空间）
        assertTrue(s.contains("\"code\" in body"))
        assertTrue(s.contains("\"func\" in body"))
        // 不可序列化兜底（repr 截断 + ok:false）
        assertTrue(s.contains("结果不可 JSON 序列化"))
        // 预置 embed：懒载 onnxruntime + CLS pooling + L2 归一 + 批量上限 64 + 截断 512
        assertTrue(s.contains("def embed(texts):"))
        assertTrue(s.contains("import onnxruntime as ort"))
        assertTrue(s.contains("last_hidden[:, 0, :]"))
        assertTrue(s.contains("MAX_BATCH = 64"))
        assertTrue(s.contains("MAX_SEQ = 512"))
        // 日志降噪：只走 stderr
        assertTrue(s.contains("file=sys.stderr"))
    }

    @Test
    fun `脚本安装判定 内容漂移才重写`() {
        assertTrue(UpyWorkerCore.needsScriptWrite(null, "x"))        // 缺失 → 写
        assertTrue(UpyWorkerCore.needsScriptWrite("old", "new"))     // 漂移 → 重写（App 升级带新版）
        assertFalse(UpyWorkerCore.needsScriptWrite("same", "same"))  // 一致 → 跳过
    }

    @Test
    fun `EnsureGate ensure 幂等 并发只造一次`() = runTest {
        var created = 0
        val gate = EnsureGate<String, Int>(alive = { it > 0 })
        val a = gate.ensure("upy") { created++; 1 }
        val b = gate.ensure("upy") { created++; 2 }
        assertEquals(1, a)
        assertEquals(1, b)
        assertEquals(1, created)   // factory 只放一次
    }

    @Test
    fun `EnsureGate 死亡重起 alive=false 清尸体重放`() = runTest {
        var created = 0
        val gate = EnsureGate<String, Int>(alive = { false })   // 值恒不活 → 每次 ensure 重造
        assertEquals(1, gate.ensure("upy") { created++; 1 })
        assertEquals(2, gate.ensure("upy") { created++; 2 })
        assertEquals(2, created)
        // 对照：活值缓存后不再重造
        val gate2 = EnsureGate<String, Int>(alive = { true })
        assertEquals(9, gate2.ensure("upy") { 9 })
        assertEquals(9, gate2.ensure("upy") { 10 })
    }

    @Test
    fun `EnsureGate factory 失败不缓存 下次重试`() = runTest {
        var attempts = 0
        val gate = EnsureGate<String, Int>(alive = { true })
        assertNull(gate.ensure("upy") { attempts++; null })
        assertEquals(9, gate.ensure("upy") { attempts++; 9 })
        assertEquals(2, attempts)
        assertEquals(9, gate.peek("upy"))
        assertEquals(9, gate.remove("upy"))
        assertNull(gate.peek("upy"))
    }
}
