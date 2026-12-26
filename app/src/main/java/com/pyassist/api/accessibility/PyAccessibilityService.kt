package com.pyassist.api.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * PyAssist 无障碍服务（Step 12）：读取屏幕文字/节点坐标、模拟点击、全局返回/桌面。
 * 个人时光机：TYPE_WINDOW_CONTENT_CHANGED 事件尾沿防抖采集可见文本 → dspace「screen」
 * 空间（总开关/黑名单/留存天数见 data/TimeMachineStore，索引归 timeline/TimeMachineIndexer）。
 *
 * 运行在 :py 进程（与 PythonService 同进程，见 Manifest），因此 companion 的 instance
 * 能被同进程的 PyAssistBridge.accessibility 直接访问。各能力方法都可能被 Python
 * 执行线程调用，AccessibilityService 的这些 API 允许在非主线程调用。
 */
class PyAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        // 录制器：落定未点的去抖/合并任务并收官 meta（RecordingController 内部静默容错）
        RecordingController.flush()
        // 时光机：丢弃未点火的尾沿防抖任务（已入采集线程的靠 rootInActiveWindow 空转安全退出）
        tmPending?.let { tmHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    /** 上次前台包名（app_foreground 事件去抖：同包连续事件只发一次）。 */
    @Volatile
    private var lastForegroundPkg: String? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 「教一遍就会」录制器分流（RecordingController）：先查状态文件，非录制中零开销返回，与下方分支互不影响
        RecordingController.onEvent(this, event)
        // 个人时光机：CONTENT_CHANGED → 尾沿防抖采集可见文本（独立分支，不动下方 app_foreground）
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            onTimeMachineEvent(event)
            return
        }
        // Step 27：前台 App 切换 → app_foreground 事件（extras 带 package，触发器按包名过滤）。
        // 注意依赖 :py 引擎服务与本服务同时存活；对话框/键盘弹起也走该事件，靠同包去抖收敛
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg.isBlank() || pkg == lastForegroundPkg) return
        lastForegroundPkg = pkg
        com.pyassist.trigger.event.EventTriggerDispatcher.dispatch(
            this, com.pyassist.trigger.event.EventConfig.APP_FOREGROUND,
            mapOf("package" to pkg)
        )
    }

    override fun onInterrupt() {
        // 无持续操作，无需处理
    }

    // ─── 个人时光机采集（CONTENT_CHANGED 分支）───

    /** 尾沿防抖 Handler（:py 进程主线程，onAccessibilityEvent 同线程）。 */
    private val tmHandler = Handler(android.os.Looper.getMainLooper())

    /** 尾沿防抖待执行任务（新事件/换包即取消重计；仅主线程读写）。 */
    private var tmPending: Runnable? = null

    /** 采集线程（单线程 executor：节点遍历 + SQLite 写入不占无障碍回调线程）。 */
    private val tmExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "tm-capture").apply { isDaemon = true }
    }

    /** 每包上次成功采集时刻（最小间隔 20s 判定）；内存态，进程重启重采一轮可接受。 */
    private val tmLastCaptureMs = HashMap<String, Long>()

    /** 每包上次采集内容 hash（同内容去重）；仅采集线程读写。 */
    private val tmLastHash = HashMap<String, String>()

    /**
     * 时光机事件入口：总开关关 / 黑名单命中直接丢（判定走 TimeMachineStore）；
     * 否则重置尾沿防抖——同包 2.5s 无新 CONTENT_CHANGED 事件才真正采集
     * （Handler postDelayed + 换包即取消上个任务）。
     */
    private fun onTimeMachineEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val store = com.pyassist.data.TimeMachineStore.get(this)
        if (!store.isEnabled() || store.isBlacklisted(pkg)) return
        tmPending?.let { tmHandler.removeCallbacks(it) }
        val task = Runnable { tmExecutor.execute { captureTimeMachineScreen(pkg) } }
        tmPending = task
        tmHandler.postDelayed(task, TM_DEBOUNCE_MS)
    }

    /**
     * 时光机采集（采集线程执行）：每包最小间隔 20s → 遍历节点树取可见文本（跳过
     * isPassword 密码框）排重拼接截 2000 字符，为空丢弃 → MD5(pkg+text) 与上次同包
     * hash 相同丢弃 → 落 dspace「screen」空间（行 JSON：pkg/text/hash）。
     * 全链尽力而为：写失败只丢本条（hash/时刻只在写成功后记账，下轮自然重试）。
     */
    private fun captureTimeMachineScreen(eventPkg: String) {
        val now = System.currentTimeMillis()
        val lastEvent = tmLastCaptureMs[eventPkg]
        if (lastEvent != null && now - lastEvent < TM_MIN_INTERVAL_MS) return
        val root = rootInActiveWindow ?: return
        // 尾沿窗口内前台可能已切走：以根节点实际包名为准记账；切到黑名单包则整条丢弃（隐私兜底）
        val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: eventPkg
        val store = com.pyassist.data.TimeMachineStore.get(this)
        if (!store.isEnabled() || store.isBlacklisted(pkg)) return
        val last = tmLastCaptureMs[pkg]
        if (last != null && now - last < TM_MIN_INTERVAL_MS) return
        val text = collectVisibleText(root) ?: return
        val hash = tmMd5Hex16(pkg + text)
        if (tmLastHash[pkg] == hash) return
        val ok = com.pyassist.data.DataSpaceWriter.append(
            this, "screen",
            org.json.JSONObject().put("pkg", pkg).put("text", text).put("hash", hash),
            now
        )
        if (ok) {
            tmLastCaptureMs[pkg] = now
            tmLastHash[pkg] = hash
        }
    }

    /**
     * 时光机文本提取：遍历活动窗口节点树收集 text 非空节点（跳过 isPassword 密码框
     * 节点自身文本——readScreenText 不过滤，本分支专用），按出现顺序排重后 "\n"
     * 拼接，截到 2000 字符；空结果返回 null（本条丢弃）。
     */
    private fun collectVisibleText(root: AccessibilityNodeInfo): String? {
        val seen = LinkedHashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (!node.isPassword) {
                val text = node.text?.toString()?.trim()
                if (!text.isNullOrEmpty()) seen.add(text)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        if (seen.isEmpty()) return null
        return seen.joinToString("\n").take(TM_MAX_TEXT_LEN)
    }

    /** 采集行 hash（与 Python 侧契约钉死）：MD5(pkg+text) 十六进制前 16 位。 */
    private fun tmMd5Hex16(s: String): String {
        val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：遍历活动窗口节点树，收集 text 非空节点的文本。 */
    fun readScreenText(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val result = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim()
            if (!text.isNullOrEmpty()) result.add(text)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return result
    }

    /**
     * Kotlin 内部（被 AccessibilityApi 转发）：遍历活动窗口节点树，收集 text 非空节点的
     * 文本与屏幕绝对像素坐标，输出 JSON 数组 [{"t":"文本","b":[left,top,right,bottom]},...]；
     * 未授权/无根节点返回 null。
     */
    fun readScreenNodesJson(): String? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val nodes = buildJsonArray {
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val text = node.text?.toString()?.trim()
                if (!text.isNullOrEmpty()) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    addJsonObject {
                        put("t", text)
                        putJsonArray("b") {
                            add(rect.left)
                            add(rect.top)
                            add(rect.right)
                            add(rect.bottom)
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::add)
                }
            }
        }
        return nodes.toString()
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：在屏幕绝对像素坐标 (x, y) 处注入一次点击。 */
    fun click(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：全局返回键。 */
    fun globalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    /** Kotlin 内部（被 AccessibilityApi 转发）：回桌面。 */
    fun globalHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** Kotlin 内部（被 AccessibilityApi 转发）：在 (x, y) 处长按 holdMs 毫秒（同点长时长 stroke）。 */
    fun longClick(x: Int, y: Int, holdMs: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, holdMs.toLong().coerceAtLeast(1L)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：从 (x1, y1) 滑动到 (x2, y2)，时长 durationMs 毫秒。 */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.toLong().coerceAtLeast(1L)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：向当前输入焦点节点整体注入文本；无焦点节点返回 false。 */
    fun inputText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Kotlin 内部（被 AccessibilityApi 转发）：打开最近任务。 */
    fun globalRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** Kotlin 内部（被 AccessibilityApi 转发）：展开通知栏。 */
    fun globalNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    /** Kotlin 内部（被 AccessibilityApi 转发）：展开快捷设置。 */
    fun globalQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    /** Kotlin 内部（被 AccessibilityApi 转发）：锁屏。 */
    fun globalLockScreen(): Boolean = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)

    /**
     * Kotlin 内部（被 AccessibilityApi 转发）：截屏 → JPEG 字节（宽压到 maxWidth 等比缩放，质量 80）。
     * API<30 无 takeScreenshot / 超时 3s / 失败一律返回 null（Python 侧 None）。
     * 视觉 GUI 操作（pyext.vision）用；调用方是 Python 执行线程，阻塞等回调可接受。
     */
    fun screenshotJpeg(maxWidth: Int): ByteArray? {
        val src = grabScreenBitmap() ?: return null
        return try {
            val scale = maxWidth.toFloat() / src.width
            val scaled = if (scale < 1f) {
                android.graphics.Bitmap.createScaledBitmap(
                    src, maxWidth, (src.height * scale).toInt().coerceAtLeast(1), true
                )
            } else src
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            if (scaled !== src) scaled.recycle()
            out.toByteArray()
        } finally {
            src.recycle()
        }
    }

    /**
     * Kotlin 内部（被 VisionApi 调用）：全分辨率截屏 Bitmap（ARGB_8888，本地 OCR/模板匹配用，
     * 坐标即屏幕真实像素可直接点击）；API<30/未授权/超时返回 null。调用方负责 recycle。
     */
    fun screenshotBitmap(): android.graphics.Bitmap? = grabScreenBitmap()

    /** takeScreenshot 同步化（回调在 mainExecutor，Latch 等待 ≤3s）；失败/超时返回 null。 */
    private fun grabScreenBitmap(): android.graphics.Bitmap? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        var bmp: android.graphics.Bitmap? = null
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                applicationContext.mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            val hw = android.graphics.Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer, result.colorSpace
                            )
                            result.hardwareBuffer.close()
                            // Hardware 位图不可直接读像素/压缩，先拷成 ARGB_8888
                            bmp = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
        } catch (t: Throwable) {
            return null
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return bmp
    }

    companion object {
        private const val TAP_DURATION_MS = 50L

        /** 时光机尾沿防抖：同包 2.5s 无新 CONTENT_CHANGED 事件才采集一次。 */
        private const val TM_DEBOUNCE_MS = 2500L

        /** 时光机每包最小采集间隔（同包两次采集 <20s 丢弃）。 */
        private const val TM_MIN_INTERVAL_MS = 20_000L

        /** 时光机单条可见文本上限（采集行契约：≤2000 字符）。 */
        private const val TM_MAX_TEXT_LEN = 2000

        /** 服务连接后持有单例；运行在 :py 进程，仅供同进程的 AccessibilityApi 访问。 */
        @Volatile
        var instance: PyAccessibilityService? = null
            private set
    }
}
