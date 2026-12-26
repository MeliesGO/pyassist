package com.pyassist.trigger.manual

import android.annotation.SuppressLint
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.pyassist.MainActivity
import com.pyassist.api.accessibility.RecordControl
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.SceneDao
import com.pyassist.data.db.SceneEntity
import com.pyassist.data.db.ScriptEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.scene.SceneExecutor
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.webapp.WebAppStore
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 悬浮球服务 v3：澎湃侧边工具箱（替代 v2 圆球 + 锚定菜单卡）。
 *
 * 形态：
 * - 一级·边栏把手：5dp×110dp 蓝紫渐变竖条贴屏边（外层 24dp 透明热区，视觉细、抓握宽），
 *   闲置 alpha 0.45 / 触摸中 1.0；竖滑移动（只改 y 不改侧——v1 不支持换侧拖动），
 *   横滑朝屏内或点按 → 展开一级面板。位置沿用旧圆球 prefs（旧 X 判侧、旧 Y 直接当把手 y）
 * - 一级面板（92dp 竖排）：6 个快捷槽（默认 = runCount 前 4 脚本 + 录制 + 语音，长按换绑
 *   script/webapp/scene/action，绑定存 prefs float_slot_N，删键恢复默认）+ 场景行
 *   （有场景才显示）+「全部 ›」；滑入 220ms Overshoot / 滑出 150ms；API 31+ 毛玻璃
 *   （FLAG_BLUR_BEHIND + 0x99 系底色），低版本回落深色渐变 + 18dp 圆角 + 1dp 描边
 * - 二级列表卡（「全部 ›」展开，v2 菜单瘦身）：搜索框 + 脚本/应用双 Tab 全量列表；
 *   录制行已上抬一级、footer 改为 header「打开 App」小钮；点卡外/返回 = 全收
 *   （⚠️ 文档外决策：二级返回不回一级，选「全收」更简单）
 *
 * 执行路径不变：脚本走 TriggerManager.fire(TYPE_MANUAL_FLOATING)，WebApp 走
 * pyassist://webapp/<appId> 深链，录制走 RecordControl，场景走 SceneExecutor.runScene。
 *
 * ⚠️ 文档外决策：悬浮窗视图用代码构建原生 View（非 Compose）——Service 里挂 ComposeView
 * 需要手动维护 LifecycleOwner/SavedStateRegistry 整套生命周期，复杂度不值；项目禁令针对
 * XML 布局与 ViewBinding，代码构建 View 不违反。依赖经 EntryPointAccessors 获取（不用字段注入）。
 */
