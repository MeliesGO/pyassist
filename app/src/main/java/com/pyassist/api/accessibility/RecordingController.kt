package com.pyassist.api.accessibility

import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.pyassist.data.WorkspaceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 「教一遍就会」录制器（无障碍事件侧）：把用户操作整形成事件流 + 富节点快照，落工作区。
 * 与 PyAccessibilityService 同进程（:py），由 onAccessibilityEvent 分流调用。
 *
 * 契约（与控制侧钉死）：
 * - 状态文件 filesDir/recording_state.json：{"recording":bool,"session":"yyyyMMdd_HHmmss","startedAt":ms}，
 *   主进程写、本类只读；每次事件回调读一次，文件不存在或 recording=false 立即返回（零开销）。
 * - 产物 <工作区>/recordings/<session>/：events.jsonl（追加，一行一 JSON）+ meta.json
 *   （开/收官各写一次：分辨率/目标包名/起止时间）+ nodes/<step>.json（富节点快照）
 *   + shots/<step>.jpg（可选截图，takeScreenshot 失败静默跳过）。
 *   工作区根走 WorkspaceManager.markedRoot（主进程写的 workspace_root.json 标记，:py 进程跟随，
 *   与 PythonExecutor 同先例）；标记缺失/损坏回落 files/workspace。
 * - events.jsonl 行：tap/long_tap（pkg/text/desc/viewId/class/bounds/ts）、input（500ms 去抖终值）、
 *   scroll（800ms 同容器合并，dir 按 scrollDelta 推断，拿不到记 "unknown"）、page（pkg+activity 地标）。
 *   ⚠️ 文档外决策：事件行 class 记完整类名（回放消歧用），快照内 c 按契约记短名；
 *   密码框（isPassword）的 input 终值记空串（对齐时光机不采密码的隐私先例）。
 *
 * 线程模型：回调线程只读状态文件 + 提取事件数据（AccessibilityEvent 回调返回后被系统回收，
 * 必须当场取值）；事件整形/写盘全部在单线程 HandlerThread 队列，去抖用同一线程 postDelayed
 * 尾沿定时，天然串行无锁。rootInActiveWindow 为空只记事件不记快照。全链 try 包住：
 * 录制器任何异常不得影响无障碍服务主链路。
 */
object RecordingController {

    /** 事件回调入口（:py 主线程，onAccessibilityEvent 分流）：非录制中立即返回。 */
    fun onEvent(service: PyAccessibilityService, event: AccessibilityEvent) {
        try {
            serviceRef = service
            filesDirRef = service.filesDir
            val state = readState(service.filesDir)
            if (state == null) {
                // 录制停止而内存里还开着会话 → 收尾（落定去抖 + meta 写 endedAt）；幂等
                if (openSession != null) handler.post { finalizeOpenSession() }
                return
            }
            val rec = extract(service, event) ?: return
            handler.post { handle(state, rec) }
        } catch (t: Throwable) {
            // 静默：不得影响主链路
        }
    }

    /** 服务销毁时调用（PyAccessibilityService.onDestroy）：落定未点的去抖 + 收官 meta。 */
    fun flush() {
        try {
            handler.post { finalizeOpenSession() }
        } catch (t: Throwable) {
            // 静默
        }
    }

    // ─── 状态文件 ───

    /** 录制状态（仅录制中有值）。 */
    private data class RecState(val session: String, val startedAt: Long)

    /** 读状态文件（回调线程每次事件一次，小文件读开销可忽略）；非录制中/缺失/损坏 → null。 */
    private fun readState(filesDir: File): RecState? = runCatching {
        val f = File(filesDir, STATE_FILE)
        if (!f.isFile) return null
        val j = JSONObject(f.readText())
        if (!j.optBoolean("recording", false)) return null
        val session = sanitizeSession(j.optString("session", ""))
        if (session.isEmpty()) return null
        RecState(session, j.optLong("startedAt", System.currentTimeMillis()))
    }.getOrNull()

