package com.pyassist.engine

import java.io.File

/**
 * 长任务 checkpoint 的 Kotlin 侧存取（主进程续跑判定只读存在性/终态清除；
 * 写入在 :py 进程 pyassist/checkpoint.py（脚本 <scriptId>.json）与 pyext/agentckpt.py
 * （agent 任务 agent_<chainId>.json），两边同路径直读 filesDir，双进程无锁——
 * 写侧原子 replace，读侧存在性判断，最坏读到旧文件也只是多续一段）。
 */
object CheckpointStore {
    /** checkpoint 目录名（filesDir 下）；Python 侧经 env PYASSIST_CHECKPOINT_DIR 获得同路径。 */
    const val DIR_NAME = "checkpoints"

    /** Python 侧取目录的环境变量键（bootstrap.setup 注入）。 */
    const val DIR_ENV = "PYASSIST_CHECKPOINT_DIR"

    /** agent 任务续跑包文件名前缀（agent_<chainId>.json；与 pyext/agentckpt.py FILE_PREFIX 一致）。 */
    const val AGENT_FILE_PREFIX = "agent_"

    fun dir(filesDir: File): File = File(filesDir, DIR_NAME)

    /** 本脚本存在未完成 checkpoint（= 写过 checkpoint 且未 checkpoint_done/未 SUCCESS 自动清除）。 */
    fun hasCheckpoint(filesDir: File, scriptId: Long): Boolean =
        scriptId > 0 && File(dir(filesDir), "$scriptId.json").isFile

    /** 清除 checkpoint（SUCCESS 终态自动清除；段上限/手动停保留，供修复后手动重跑自检续做）。 */
    fun clear(filesDir: File, scriptId: Long) {
        if (scriptId > 0) File(dir(filesDir), "$scriptId.json").delete()
    }

    /**
     * agent 任务（internal:assistant，scriptId≤0 哨兵）存在未完成续跑包。
     * 文件名钉续跑链 id 不钉 logId（段间 logId 会变、链 id 不变）：首段链 id=首段 logId，
     * 续跑段由 extras resume_chain 继承（写入在 :py 进程 pyext/agentckpt.py）。
     */
    fun hasAgentCheckpoint(filesDir: File, chainId: String): Boolean =
        chainId.isNotEmpty() && File(dir(filesDir), "$AGENT_FILE_PREFIX$chainId.json").isFile

    /** 清除 agent 续跑包（SUCCESS 终态兜底；正常路径由 :py 侧 assistant 收尾已删）。 */
    fun clearAgent(filesDir: File, chainId: String) {
        if (chainId.isNotEmpty()) File(dir(filesDir), "$AGENT_FILE_PREFIX$chainId.json").delete()
    }
}