class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var triggerManager: TriggerManager
    private lateinit var scriptRepository: ScriptRepository
    private lateinit var sceneDao: SceneDao
    private lateinit var sceneExecutor: SceneExecutor

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // 边栏把手（一级）
    private var handleView: View? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var handleOnLeft = true

    // 一级面板 / 二级列表卡 / 弹层（场景选择·换绑编辑器）
    private var panelView: View? = null
    private var panelClosing: View? = null   // 滑出动画进行中的面板（动画未完就重开时兜底移除）
    private var panelLoading = false         // 数据快照加载中（防横滑+点按并发重复 addView）
    private var menuView: View? = null
    private var popupView: View? = null
    private var recordPulse: ObjectAnimator? = null

    // ── 数据快照 + 二级列表状态；列表区在过滤/切换时重建 ──
    private var menuScripts: List<ScriptEntity> = emptyList()
    private var menuApps: List<WebAppStore.WebAppInfo> = emptyList()
    private var menuScenes: List<SceneEntity> = emptyList()
    private var menuQuery = ""
    private var menuTabScripts = true
    private var menuRecording = false
    private var listColumn: LinearLayout? = null
    private var listScroll: ScrollView? = null
    private var tabScriptView: TextView? = null
    private var tabAppView: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        triggerManager = entryPoint.triggerManager()
        scriptRepository = entryPoint.scriptRepository()
        sceneDao = entryPoint.sceneDao()
        sceneExecutor = entryPoint.sceneExecutor()
        windowManager = getSystemService(WindowManager::class.java)

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "未授权悬浮窗权限，请在设置页授权后再开悬浮球", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        showHandle()
    }

    /** EXTRA_SHOW_MENU 直达展开一级面板（自动化/测试用，服务未导出仅本进程与 shell 可触发）。 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_SHOW_MENU, false) == true && panelView == null) showPanel()
        return START_STICKY
    }

    override fun onDestroy() {
        recordPulse?.cancel()
        recordPulse = null
        removeViewSafely(popupView)
        popupView = null
        removeViewSafely(menuView)
        menuView = null
        removeViewSafely(panelClosing)
        panelClosing = null
        removeViewSafely(panelView)
        panelView = null
        removeViewSafely(handleView)
        handleView = null
        handleParams = null
        scope.cancel()
        super.onDestroy()
    }

    // ---------- 一级：边栏把手 ----------

    /**
     * 创建并添加边栏把手：5dp 渐变竖条居中于 24dp 透明热区，始终贴左/右边缘。
     * 手势在同一 OnTouchListener 内轴向裁决：竖向先超 touchSlop → 竖滑移动（松手写 KEY_BUBBLE_Y）；
     * 横向先超 28dp 且朝屏内 → 展开一级面板（本次触摸不再算点按）；无有效位移松手 → 点按展开。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showHandle() {
        val p = prefs(this)
        // 旧圆球位置迁移：用旧 X 判把手贴哪侧（x+球尺寸/2 < 半屏 → 左），Y 直接当把手 y
        handleOnLeft = p.getInt(KEY_BUBBLE_X, 0) + dp(BUBBLE_SIZE_DP) / 2 < screenWidth() / 2
        val hotW = dp(HANDLE_HOT_WIDTH_DP)
        val barH = dp(HANDLE_HEIGHT_DP)
        val bar = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(C_ACCENT_BLUE, C_ACCENT_PURPLE)
            ).apply {
                cornerRadius = dp(HANDLE_BAR_WIDTH_DP) / 2f
                setStroke(dp(1), 0x4DFFFFFF)  // 1dp 30% 白描边
            }
            alpha = HANDLE_IDLE_ALPHA
        }
        val handle = FrameLayout(this).apply {
            addView(
                bar,
                FrameLayout.LayoutParams(dp(HANDLE_BAR_WIDTH_DP), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
            )
        }
        val params = WindowManager.LayoutParams(
            hotW, barH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (handleOnLeft) 0 else screenWidth() - hotW
            y = p.getInt(KEY_BUBBLE_Y, dp(200)).coerceIn(0, (screenHeight() - barH).coerceAtLeast(0))
        }

        val touchSlop = dp(8)
        val expandDx = dp(HANDLE_EXPAND_DX_DP)
        var downRawX = 0f
        var downRawY = 0f
        var startY = 0
        var mode = MODE_IDLE
        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startY = params.y
                    mode = MODE_IDLE
                    bar.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (mode == MODE_IDLE) {
                        when {
                            // 轴向裁决：哪个方向先越阈值就锁定哪个手势（先超者胜）
                            abs(dy) > touchSlop -> mode = MODE_DRAG
                            (handleOnLeft && dx > expandDx) || (!handleOnLeft && dx < -expandDx) -> {
                                mode = MODE_EXPANDED
                                showPanel()
                            }
                        }
                    }
                    if (mode == MODE_DRAG) {
                        // 拖动只改 y 不改侧；把手始终贴边
                        params.y = (startY + dy.toInt()).coerceIn(0, (screenHeight() - barH).coerceAtLeast(0))
                        windowManager.updateViewLayout(handle, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    bar.alpha = HANDLE_IDLE_ALPHA
                    when (mode) {
                        MODE_DRAG -> prefs(this).edit().putInt(KEY_BUBBLE_Y, params.y).apply()
                        MODE_IDLE -> togglePanel()
                        // MODE_EXPANDED：横滑已展开，本次触摸不再算点按
                    }
                    mode = MODE_IDLE
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    bar.alpha = HANDLE_IDLE_ALPHA
                    mode = MODE_IDLE
                    true
                }
                else -> false
            }
        }

        windowManager.addView(handle, params)
        handleView = handle
        handleParams = params
    }

    // ---------- 一级面板（快捷槽） ----------

    /** 点按把手：面板已展开则全收，否则展开。 */
    private fun togglePanel() {
        if (panelView != null) hideAll() else showPanel()
    }

    /** 展开一级面板：加载脚本/WebApp/场景/录制状态快照后构建（并发重入只建一次）。 */
    private fun showPanel() {
        if (panelView != null || panelLoading) return
        // 上一次滑出动画可能还没播完：直接摘掉旧视图，避免两层面板叠影
        panelClosing?.let {
            it.animate().cancel()
            removeViewSafely(it)
            panelClosing = null
        }
        panelLoading = true
        scope.launch {
            try {
                val scripts = withContext(Dispatchers.IO) { scriptRepository.observeAll().first() }
                val apps = withContext(Dispatchers.IO) { WebAppStore.scan(applicationContext) }
                val scenes = withContext(Dispatchers.IO) { sceneDao.observeAll().first() }
                // 录制槽文案随面板打开刷新（读状态文件，与录制器契约同源）
                val recording = withContext(Dispatchers.IO) { RecordControl.isRecording(applicationContext) }
                menuScripts = scripts
                menuApps = apps
                menuScenes = scenes
                menuRecording = recording
                menuQuery = ""
                menuTabScripts = true
                if (panelView == null) buildPanel()
            } catch (t: Throwable) {
                Log.e(TAG, "展开侧边工具箱失败", t)
            } finally {
                panelLoading = false
            }
        }
    }

    /** 构建一级面板：6 快捷槽 + 场景行（有场景才显示）+「全部 ›」，贴把手同侧、以把手 y 居中。 */
    private fun buildPanel() {
        val width = dp(PANEL_WIDTH_DP)
        val padH = dp(10)
        val padV = dp(10)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        for (slot in 1..SLOT_COUNT) column.addView(slotView(slot))
        // 细分隔线 + 场景行（有场景才显示）
        if (menuScenes.isNotEmpty()) {
            column.addView(
                View(this).apply { setBackgroundColor(C_DIVIDER) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                    topMargin = dp(4)
                    bottomMargin = dp(2)
                }
            )
            column.addView(sceneEntryView())
        }
        column.addView(allEntryView())

        val scroll = ScrollView(this).apply {
            addView(column)
            isVerticalScrollBarEnabled = false
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            background = panelBackground()
            addView(scroll)
        }
        // ⚠️ 文档外决策：锚定校正用「构建前测量」（内容全代码构建、高度可测），效果等同
        // ViewTreeObserver 一次回调——先量内容，超屏高 70% 则 ScrollView 定高内部滚动
        val maxContentH = (screenHeight() * PANEL_MAX_HEIGHT_RATIO).toInt()
        val contentH = minOf(measureHeight(column, width - padH * 2), maxContentH)
        scroll.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, contentH)
        val params = overlayParams(width, edgeX(width), anchoredY(contentH + padV * 2))

        // 点面板外收起；二级/弹层开着时忽略（它们在一级面板之外，触碰会误触发 OUTSIDE）
        card.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                if (menuView == null && popupView == null) hideAll()
                true
            } else false
        }
        card.isFocusableInTouchMode = true
        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                hideAll()
                true
            } else false
        }

        // 滑入动画：addView 前置好屏外位移（避免首帧闪现在终点），再弹到 0
        card.translationX = if (handleOnLeft) -width.toFloat() else width.toFloat()
        windowManager.addView(card, params)
        panelView = card
        card.post {
            if (panelView !== card) return@post
            card.animate()
                .translationX(0f)
                .setDuration(PANEL_ANIM_IN_MS)
                .setInterpolator(OvershootInterpolator(0.9f))
                .start()
        }
    }

    /** 收起一级面板（幂等）：反向滑出 150ms 后 removeView；顺带停录制脉冲。 */
    private fun hidePanel(animate: Boolean) {
        recordPulse?.cancel()
        recordPulse = null
        val v = panelView ?: return
        panelView = null
        if (animate && v.isAttachedToWindow) {
            panelClosing = v
            v.animate().cancel()
            v.animate()
                .translationX(if (handleOnLeft) -v.width.toFloat() else v.width.toFloat())
                .setDuration(PANEL_ANIM_OUT_MS)
                .setInterpolator(AccelerateInterpolator())
                .withEndAction {
                    panelClosing = null
                    removeViewSafely(v)
                }
                .start()
        } else {
            removeViewSafely(v)
        }
    }

    /** 全收（幂等）：弹层 + 二级列表卡 + 一级面板。 */
    private fun hideAll() {
        dismissPopup()
        hideMenu()
        hidePanel(animate = true)
    }

    // ---------- 快捷槽 ----------

    /** 槽位绑定：prefs 有键用键值，缺省键 = 默认绑定（前 4 高频脚本 / 录制 / 语音）。 */
    private fun slotBinding(slot: Int): String? =
        prefs(this).getString(KEY_SLOT_PREFIX + slot, null) ?: defaultSlotBinding(slot)

    private fun defaultSlotBinding(slot: Int): String? = when (slot) {
        in 1..4 -> menuScripts
            .sortedWith(compareByDescending<ScriptEntity> { it.runCount }.thenBy { it.name })
            .getOrNull(slot - 1)?.let { "script:${it.id}" }
        SLOT_RECORD -> BIND_ACTION_RECORD
        SLOT_VOICE -> BIND_ACTION_VOICE
        else -> null
    }

    /**
     * 单个槽位视图：44dp 圆形图标 + 10sp 单行标签（ellipsize）。
     * 点按执行绑定目标（空槽/失效槽进换绑编辑器），长按进换绑编辑器。
     */
    private fun slotView(slot: Int): View {
        val binding = slotBinding(slot)
        val out = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        val icon = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
        }
        val label = TextView(this).apply {
            textSize = 10f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
            setBackgroundResource(out.resourceId)
            addView(icon, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(
                label,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(4) }
            )
        }

        var targetValid = true
        when {
            binding == null -> styleEmptySlot(icon, label)
            binding.startsWith("script:") -> {
                val scriptId = binding.removePrefix("script:").toLongOrNull()
                val s = menuScripts.firstOrNull { it.id == scriptId }
                if (s == null) {
                    targetValid = false
                } else {
                    val isPy = s.language != "javascript"
                    icon.text = if (isPy) "Py" else "JS"
                    icon.textSize = 13f
                    icon.setTypeface(icon.typeface, android.graphics.Typeface.BOLD)
                    icon.setTextColor(Color.WHITE)
                    val c = if (isPy) C_BADGE_PY else C_BADGE_JS
                    icon.background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(c, darker(c))
                    ).apply { shape = GradientDrawable.OVAL }
                    label.text = s.name
                }
            }
            binding.startsWith("webapp:") -> {
                val app = menuApps.firstOrNull { it.appId == binding.removePrefix("webapp:") }
                if (app == null) {
                    targetValid = false
                } else {
                    icon.text = app.icon
                    icon.background = circleBg(C_ROW_BG)
                    label.text = app.name
                }
            }
            binding.startsWith("scene:") -> {
                val sceneId = binding.removePrefix("scene:").toLongOrNull()
                val sc = menuScenes.firstOrNull { it.id == sceneId }
                if (sc == null) {
                    targetValid = false
                } else {
                    icon.text = sc.icon.ifBlank { "🎬" }
                    icon.background = circleBg(C_ROW_BG)
                    label.text = sc.name
                }
            }
            binding == BIND_ACTION_RECORD -> {
                icon.text = "●"
                icon.setTextColor(if (menuRecording) C_RECORD_RED else C_ACCENT_CYAN)
                icon.background = circleBg(C_ROW_BG)
                label.text = if (menuRecording) "停止" else "录制"
                if (menuRecording) startRecordPulse(icon)
            }
            binding == BIND_ACTION_VOICE -> {
                icon.text = "🎤"
                icon.background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(C_ACCENT_BLUE, C_ACCENT_PURPLE)
                ).apply { shape = GradientDrawable.OVAL }
                label.text = "语音"
            }
            else -> targetValid = false
        }
        if (!targetValid) {
            // ⚠️ 文档外决策：绑定目标已删除（脚本/应用/场景不存在）渲染为失效槽，点按进换绑
            icon.text = "!"
            icon.textSize = 16f
            icon.setTextColor(C_ACCENT_AMBER)
            icon.background = dashCircle(C_ACCENT_AMBER)
            label.text = "已失效"
            label.setTextColor(C_TEXT_FAINT)
        }
        container.setOnClickListener {
            if (binding == null || !targetValid) openBindEditor(slot) else executeSlot(slot, binding)
        }
        container.setOnLongClickListener {
            openBindEditor(slot)
            true
        }
        return container
    }

    /** 空槽视觉：虚线圈 "+"，标签「添加」（⚠️ 文档外决策：空槽标签文案文档未给）。 */
    private fun styleEmptySlot(icon: TextView, label: TextView) {
        icon.text = "+"
        icon.textSize = 18f
        icon.setTextColor(C_TEXT_FAINT)
        icon.background = dashCircle(C_TEXT_FAINT)
        label.text = "添加"
        label.setTextColor(C_TEXT_FAINT)
    }

    /** 槽位点按：全收面板后执行绑定目标；目标在执行前一刻被删则提示。 */
    private fun executeSlot(slot: Int, binding: String) {
        hideAll()
        when {
            binding.startsWith("script:") -> {
                val scriptId = binding.removePrefix("script:").toLongOrNull()
                val s = menuScripts.firstOrNull { it.id == scriptId }
                if (s == null) toastInvalidBinding() else runScript(s.id, s.name)
            }
            binding.startsWith("webapp:") -> {
                val appId = binding.removePrefix("webapp:")
                if (menuApps.none { it.appId == appId }) toastInvalidBinding() else openWebApp(appId)
            }
            binding.startsWith("scene:") -> {
                val sceneId = binding.removePrefix("scene:").toLongOrNull()
                val sc = menuScenes.firstOrNull { it.id == sceneId }
                if (sc == null) toastInvalidBinding() else runScene(sc.id, sc.name)
            }
            binding == BIND_ACTION_RECORD -> toggleRecord()
            binding == BIND_ACTION_VOICE -> startVoiceAssistant()
            else -> openBindEditor(slot)
        }
    }

    private fun toastInvalidBinding() =
        Toast.makeText(this, "绑定目标已不存在，长按槽位换绑", Toast.LENGTH_SHORT).show()

    /** 录制中槽位图标的 alpha 脉冲（面板收起/重建时取消）。 */
    private fun startRecordPulse(icon: View) {
        recordPulse?.cancel()
        recordPulse = ObjectAnimator.ofFloat(icon, View.ALPHA, 1f, 0.35f).apply {
            duration = 650
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    /** 场景入口槽（有场景才加进面板）：图标 +「场景」标签，点按弹场景选择列表。 */
    private fun sceneEntryView(): View {
        val out = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        val icon = TextView(this).apply {
            text = "🎬"
            textSize = 16f
            gravity = Gravity.CENTER
            background = circleBg(C_ROW_BG)
        }
        val label = TextView(this).apply {
            text = "场景"
            textSize = 10f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
            setBackgroundResource(out.resourceId)
            addView(icon, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(
                label,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(4) }
            )
            setOnClickListener { openScenePicker() }
        }
    }

    /** 「全部 ›」行：进二级列表卡（不自动收一级）。 */
    private fun allEntryView(): View {
        val out = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        return TextView(this).apply {
            text = "全部 ›"
            setTextColor(C_ACCENT_CYAN)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
            setBackgroundResource(out.resourceId)
            setOnClickListener { showMenu() }
        }
    }

    // ---------- 弹层（场景选择 / 换绑编辑器） ----------

    /**
     * 弹层卡外壳（场景选择/换绑编辑器共用）：贴把手同侧、向内让开一级面板，垂直以把手居中。
     * ⚠️ 文档外决策：点卡外/返回只收弹层，一级面板保留。
     */
    private fun showPopup(title: String, widthDp: Int, buildRows: LinearLayout.() -> Unit) {
        dismissPopup()
        val width = minOf(dp(widthDp), screenWidth() - dp(PANEL_WIDTH_DP) - dp(24))
        val padH = dp(12)
        val padV = dp(10)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@FloatingBubbleService).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            })
            buildRows()
        }
        val scroll = ScrollView(this).apply {
            addView(column)
            isVerticalScrollBarEnabled = false
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            background = panelBackground()
            addView(scroll)
        }
        val maxContentH = (screenHeight() * POPUP_MAX_HEIGHT_RATIO).toInt()
        val contentH = minOf(measureHeight(column, width - padH * 2), maxContentH)
        scroll.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, contentH)
        val params = overlayParams(width, innerX(width), anchoredY(contentH + padV * 2))
        card.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                dismissPopup()
                true
            } else false
        }
        card.isFocusableInTouchMode = true
        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissPopup()
                true
            } else false
        }
        windowManager.addView(card, params)
        popupView = card
    }

    private fun dismissPopup() {
        removeViewSafely(popupView)
        popupView = null
    }

    /** 弹层行：单行文本 + 圆角按压反馈。 */
    private fun popupRow(text: String, color: Int = Color.WHITE, onClick: () -> Unit): View {
        val out = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        return TextView(this).apply {
            this.text = text
            setTextColor(color)
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setBackgroundResource(out.resourceId)
            setOnClickListener { onClick() }
        }
    }

    /** 弹层分组小标题。 */
    private fun popupSection(text: String): View = TextView(this).apply {
        this.text = text
        setTextColor(C_TEXT_FAINT)
        textSize = 11f
        setPadding(dp(8), dp(8), 0, dp(2))
    }

    /**
     * 长按槽位进换绑编辑器（⚠️ 文档外决策：编辑器形态文档未细化，取最简单分区列表卡）：
     * 恢复默认（删键）/ 动作（录制·语音）/ 全部脚本 / 全部应用 / 全部场景。
     */
    private fun openBindEditor(slot: Int) {
        showPopup("换绑槽位 $slot", 200) {
            addView(popupRow("恢复默认", C_ACCENT_CYAN) { bindSlot(slot, null) })
            addView(popupSection("动作"))
            addView(popupRow("●  录制") { bindSlot(slot, BIND_ACTION_RECORD) })
            addView(popupRow("🎤  语音") { bindSlot(slot, BIND_ACTION_VOICE) })
            if (menuScripts.isNotEmpty()) {
                addView(popupSection("脚本"))
                menuScripts
                    .sortedWith(compareByDescending<ScriptEntity> { it.runCount }.thenBy { it.name })
                    .forEach { s ->
                        val tag = if (s.language != "javascript") "Py" else "JS"
                        addView(popupRow("$tag  ${s.name}") { bindSlot(slot, "script:${s.id}") })
                    }
            }
            if (menuApps.isNotEmpty()) {
                addView(popupSection("应用"))
                menuApps.forEach { app ->
                    addView(popupRow("${app.icon}  ${app.name}") { bindSlot(slot, "webapp:${app.appId}") })
                }
            }
            if (menuScenes.isNotEmpty()) {
                addView(popupSection("场景"))
                menuScenes.forEach { sc ->
                    addView(popupRow("${sc.icon.ifBlank { "🎬" }}  ${sc.name}") { bindSlot(slot, "scene:${sc.id}") })
                }
            }
        }
    }

    /** 换绑落盘（null=删键恢复默认绑定）后重建一级面板（重载快照、重放滑入动画）。 */
    private fun bindSlot(slot: Int, value: String?) {
        val e = prefs(this).edit()
        if (value == null) e.remove(KEY_SLOT_PREFIX + slot) else e.putString(KEY_SLOT_PREFIX + slot, value)
        e.apply()
        dismissPopup()
        hidePanel(animate = false)
        showPanel()
    }

    /** 场景选择弹层：场景名列表，点按执行（SceneListScreen 的 SceneExecutor.runScene 先例）后全收。 */
    private fun openScenePicker() {
        showPopup("选择场景", 180) {
            menuScenes.forEach { sc ->
                addView(popupRow("${sc.icon.ifBlank { "🎬" }}  ${sc.name}") {
                    dismissPopup()
                    hideAll()
                    runScene(sc.id, sc.name)
                })
            }
        }
    }

    /** 场景执行：SceneExecutor.runScene + Toast 结果摘要（消息格式同 SceneViewModel.run）。 */
    private fun runScene(sceneId: Long, name: String) {
        Toast.makeText(this, "场景「$name」执行中…", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            try {
                val r = sceneExecutor.runScene(sceneId)
                val msg = when {
                    r == null -> "场景不存在（可能已被删除）"
                    r.results.isEmpty() -> "场景「${r.sceneName}」没有动作"
                    r.ok -> "场景「${r.sceneName}」完成：${r.results.size} 个动作全部成功（${r.durationMs / 1000}s）"
                    else -> {
                        val fails = r.results.count { !it.ok }
                        "场景「${r.sceneName}」完成：${r.results.size - fails} 成功 / $fails 失败"
                    }
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@FloatingBubbleService, msg, Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "场景执行失败", t)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@FloatingBubbleService, "场景执行失败：$name", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 语音槽：唤起语音助手。
     * ⚠️ 文档外决策：没有「免唤醒词直接收音」的现成入口（VoiceWakeService 无跳过唤醒词的
     * Extra，VoiceWakeOverlay 是服务内部组件），照抄语音设置页开启先例 VoiceWakeService.start
     * （VoiceWakeSettingsScreen.kt:114）+ Toast 引导说唤醒词；服务已在跑时 start 幂等。
     */
    private fun startVoiceAssistant() {
        VoiceWakeService.start(applicationContext)
        Toast.makeText(this, "语音助手聆听中，说「小P」+ 指令", Toast.LENGTH_SHORT).show()
    }

    // ---------- 二级列表卡（v2 菜单瘦身复用） ----------

    /** 「全部 ›」展开二级列表卡（数据快照随一级面板打开时已加载）。 */
    private fun showMenu() {
        if (menuView != null) return
        try {
            buildMenu()
        } catch (t: Throwable) {
            Log.e(TAG, "展开二级列表失败", t)
        }
    }

    /** 构建二级列表卡：保留 搜索框 + 脚本/应用双 Tab + 列表；删除录制行，footer 改 header 小钮。 */
    private fun buildMenu() {
        val menuWidth = minOf(screenWidth() - dp(PANEL_WIDTH_DP) - dp(24), dp(320))

        // ── 头部：渐变圆点 + 标题 + 统计副标 + 「打开 App」小钮 + 关闭 ──
        val dot = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(C_ACCENT_BLUE, C_ACCENT_PURPLE)
            ).apply { shape = GradientDrawable.OVAL }
        }
        val title = TextView(this).apply {
            text = "PyAssist"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "${menuScripts.size} 脚本 · ${menuApps.size} 应用"
            setTextColor(C_TEXT_DIM)
            textSize = 11f
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(subtitle)
        }
        val openAppBtn = TextView(this).apply {
            text = "打开 App"
            setTextColor(C_ACCENT_CYAN)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                hideAll()
                openApp()
            }
            alphaPress(this)
        }
        val close = TextView(this).apply {
            text = "✕"
            setTextColor(C_TEXT_DIM)
            textSize = 14f
            gravity = Gravity.CENTER
            setOnClickListener { hideAll() }
            alphaPress(this)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(dp(14), dp(14)))
            addView(titleBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
            addView(openAppBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)))
            addView(close, LinearLayout.LayoutParams(dp(30), dp(30)))
        }

        // ── 搜索框 ──
        val search = EditText(this).apply {
            hint = "搜索脚本或应用…"
            setHintTextColor(C_TEXT_FAINT)
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            setPadding(dp(12), 0, dp(12), 0)
            background = GradientDrawable().apply {
                setColor(C_ROW_BG)
                cornerRadius = dp(10).toFloat()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    menuQuery = s?.toString().orEmpty()
                    rebuildList()
                }
            })
        }

        // ── Tab：脚本 / 应用 ──
        val tabScript = tabChip("脚本", true) { switchTab(scripts = true) }
        val tabApp = tabChip("应用", false) { switchTab(scripts = false) }
        tabScriptView = tabScript
        tabAppView = tabApp
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tabScript, LinearLayout.LayoutParams(0, dp(34), 1f))
            addView(tabApp, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(8) })
        }

        // ── 列表区（内容重建的目标）──
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(column)
            isVerticalScrollBarEnabled = true
        }
        listColumn = column
        listScroll = scroll

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = panelBackground()
            addView(header)
            addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38)).apply { topMargin = dp(10) })
            addView(tabs, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }

        // 先重建列表（定下 scroll 高度），再量总高做锚定
        rebuildList()
        val totalH = measureHeight(card, menuWidth)
        val params = overlayParams(menuWidth, innerX(menuWidth), anchoredY(totalH))

        // 点卡外 / 返回键：全收（⚠️ 文档外决策：二级返回不回一级）
        card.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hideAll()
                true
            } else false
        }
        card.isFocusableInTouchMode = true
        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                hideAll()
                true
            } else false
        }

        windowManager.addView(card, params)
        menuView = card
    }

    /** Tab 胶囊按钮：选中=蓝底白字，未选=深灰底灰字。 */
    private fun tabChip(text: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
            styleChip(this, selected)
            alphaPress(this)
        }

    private fun styleChip(tv: TextView, selected: Boolean) {
        tv.setTextColor(if (selected) Color.WHITE else C_TEXT_DIM)
        tv.background = GradientDrawable().apply {
            setColor(if (selected) C_ACCENT_BLUE else C_ROW_BG)
            cornerRadius = tv.resources.displayMetrics.density * 10
        }
    }

    /** 切换 Tab：刷新胶囊样式并重建列表。 */
    private fun switchTab(scripts: Boolean) {
        if (menuTabScripts == scripts) return
        menuTabScripts = scripts
        tabScriptView?.let { styleChip(it, scripts) }
        tabAppView?.let { styleChip(it, !scripts) }
        rebuildList()
    }

    /** 按当前 Tab + 搜索词重建列表区；超 6 行时固定高度滚动，否则自适应。 */
    private fun rebuildList() {
        val column = listColumn ?: return
        column.removeAllViews()
        val q = menuQuery.trim()
        if (menuTabScripts) {
            val list = menuScripts
                .filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
                .sortedWith(
                    compareByDescending<ScriptEntity> { it.starred }
                        .thenByDescending { it.runCount }
                        .thenBy { it.name }
                )
            if (list.isEmpty()) {
                column.addView(emptyRow(if (menuScripts.isEmpty()) "还没有脚本，先去 App 里新建" else "没有匹配的脚本"))
            } else {
                list.forEach { column.addView(scriptRow(it)) }
            }
        } else {
            val list = menuApps.filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
            if (list.isEmpty()) {
                column.addView(emptyRow(if (menuApps.isEmpty()) "还没有 WebApp，去面板页创建" else "没有匹配的应用"))
            } else {
                list.forEach { column.addView(appRow(it)) }
            }
        }
        listScroll?.layoutParams?.height =
            if (column.childCount > 6) dp(52) * 6 else LinearLayout.LayoutParams.WRAP_CONTENT
        listScroll?.requestLayout()
    }

    /** 脚本行：语言徽标 + 名称 + 运行次数 + 收藏星标；点击后台执行并全收。 */
    private fun scriptRow(s: ScriptEntity): View {
        val badge = TextView(this).apply {
            val isPy = s.language != "javascript"
            text = if (isPy) "Py" else "JS"
            textSize = 10f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(if (isPy) C_BADGE_PY else C_BADGE_JS)
                cornerRadius = dp(7).toFloat()
            }
        }
        val name = TextView(this).apply {
            text = s.name
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val meta = TextView(this).apply {
            text = if (s.runCount > 0) "运行 ${s.runCount} 次" else "未运行过"
            setTextColor(C_TEXT_FAINT)
            textSize = 11f
        }
        val textBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(name)
            addView(meta)
        }
        return rowShell {
            addView(badge, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(textBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            if (s.starred) addView(TextView(this@FloatingBubbleService).apply {
                text = "★"
                setTextColor(C_ACCENT_AMBER)
                textSize = 14f
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            setOnClickListener {
                hideAll()
                runScript(s.id, s.name)
            }
        }
    }

    /** 应用行：manifest 图标 + 名称；点击深链打开容器页并全收。 */
    private fun appRow(app: WebAppStore.WebAppInfo): View {
        val icon = TextView(this).apply {
            text = app.icon
            textSize = 16f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(C_ROW_BG)
                cornerRadius = dp(7).toFloat()
            }
        }
        val name = TextView(this).apply {
            text = app.name
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        return rowShell {
            addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            addView(TextView(this@FloatingBubbleService).apply {
                text = "›"
                setTextColor(C_TEXT_FAINT)
                textSize = 16f
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            setOnClickListener {
                hideAll()
                openWebApp(app.appId)
            }
        }
    }

    /** 空态行（不可点）。 */
    private fun emptyRow(text: String): View = TextView(this).apply {
        this.text = text
        setTextColor(C_TEXT_FAINT)
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(24), dp(20), dp(24))
    }

    /** 行容器：水平居中 + 圆角按压反馈（selectableItemBackgroundBorderless）。 */
    private fun rowShell(build: LinearLayout.() -> Unit): LinearLayout {
        val out = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setBackgroundResource(out.resourceId)
            build()
        }
    }

    // ---------- 执行动作 ----------

    /** 点脚本：走 TriggerManager 统一入口后台执行，Toast 反馈（收起由调用方负责）。 */
    private fun runScript(scriptId: Long, name: String) {
        Toast.makeText(this, "已触发：$name", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            try {
                triggerManager.fire(
                    applicationContext,
                    scriptId,
                    TriggerManager.TYPE_MANUAL_FLOATING,
                    mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_FLOATING)
                )
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@FloatingBubbleService, "触发失败：$name", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** 录制槽：开始/停止录制（停止会触发静默泛化生成脚本），Toast 反馈。分支以实时状态为准。 */
    private fun toggleRecord() {
        scope.launch(Dispatchers.IO) {
            try {
                val starting = !RecordControl.isRecording(applicationContext)
                if (starting) RecordControl.start(applicationContext) else RecordControl.stop(applicationContext)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@FloatingBubbleService,
                        if (starting) "开始录制：去正常操作一遍，回这里或通知栏停止"
                        else "已停止录制，泛化生成脚本中…",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "录制状态切换失败", t)
            }
        }
    }

    /** 点应用：pyassist://webapp/<appId> 深链拉起 MainActivity 直达容器页。 */
    private fun openWebApp(appId: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("pyassist://webapp/" + Uri.encode(appId)), this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "打开 WebApp 失败: $appId", t)
        }
    }

    /** 拉起主界面。 */
    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 收起二级列表卡（幂等）：移除视图、清状态引用、顺手收键盘。 */
    private fun hideMenu() {
        menuView?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
        removeViewSafely(menuView)
        menuView = null
        listColumn = null
        listScroll = null
        tabScriptView = null
        tabAppView = null
    }

    // ---------- 视图工具 ----------

    /** 按压反馈：alpha 0.7（用于不便挂 ripple 背景的小按钮；返回 false 不影响点击）。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun alphaPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.alpha = 0.7f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 1f
            }
            false
        }
    }

    /** 面板/弹层统一窗口参数：可获焦 + 卡外触摸穿透并监听 OUTSIDE；毛玻璃可用时叠加 BLUR_BEHIND。 */
    private fun overlayParams(width: Int, x: Int, y: Int): WindowManager.LayoutParams {
        val p = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        )
        if (blurAvailable()) {
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            p.blurBehindRadius = dp(BLUR_RADIUS_DP)
        }
        p.gravity = Gravity.TOP or Gravity.START
        p.x = x
        p.y = y
        return p
    }

    /** 面板底色：毛玻璃可用时用 0x99 系底色，否则回落深色渐变；统一 18dp 圆角 + 1dp 描边。 */
    private fun panelBackground(): GradientDrawable {
        val blur = blurAvailable()
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                if (blur) C_PANEL_BG_TOP_BLUR else C_PANEL_BG_TOP,
                if (blur) C_PANEL_BG_BOTTOM_BLUR else C_PANEL_BG_BOTTOM
            )
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), 0x33FFFFFF)
        }
    }

    /** 毛玻璃可用性：API 31+ 且系统跨窗口模糊开启（省电/开发者选项可关掉，关掉回落不透明底色）。 */
    private fun blurAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && windowManager.isCrossWindowBlurEnabled

    /** 面板/弹层垂直位置：以把手 y 居中并 clamp 在屏内。 */
    private fun anchoredY(totalH: Int): Int {
        val handleCenter = (handleParams?.y ?: dp(200)) + dp(HANDLE_HEIGHT_DP) / 2
        return (handleCenter - totalH / 2).coerceIn(0, (screenHeight() - totalH).coerceAtLeast(0))
    }

    /** 同侧贴边 x（把手/一级面板用）。 */
    private fun edgeX(width: Int): Int = if (handleOnLeft) 0 else screenWidth() - width

    /** 二级列表卡/弹层 x：同侧但向内让开一级面板宽度（展开二级不收一级，避免互相遮挡）。 */
    private fun innerX(width: Int): Int =
        if (handleOnLeft) dp(PANEL_WIDTH_DP) + dp(6)
        else (screenWidth() - width - dp(PANEL_WIDTH_DP) - dp(6)).coerceAtLeast(dp(6))

    /** 以固定宽测量内容高度（ScrollView 高度封顶与锚定居中用；内容全代码构建可测）。 */
    private fun measureHeight(view: View, widthPx: Int): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return view.measuredHeight
    }

    private fun circleBg(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    /** 虚线圆（空槽/失效槽）：1dp 虚线描边。 */
    private fun dashCircle(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1), color, dp(4).toFloat(), dp(3).toFloat())
        }

    /** 徽章渐变底的深色端（同色压暗，保持色相）。 */
    private fun darker(color: Int): Int = Color.argb(
        Color.alpha(color),
        (Color.red(color) * 0.72f).toInt(),
        (Color.green(color) * 0.72f).toInt(),
        (Color.blue(color) * 0.72f).toInt()
    )

    private fun removeViewSafely(view: View?) {
        if (view != null && view.isAttachedToWindow) {
            try {
                windowManager.removeView(view)
            } catch (_: IllegalArgumentException) {
                // 视图已被移除，忽略
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    companion object {
        private const val TAG = "FloatingBubble"

        // ── 边栏把手 ──
        private const val HANDLE_HOT_WIDTH_DP = 24     // 热区宽（视觉细、抓握宽）
        private const val HANDLE_BAR_WIDTH_DP = 5      // 竖条视觉宽
        private const val HANDLE_HEIGHT_DP = 110
        private const val HANDLE_IDLE_ALPHA = 0.45f    // 闲置 alpha（触摸中 1.0）
        private const val HANDLE_EXPAND_DX_DP = 28     // 横滑展开阈值（方向须朝屏内）
        private const val BUBBLE_SIZE_DP = 46          // 旧圆球直径：仅用于旧 KEY_BUBBLE_X 迁移判侧

        // 把手手势模式（同一 OnTouchListener 内轴向裁决：先超阈值者锁定）
        private const val MODE_IDLE = 0
        private const val MODE_DRAG = 1
        private const val MODE_EXPANDED = 2

        // ── 一级面板 / 弹层 ──
        private const val PANEL_WIDTH_DP = 92
        private const val PANEL_MAX_HEIGHT_RATIO = 0.7f   // 面板内容超屏高 70% 时内部滚动
        private const val POPUP_MAX_HEIGHT_RATIO = 0.6f
        private const val PANEL_ANIM_IN_MS = 220L
        private const val PANEL_ANIM_OUT_MS = 150L
        private const val BLUR_RADIUS_DP = 20             // API 31+ 毛玻璃半径
        private const val SLOT_COUNT = 6
        private const val SLOT_RECORD = 5
        private const val SLOT_VOICE = 6

        /** 槽位绑定值：动作类（其余为 script:<id> / webapp:<appId> / scene:<id>）。 */
        private const val BIND_ACTION_RECORD = "action:record"
        private const val BIND_ACTION_VOICE = "action:voice"

        // 菜单配色（与语音悬浮卡片 VoiceWakeOverlay 同一套深色玻璃质感；品牌蓝紫 = LiquidTokens.AccentBlue/AccentPurple 同源）
        private const val C_ACCENT_BLUE = 0xFF6E9BFF.toInt()
        private const val C_ACCENT_PURPLE = 0xFFB47AFF.toInt()
        private const val C_ACCENT_CYAN = 0xFF4ECDE6.toInt()
        private const val C_ACCENT_AMBER = 0xFFFFB74D.toInt()
        private const val C_RECORD_RED = 0xFFFF5252.toInt()
        private const val C_PANEL_BG_TOP = 0xF2262B36.toInt()
        private const val C_PANEL_BG_BOTTOM = 0xF216181F.toInt()
        private const val C_PANEL_BG_TOP_BLUR = 0x99262B36.toInt()     // 毛玻璃可用时的面板底色（0x99 系）
        private const val C_PANEL_BG_BOTTOM_BLUR = 0x9916181F.toInt()
        private const val C_ROW_BG = 0xFF2A2F3A.toInt()
        private const val C_BADGE_PY = 0xFF3D8BFD.toInt()
        private const val C_BADGE_JS = 0xFFE8A33D.toInt()
        private const val C_TEXT_DIM = 0xFF8A8F9C.toInt()
        private const val C_TEXT_FAINT = 0xFF5A5F6E.toInt()
        private const val C_DIVIDER = 0x3DFFFFFF                       // 细分隔线 24% 白

        const val PREFS_NAME = "pyassist_prefs"
        const val KEY_FLOATING_ENABLED = "floating_enabled"
        const val EXTRA_SHOW_MENU = "show_menu"
        private const val KEY_BUBBLE_X = "floating_bubble_x"
        private const val KEY_BUBBLE_Y = "floating_bubble_y"

        /** 槽位绑定 prefs 键前缀（float_slot_1..6）；缺省键 = 默认绑定，用户换回默认 = 删键。 */
        private const val KEY_SLOT_PREFIX = "float_slot_"

        fun prefs(ctx: Context): SharedPreferences =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** 设置页开关用：启动悬浮球服务（调用前需已确认 canDrawOverlays）。 */
        fun start(ctx: Context) = ctx.startService(Intent(ctx, FloatingBubbleService::class.java))

        /** 设置页开关用：停止悬浮球服务。 */
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, FloatingBubbleService::class.java))
    }
}
