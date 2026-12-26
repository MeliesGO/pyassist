package com.pyassist.webapp

import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * :py 进程 WebView 数据目录隔离守卫（py_preview 后缀，进程内全局只设一次）：
 * setDataDirectorySuffix 在任何 WebView 初始化后调用会炸，多调用方必须共享同一道闸——
 * 离屏预览（WebAppPreview）与 agent 工作区 JS 试跑（AgentApi.runJsFile → JsRunner）共用。
 * 背景见 AGENTS.md WebView 进程纪律（2026-09-09 真机事故：:py 用默认目录建 WebView 后主进程全 FATAL）。
 */
object PyWebViewEnv {

    private val done = AtomicBoolean(false)

    /** 确保 :py 的 WebView 数据目录后缀已设（重复调用零操作；被抢先初始化过时静默——调用方自行兜异常）。 */
    fun ensure() {
        if (done.compareAndSet(false, true)) {
            runCatching { WebView.setDataDirectorySuffix("py_preview") }
        }
    }
}