    /** session 名消毒（状态文件来自主进程，防路径分隔符注入）。 */
    private fun sanitizeSession(s: String): String = s.trim().replace(Regex("[^0-9A-Za-z_-]"), "_")

    // ─── 事件提取（回调线程：事件回收前取全量数据）──

    /** 源节点快照值（事件行字段；bounds [l,t,r,b]）。 */
    private data class NodeRef(
        val text: String, val desc: String, val viewId: String, val cls: String,
        val bounds: IntArray, val password: Boolean
    )

    /** 提取后的录制事件（跨线程传递的不可变载荷；screenW/H 供 meta 分辨率）。 */
    private data class Rec(
        val type: Int, val pkg: String, val cls: String, val ts: Long,
        val node: NodeRef?, val textVal: String, val dx: Int, val dy: Int,
        val screenW: Int, val screenH: Int
    )

    private fun extract(service: PyAccessibilityService, event: AccessibilityEvent): Rec? {
        val type = event.eventType
        if (type !in RECORDED_TYPES) return null
        val pkg = event.packageName?.toString().orEmpty()
        val cls = event.className?.toString().orEmpty()
        val dm = service.resources.displayMetrics
        var node: NodeRef? = null
        var textVal = ""
        var dx = 0
        var dy = 0
        when (type) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                node = runCatching { nodeRefOf(event.source) }.getOrNull()
                if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                    // 新值优先取源节点当前文本（全量终值语义），拿不到回落事件携带文本
                    textVal = node?.text?.takeIf { it.isNotEmpty() }
                        ?: event.text?.joinToString("") { it?.toString().orEmpty() }.orEmpty()
                }
                if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ) {
                    dx = event.scrollDeltaX
                    dy = event.scrollDeltaY
                }
            }
        }
        return Rec(
            type, pkg, cls, System.currentTimeMillis(),
            node, textVal, dx, dy, dm.widthPixels, dm.heightPixels
        )
    }

    /** 从源节点提取事件行字段（节点可能为空/失效，调用方已包 runCatching）。 */
    private fun nodeRefOf(src: AccessibilityNodeInfo?): NodeRef? {
        src ?: return null
        val r = Rect()
        src.getBoundsInScreen(r)
        return NodeRef(
            text = src.text?.toString()?.trim().orEmpty(),
            desc = src.contentDescription?.toString()?.trim().orEmpty(),
            viewId = src.viewIdResourceName.orEmpty(),
            cls = src.className?.toString().orEmpty(),
            bounds = intArrayOf(r.left, r.top, r.right, r.bottom),
            password = src.isPassword
        )
    }

    // ─── 整形与写盘（录制线程单线程串行）──

    private val thread = HandlerThread("pyassist-recorder").apply { start() }
    private val handler = Handler(thread.looper)

    /** 服务/目录引用（回调线程写、录制线程读；同进程单服务，覆盖写安全）。 */
    @Volatile
    private var serviceRef: PyAccessibilityService? = null

    @Volatile
    private var filesDirRef: File? = null

    /** 当前打开的会话（录制线程读写；回调线程只判空做收尾触发）。 */
    @Volatile
    private var openSession: Session? = null

    /** 输入去抖：节点键 → 尾沿任务（仅录制线程读写）。 */
    private val pendingInputs = HashMap<String, Runnable>()

    /** 滚动合并：容器键 → 尾沿任务（仅录制线程读写）。 */
    private val pendingScrolls = HashMap<String, Runnable>()

    /** 滚动合并窗口内已推断出的方向（同容器沿用首个非 unknown 方向）。 */
    private val scrollDirs = HashMap<String, String>()

    /** 一次录制会话的产物目录与进行态。step=点击序号（nodes/&lt;n&gt;.json 与 shots/&lt;n&gt;.jpg 共用）。 */
    private class Session(val name: String, val startedAt: Long, val dir: File) {
        val eventsFile = File(dir, "events.jsonl")
        val nodesDir = File(dir, "nodes")
        val shotsDir = File(dir, "shots")
        val metaFile = File(dir, "meta.json")
        var step = 0
        var events = 0
        var width = 0
        var height = 0
        var targetPkg = ""
        val pkgs = LinkedHashSet<String>()
        var lastSnapshotMd5: String? = null
        var lastPageKey: String? = null
        var lastShotMs = 0L
    }

    /** 事件整形主入口（录制线程）：按类型分派。 */
    private fun handle(state: RecState, rec: Rec) {
        try {
            val s = ensureSession(state, rec)
            if (rec.pkg.isNotEmpty()) {
                s.pkgs += rec.pkg
                if (s.targetPkg.isEmpty()) s.targetPkg = rec.pkg
            }
            when (rec.type) {
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> onTap(s, rec)
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onTextChanged(s, rec)
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> onScrolled(s, rec)
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> onPage(s, rec)
            }
        } catch (t: Throwable) {
            // 静默：单条失败不扩散
        }
    }

    /** 会话保障：同名复用；换 session 先收官旧会话再开新目录（断进程续录时 step 从已有快照数续号）。 */
    private fun ensureSession(state: RecState, rec: Rec): Session {
        openSession?.let { if (it.name == state.session) return it else finalizeSession(it) }
        val filesDir = filesDirRef ?: throw IllegalStateException("no filesDir")
        val ws = WorkspaceManager.markedRoot(filesDir, File(filesDir, "workspace"))
        val s = Session(state.session, state.startedAt, File(File(ws, DIR_RECORDINGS), state.session))
        s.nodesDir.mkdirs()
        s.shotsDir.mkdirs()
        s.step = s.nodesDir.listFiles()
            ?.mapNotNull { it.nameWithoutExtension.toIntOrNull() }?.maxOrNull() ?: 0
        s.width = rec.screenW
        s.height = rec.screenH
        writeMeta(s, null)
        openSession = s
        return s
    }

    /** 点击/长按：先落定去抖中的输入/滚动（保时间序）→ 写事件行 → 快照（md5 去重）→ 截图（限频）。 */
    private fun onTap(s: Session, rec: Rec) {
        settlePendings()
        val n = rec.node
        appendLine(s, JSONObject()
            .put("type", if (rec.type == AccessibilityEvent.TYPE_VIEW_CLICKED) "tap" else "long_tap")
            .put("pkg", rec.pkg)
            .put("text", n?.text.orEmpty())
            .put("desc", n?.desc.orEmpty())
            .put("viewId", n?.viewId.orEmpty())
            .put("class", n?.cls?.ifEmpty { rec.cls }.orEmpty())
            .put("bounds", boundsJson(n?.bounds))
            .put("ts", rec.ts))
        s.step += 1
        val step = s.step
        // 富节点快照：与上一份内容相同则跳过（事件照记）
        val snap = takeSnapshot()
        if (snap != null && snap.first != s.lastSnapshotMd5) {
            s.lastSnapshotMd5 = snap.first
            runCatching { File(s.nodesDir, "$step.json").writeText(snap.second) }
        }
        // 截图（可选增强）：系统有限频，距上次 <2s 跳过；失败静默
        val now = System.currentTimeMillis()
        if (now - s.lastShotMs >= SHOT_MIN_INTERVAL_MS) {
            s.lastShotMs = now
            val jpg = runCatching { serviceRef?.screenshotJpeg(SHOT_MAX_WIDTH) }.getOrNull()
            if (jpg != null) runCatching { File(s.shotsDir, "$step.jpg").writeBytes(jpg) }
        }
    }

    /** 文本变化：同节点 500ms 尾沿去抖，只落定终值一条 input 行（逐字符高频合并）。 */
    private fun onTextChanged(s: Session, rec: Rec) {
        val n = rec.node
        val key = rec.pkg + "|" + (n?.viewId?.takeIf { it.isNotEmpty() }
            ?: ((n?.cls?.ifEmpty { rec.cls }.orEmpty()) + "@" + (n?.bounds?.joinToString(",") ?: "")))
        pendingInputs.remove(key)?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            pendingInputs.remove(key)
            appendLine(s, JSONObject()
                .put("type", "input")
                .put("pkg", rec.pkg)
                .put("viewId", n?.viewId.orEmpty())
                .put("text", if (n?.password == true) "" else rec.textVal)
                .put("ts", rec.ts))
        }
        pendingInputs[key] = task
        handler.postDelayed(task, INPUT_DEBOUNCE_MS)
    }

    /** 滚动：同容器 800ms 尾沿合并一条；方向按 scrollDelta 主分量推断，拿不到记 "unknown"。 */
    private fun onScrolled(s: Session, rec: Rec) {
        val n = rec.node
        val key = rec.pkg + "|" + (n?.viewId?.takeIf { it.isNotEmpty() }
            ?: ((n?.cls?.ifEmpty { rec.cls }.orEmpty()) + "@" + (n?.bounds?.joinToString(",") ?: "")))
        val dir = dirOf(rec.dx, rec.dy)
        if (dir != "unknown") scrollDirs[key] = dir
        pendingScrolls.remove(key)?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            pendingScrolls.remove(key)
            val finalDir = scrollDirs.remove(key) ?: "unknown"
            appendLine(s, JSONObject()
                .put("type", "scroll")
                .put("pkg", rec.pkg)
                .put("dir", finalDir)
                .put("class", n?.cls?.ifEmpty { rec.cls }.orEmpty())
                .put("ts", rec.ts))
        }
        pendingScrolls[key] = task
        handler.postDelayed(task, SCROLL_MERGE_MS)
    }

    /** 页面切换地标：pkg+activity（className 即 Activity 类名）；连续同页去重防水。 */
    private fun onPage(s: Session, rec: Rec) {
        if (rec.pkg.isEmpty()) return
        settlePendings()
        val key = rec.pkg + "/" + rec.cls
        if (key == s.lastPageKey) return
        s.lastPageKey = key
        appendLine(s, JSONObject()
            .put("type", "page")
            .put("pkg", rec.pkg)
            .put("activity", rec.cls)
            .put("ts", rec.ts))
    }

    /** 立即落定全部去抖/合并任务（录制线程内直接执行，保持 jsonl 时间序；方向账由各任务自己结）。 */
    private fun settlePendings() {
        val tasks = pendingInputs.values + pendingScrolls.values
        pendingInputs.clear()
        pendingScrolls.clear()
        tasks.forEach { handler.removeCallbacks(it); it.run() }
    }

    /** 收官当前会话（换 session / 停止录制 / flush）：落定去抖 + meta 写 endedAt；幂等。 */
    private fun finalizeOpenSession() {
        try {
            openSession?.let { finalizeSession(it) }
        } catch (t: Throwable) {
            // 静默
        }
    }

    private fun finalizeSession(s: Session) {
        settlePendings()
        writeMeta(s, System.currentTimeMillis())
        if (openSession === s) openSession = null
    }

    /** 追加一行 events.jsonl（失败只丢本条，计数照记口径：成功写入才计数）。 */
    private fun appendLine(s: Session, j: JSONObject) {
        runCatching {
            s.eventsFile.appendText(j.toString() + "\n")
            s.events += 1
        }
    }

    /** meta.json：开/收官各写一次（分辨率/目标包名/途经包名/起止时间/事件数）。 */
    private fun writeMeta(s: Session, endedAt: Long?) {
        runCatching {
            val j = JSONObject()
                .put("session", s.name)
                .put("startedAt", s.startedAt)
                .put("width", s.width)
                .put("height", s.height)
                .put("targetPkg", s.targetPkg)
                .put("pkgs", JSONArray(s.pkgs.toList()))
                .put("events", s.events)
            if (endedAt != null) j.put("endedAt", endedAt)
            s.metaFile.writeText(j.toString())
        }
    }

    // ─── 富节点快照（新 dump，不动 readScreenNodesJson）──

    /**
     * 抓全树富快照：{"ts","pkg","root":{...}}；节点 {"t","d","i","c"(短名),"b","clk","kids"}。
     * 裁剪完全无信息叶子（无文本/描述/视图 id 且不可点击）；深度/节点数封顶防 WebView 洪水。
     * rootInActiveWindow 为空/遍历失败 → null（只记事件不记快照）。
     * @return (快照内容 md5, 快照 json)；md5 只算节点子树（不含 ts）供去重
     */
    private fun takeSnapshot(): Pair<String, String>? {
        val svc = serviceRef ?: return null
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        val node = runCatching { dumpNode(root, 0, intArrayOf(MAX_SNAPSHOT_NODES)) }.getOrNull()
            ?: return null
        val body = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("pkg", root.packageName?.toString().orEmpty())
            .put("root", node)
            .toString()
        return md5Hex(node.toString()) to body
    }

    /** 递归 dump 单节点（depth 防深树，budget 防节点洪水；无信息叶子返回 null 被裁掉）。 */
    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): JSONObject? {
        if (budget[0] <= 0) return null
        budget[0] -= 1
        val t = node.text?.toString()?.trim().orEmpty()
        val d = node.contentDescription?.toString()?.trim().orEmpty()
        val i = node.viewIdResourceName.orEmpty()
        val clickable = node.isClickable
        val kids = JSONArray()
        if (depth < MAX_SNAPSHOT_DEPTH) {
            for (c in 0 until node.childCount) {
                if (budget[0] <= 0) break
                val child = runCatching { node.getChild(c) }.getOrNull() ?: continue
                dumpNode(child, depth + 1, budget)?.let { kids.put(it) }
            }
        }
        if (kids.length() == 0 && t.isEmpty() && d.isEmpty() && i.isEmpty() && !clickable) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        return JSONObject()
            .put("t", t)
            .put("d", d)
            .put("i", i)
            .put("c", node.className?.toString()?.substringAfterLast('.').orEmpty())
            .put("b", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
            .put("clk", clickable)
            .put("kids", kids)
    }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** bounds 数组 JSON；节点缺失记空数组（契约形状 [l,t,r,b]，未知不给假坐标）。 */
    private fun boundsJson(b: IntArray?): JSONArray {
        val j = JSONArray()
        b?.forEach { j.put(it) }
        return j
    }

    /**
     * 滚动方向推断：主分量定轴，符号定向（deltaY>0 = 视口向下滚/列表下翻 → "down"；
     * deltaX>0 = 视口向右 → "right"）；两轴皆零（API<28 或事件未携带）→ "unknown"。
     */
    private fun dirOf(dx: Int, dy: Int): String = when {
        dy == 0 && dx == 0 -> "unknown"
        kotlin.math.abs(dy) >= kotlin.math.abs(dx) -> if (dy > 0) "down" else "up"
        else -> if (dx > 0) "right" else "left"
    }

    private val RECORDED_TYPES = setOf(
        AccessibilityEvent.TYPE_VIEW_CLICKED,
        AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SCROLLED,
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    )

    private const val STATE_FILE = "recording_state.json"
    private const val DIR_RECORDINGS = "recordings"

    /** 输入去抖：同节点 500ms 无新值才落定终值。 */
    private const val INPUT_DEBOUNCE_MS = 500L

    /** 滚动合并：同容器 800ms 连续事件并为一条。 */
    private const val SCROLL_MERGE_MS = 800L

    /** 截图限频：距上次截图 <2s 跳过（系统对 takeScreenshot 本身有限频）。 */
    private const val SHOT_MIN_INTERVAL_MS = 2000L

    /** 录制截图宽度上限（等比缩放，仅上下文参考用，控文件体积）。 */
    private const val SHOT_MAX_WIDTH = 1280

    /** 快照深度/节点数封顶（WebView 巨树洪水防护）。 */
    private const val MAX_SNAPSHOT_DEPTH = 40
    private const val MAX_SNAPSHOT_NODES = 1000
}
