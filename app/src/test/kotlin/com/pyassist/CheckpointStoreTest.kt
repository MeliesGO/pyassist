package com.pyassist

import com.pyassist.engine.CheckpointStore
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * CheckpointStore 存取用例（向量 tools/tests/vectors/resume_chain.json）：
 * 脚本 checkpoint（<scriptId>.json）+ agent 任务续跑包（agent_<chainId>.json，internal:assistant 通道）。
 */
class CheckpointStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dirOf(filesDir: java.io.File) = CheckpointStore.dir(filesDir).apply { mkdirs() }

    @Test
    fun `script checkpoint keyed by positive scriptId`() {
        val filesDir = tmp.newFolder("files")
        dirOf(filesDir)  // 建仓
        assertFalse(CheckpointStore.hasCheckpoint(filesDir, 7))
        File(dirOf(filesDir), "7.json").writeText("{}")
        assertTrue(CheckpointStore.hasCheckpoint(filesDir, 7))
        CheckpointStore.clear(filesDir, 7)
        assertFalse(CheckpointStore.hasCheckpoint(filesDir, 7))
        // scriptId≤0（internal: 哨兵通道）永不命中脚本槽位
        assertFalse(CheckpointStore.hasCheckpoint(filesDir, 0))
        CheckpointStore.clear(filesDir, 0)   // 不炸
    }

    @Test
    fun `agent checkpoint keyed by chain id`() {
        val filesDir = tmp.newFolder("files")
        dirOf(filesDir)  // 建仓
        // 首段链 id = 首段 logId 字符串（段间 logId 变、链 id 不变，文件名钉链 id）
        assertFalse(CheckpointStore.hasAgentCheckpoint(filesDir, "4242"))
        File(dirOf(filesDir), "${CheckpointStore.AGENT_FILE_PREFIX}4242.json").writeText("{}")
        assertTrue(CheckpointStore.hasAgentCheckpoint(filesDir, "4242"))
        // 换段后新 logId 不命中，链 id 命中（续跑段凭 resume_chain 找包）
        assertFalse(CheckpointStore.hasAgentCheckpoint(filesDir, "8888"))
        CheckpointStore.clearAgent(filesDir, "4242")
        assertFalse(CheckpointStore.hasAgentCheckpoint(filesDir, "4242"))
        CheckpointStore.clearAgent(filesDir, "")   // 空链 id 不炸
    }

    @Test
    fun `agent and script namespaces do not collide`() {
        val filesDir = tmp.newFolder("files")
        dirOf(filesDir)  // 建仓
        // agent_4242.json 不应被脚本槽位 4242 命中，反之亦然
        File(dirOf(filesDir), "${CheckpointStore.AGENT_FILE_PREFIX}4242.json").writeText("{}")
        assertFalse(CheckpointStore.hasCheckpoint(filesDir, 4242))
        File(dirOf(filesDir), "4242.json").writeText("{}")
        assertTrue(CheckpointStore.hasCheckpoint(filesDir, 4242))
        assertTrue(CheckpointStore.hasAgentCheckpoint(filesDir, "4242"))
    }
}
