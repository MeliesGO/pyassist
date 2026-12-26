package com.pyassist.api

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Python→Kotlin：剪贴板读写。ClipboardManager 在部分 ROM 要求主线程调用，故 get/set 均切主线程并阻塞等结果。
 *  P1 权限沙箱：get/set 首行闸 `clipboard`（拒绝抛 PermissionDeniedException）。 */
class ClipboardApi(private val ctx: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Python→Kotlin：读剪贴板。运行在执行线程，主线程取值后阻塞返回；永远返回非 null。 */
    fun get(): String {
        PermissionGate.check("clipboard")
        if (Looper.myLooper() == Looper.getMainLooper()) return readClipboard()
        val result = AtomicReference("")
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                result.set(readClipboard())
            } finally {
                latch.countDown()
            }
        }
        latch.await(TIMEOUT_S, TimeUnit.SECONDS)
        return result.get()
    }

    /** Python→Kotlin：写剪贴板。运行在执行线程，切主线程执行并阻塞至完成。 */
    fun set(text: String) {
        PermissionGate.check("clipboard")
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeClipboard(text)
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                writeClipboard(text)
            } finally {
                latch.countDown()
            }
        }
        latch.await(TIMEOUT_S, TimeUnit.SECONDS)
    }

    private fun readClipboard(): String = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
    } catch (t: Throwable) {
        Log.w(TAG, "读剪贴板失败", t)
        ""
    }

    private fun writeClipboard(text: String) {
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("pyassist", text))
        } catch (t: Throwable) {
            Log.w(TAG, "写剪贴板失败", t)
        }
    }

    companion object {
        private const val TAG = "ClipboardApi"
        private const val TIMEOUT_S = 3L
    }
}
