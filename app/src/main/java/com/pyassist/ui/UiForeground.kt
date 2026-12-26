package com.pyassist.ui

import android.content.Context
import java.io.File

/**
 * 跨进程 UI 前台标记（filesDir 文件）。
 * 主进程 MainActivity onStart/onStop 写，:py 进程 ChatApi 读——
 * 静态 startedActivities 只在主进程可靠，:py 里恒为 0 会把前台误判成后台。
 */
object UiForeground {

    private const val FILE_NAME = "ui_foreground.marker"

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    /** 主进程调用：true=进前台，false=退后台。写失败静默（判定退化为「非前台」，倾向发通知）。 */
    fun mark(ctx: Context, active: Boolean) {
        try {
            if (active) file(ctx).writeText("1") else file(ctx).delete()
        } catch (_: Exception) {
        }
    }

    /** 任意进程可读：UI 是否在前台。读失败按非前台（倾向发通知）。 */
    fun isForeground(ctx: Context): Boolean = try {
        file(ctx).exists()
    } catch (_: Exception) {
        false
    }
}
