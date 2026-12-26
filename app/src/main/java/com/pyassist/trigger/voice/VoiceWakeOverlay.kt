package com.pyassist.trigger.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sin

/**
 * 语音唤醒悬浮卡片（Step 15 初版 / Step 22 重构 v2）：唤醒时在屏幕底部其他 App 上方弹出助手卡片。
 *
 * v2 信息结构：
 * - 卡片头：助手名 + 四段引擎摘要（唤醒/识别/意图/播报 各占在线或离线）+ 关闭按钮
 * - 阶段进度行：聆听 → 解析 → 播报，三段各 待办(暗)/进行(呼吸闪烁)/完成(绿) 三态
 * - 对话区：「你：<指令>」+「{人格名}：<回复>」，回复经 [VOICE_STREAM] 流式行边生成边上屏，
 *   解决本地/推理模型响应慢时「不知道还在不在跑」的问题
 * - 结果副行：执行结果（「已启动脚本：XX」「已创建脚本：XX」）
 *
 * 代码构建原生 View（非 Compose），原因同 FloatingBubbleService：Service 里挂 ComposeView
 * 要手工维护整套生命周期，不值；项目禁令针对 XML 布局/ViewBinding，代码构建不违反。
 */
class VoiceWakeOverlay(private val context: Context) {

    /** 链路阶段（阶段进度行三态展示）。 */
    private enum class Stage { LISTEN, THINK, SPEAK }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private var root: View? = null
    private var stageViews: List<TextView> = emptyList()
    private var listenRow: View? = null
    private var waveView: WaveView? = null
    private var dotsView: DotsView? = null
    private var youText: TextView? = null
    private var replyText: TextView? = null
    private var statusText: TextView? = null
    private var titleText: TextView? = null

    /** 当前人格名缓存（语音通道用全局当前卡）。PersonaStore 走 Room、未开主线程查询，
     *  只能后台线程取库、主线程读缓存；未就绪时回落内置默认名「伊迪丝」。 */
    @Volatile
    private var personaNameCache: String? = null

    /** 当前阶段（null=未开始）；已完成到第几阶段由 stageDoneUpTo 记录。 */
    private var currentStage: Stage? = null
    private var stageDoneUpTo = -1

    private val hideRunnable = Runnable { hide() }

    /** 确保卡片已上屏（测试按钮等不走唤醒的路径也要能直接弹）。 */
    private fun ensureShown(): Boolean {
        ensureView()
        return root != null
    }

    /** 聆听态：声波动画 +「正在聆听…」。 */
    fun showListening() {
        if (!ensureShown()) return
        refreshPersonaName()  // 语音会话开始即刷新人格名（异步，回复行到达时一般已就绪）
        currentStage = Stage.LISTEN
        stageDoneUpTo = -1
        listenRow?.visibility = View.VISIBLE
        waveView?.setRunning(true)
        youText?.visibility = View.GONE
        replyText?.visibility = View.GONE
        showStatus("")
        refreshStages()
        pop()
    }

    /** 已捕获指令：对话区上「你：…」，聆听行收起。 */
    fun showCommand(command: String) {
        if (!ensureShown()) return
        markDone(Stage.LISTEN)
        listenRow?.visibility = View.GONE
        waveView?.setRunning(false)
        youText?.apply {
            text = "你：$command"
            visibility = View.VISIBLE
        }
        replyText?.apply {
            text = "${personaName()}：…"
            visibility = View.VISIBLE
        }
    }

    /** 解析中（指令已收到，LLM 工作）：收起聆听行，阶段行进入解析态。 */
    fun showProcessing() {
        if (!ensureShown()) return
        listenRow?.visibility = View.GONE
        waveView?.setRunning(false)
        enterStage(Stage.THINK)
    }

    /** 流式回复上屏（LLM 边生成边更新，文本只会变长）。 */
    fun showStream(content: String) {
        if (!ensureShown()) return
        if (currentStage == Stage.LISTEN || currentStage == null) enterStage(Stage.THINK)
        replyText?.apply {
            text = "${personaName()}：$content▌"
            visibility = View.VISIBLE
        }
    }

    /** 助手最终回复（[VOICE_SAY] 行；覆盖流式游标）。 */
    fun showReply(reply: String) {
        if (!ensureShown()) return
        replyText?.apply {
            text = "${personaName()}：$reply"
            visibility = View.VISIBLE
        }
    }

    /** 阶段上报（Python 侧 [VOICE_STAGE] 行）：think/codegen/speak。 */
    fun showStage(stage: String) {
        if (!ensureShown()) return
        when (stage) {
            "think", "codegen" -> enterStage(Stage.THINK)
            "speak" -> enterStage(Stage.SPEAK)
        }
    }

    /** 链路结束（dispatcher busy 归 false）：全部阶段打勾。 */
    fun showDone() {
        if (root == null) return  // 收起后不再为完成态单独弹出
        currentStage = null
        stageDoneUpTo = Stage.entries.size - 1
        dotsView?.setRunning(false)
        refreshStages()
    }

    /** 执行结果副行（「已启动脚本：每日一句」「已创建脚本：喝水提醒」等）；不动对话区。 */
    fun showStatus(status: String) {
        if (root == null) return  // 副行不单独拉起卡片
        statusText?.apply {
            text = status
            visibility = if (status.isBlank()) View.GONE else View.VISIBLE
        }
    }

    /** 收起（幂等）。 */
    fun hide() {
        handler.removeCallbacks(hideRunnable)
        root?.let {
            try {
                wm.removeView(it)
            } catch (_: Throwable) {
            }
        }
        root = null
        stageViews = emptyList()
        listenRow = null
        waveView = null
        dotsView = null
        youText = null
        replyText = null
        statusText = null
        titleText = null
        currentStage = null
        stageDoneUpTo = -1
    }

    /** delayMs 后自动收起（重复调用会重置计时）。 */
    fun scheduleHide(delayMs: Long) {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, delayMs)
    }

    // ─── 内部 ───

    /** 人格名（缓存直读；未就绪回落内置默认名）。 */
    private fun personaName(): String = personaNameCache ?: "伊迪丝"

    /** 异步刷新人格名（PersonaStore.current 走 Room，禁主线程）；就绪后回填卡片标题。 */
    private fun refreshPersonaName() {
        Thread {
            val name = runCatching { com.pyassist.data.PersonaStore.current(context).name }.getOrNull()
            if (name != null) {
                personaNameCache = name
                handler.post { titleText?.text = name }
            }
        }.start()
    }

    /** 进入某阶段：之前的阶段全部打勾，当前阶段呼吸闪烁。 */
    private fun enterStage(stage: Stage) {
        currentStage = stage
        stageDoneUpTo = stage.ordinal - 1
        refreshStages()
    }

    private fun markDone(stage: Stage) {
        if (stage.ordinal > stageDoneUpTo) stageDoneUpTo = stage.ordinal
        refreshStages()
    }

    /** 刷新阶段行三态（暗 / 琥珀呼吸 / 绿）。 */
    private fun refreshStages() {
        stageViews.forEachIndexed { i, tv ->
            when {
                i <= stageDoneUpTo -> {
                    tv.setTextColor(C_ACCENT_GREEN.toInt())
                    tv.alpha = 1f
                }
                currentStage != null && i == currentStage!!.ordinal -> {
                    tv.setTextColor(C_ACCENT_AMBER.toInt())
                    pulse(tv)
                }
                else -> {
                    tv.setTextColor(0xFF5A5F6E.toInt())
                    tv.alpha = 1f
                }
            }
        }
        // 解析阶段的圆点动画挂在回复区左侧？简化：dots 只在聆听行用不上，解析态由阶段行闪烁表达
    }

    /** 阶段标签呼吸闪烁（先取消旧动画防叠加）。 */
    private fun pulse(tv: TextView) {
        stageViews.forEach { it.animate().cancel() }
        tv.animate().alpha(0.35f).setDuration(450).withEndAction {
            tv.animate().alpha(1f).setDuration(450).withEndAction {
                if (currentStage != null && stageViews.indexOf(tv) == currentStage!!.ordinal) pulse(tv)
            }.start()
        }.start()
    }

    /** 轻微弹入反馈。 */
    private fun pop() {
        root?.animate()?.cancel()
        root?.scaleX = 0.96f
        root?.scaleY = 0.96f
        root?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.setInterpolator(OvershootInterpolator(2f))?.start()
    }

    /** 四段引擎配置摘要（卡片头常驻）：唤醒 / 识别 / 意图 / 播报。 */
    private fun engineSummary(): String {
        val p = VoiceWakeService.prefs(context)
        val wake = if (p.getString(VoiceWakeService.KEY_WAKE_ENGINE, VoiceWakeService.WAKE_ENGINE_SPEECH) == VoiceWakeService.WAKE_ENGINE_KWS) "离线唤醒" else "在线唤醒"
        val asr = if (p.getString(VoiceWakeService.KEY_ASR_ENGINE, VoiceWakeService.ASR_ENGINE_SYSTEM) == VoiceWakeService.ASR_ENGINE_OFFLINE) "离线识别" else "在线识别"
        val llm = if (VoiceWakeService.llmProvider(p) == VoiceWakeService.LLM_PROVIDER_OLLAMA) "Ollama" else "OpenAI"
        val tts = if (p.getString(VoiceWakeService.KEY_TTS_ENGINE, VoiceWakeService.TTS_ENGINE_MIMO) == VoiceWakeService.TTS_ENGINE_LOCAL) "本地合成" else "云端合成"
        return "$wake · $asr · $llm · $tts"
    }

    private fun ensureView() {
        if (root != null) return
        val dm = context.resources.displayMetrics
        val density = dm.density
        fun dp(v: Float) = (v * density).toInt()

        // ── 卡片头 ──
        val avatar = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(C_ACCENT_BLUE.toInt(), 0xFFB47AFF.toInt())  // 品牌蓝紫 = LiquidTokens.AccentBlue/AccentPurple 同源
            ).apply { shape = GradientDrawable.OVAL }
        }
        val title = TextView(context).apply {
            text = personaName()  // 当前人格名（异步刷新后由 refreshPersonaName 回填）
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val engines = TextView(context).apply {
            text = engineSummary()
            setTextColor(0xFF8A8F9C.toInt())
            textSize = 10f
        }
        val close = TextView(context).apply {
            text = "✕"
            setTextColor(0xFF8A8F9C.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setOnClickListener { hide() }
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(avatar, LinearLayout.LayoutParams(dp(14f), dp(14f)))
            addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8f) })
            addView(engines, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10f) })
            addView(close, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        }

        // ── 阶段进度行：聆听 → 解析 → 播报 ──
        val stageNames = listOf("聆听", "解析", "播报")
        val stageTvs = stageNames.map { name ->
            TextView(context).apply {
                text = "● $name"
                textSize = 10f
                setTextColor(0xFF5A5F6E.toInt())
            }
        }
        val stageRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            stageTvs.forEachIndexed { i, tv ->
                if (i > 0) addView(TextView(context).apply {
                    text = " → "
                    textSize = 10f
                    setTextColor(0xFF3A3F4C.toInt())
                })
                addView(tv)
            }
        }

        // ── 聆听行（仅聆听态可见）──
        val wave = WaveView(context)
        val listenLabel = TextView(context).apply {
            text = "正在聆听，请说指令…"
            setTextColor(Color.WHITE)
            textSize = 15f
        }
        val listen = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(wave, LinearLayout.LayoutParams(dp(30f), dp(22f)))
            addView(listenLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10f) })
        }

        // ── 对话区 ──
        val you = TextView(context).apply {
            setTextColor(C_ACCENT_CYAN.toInt())
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        val reply = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 5
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        val dots = DotsView(context).apply { visibility = View.GONE }

        // ── 结果副行 ──
        val status = TextView(context).apply {
            setTextColor(0xFFB0B6C4.toInt())
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(12f), dp(12f), dp(14f))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF2262B36.toInt(), 0xF216181F.toInt())
            ).apply {
                cornerRadius = dp(20f).toFloat()
                setStroke(dp(0.5f), 0x33FFFFFF)
            }
            addView(header)
            addView(stageRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
            addView(listen, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })
            addView(you, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })
            addView(reply, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
            addView(dots, LinearLayout.LayoutParams(dp(30f), dp(16f)))
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        }
        val params = WindowManager.LayoutParams(
            dm.widthPixels - dp(24f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 不抢焦点、卡外触摸穿透给下层 App、点 ✕ 可收起
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(56f)
        }
        try {
            wm.addView(card, params)
            root = card
            stageViews = stageTvs
            listenRow = listen
            waveView = wave
            dotsView = dots
            youText = you
            replyText = reply
            statusText = status
            titleText = title
            refreshPersonaName()  // 卡片上屏即刷新人格名（覆盖直接弹卡不走唤醒的路径）
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "悬浮卡片添加失败（检查悬浮窗权限）", t)
        }
    }

    /** 声波动画：4 根圆头竖条按正弦相位起伏；setRunning(false) 时静止为低点。 */
    private class WaveView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_ACCENT_BLUE.toInt()
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3f * density
        }
        private var phase = 0f
        private var running = false
        private val animator = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        fun setRunning(value: Boolean) {
            if (value == running) return
            running = value
            if (value) animator.start() else {
                animator.cancel()
                invalidate()
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val barCount = 4
            val gap = 4f * density
            val totalW = barCount * paint.strokeWidth + (barCount - 1) * gap
            var x = (width - totalW) / 2f + paint.strokeWidth / 2f
            val midY = height / 2f
            val minH = 3f * density
            val maxH = height * 0.85f
            for (i in 0 until barCount) {
                val h = if (running) {
                    val s = (sin(phase + i * 0.9f) + 1f) / 2f
                    minH + (maxH - minH) * s
                } else minH
                canvas.drawLine(x, midY - h / 2f, x, midY + h / 2f, paint)
                x += paint.strokeWidth + gap
            }
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }
    }

    /** 解析中动画：3 个圆点依次起伏（备用；阶段行呼吸闪烁为主反馈）。 */
    private class DotsView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C_ACCENT_AMBER.toInt() }
        private var phase = 0f
        private var running = false
        private val animator = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = 1000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        fun setRunning(value: Boolean) {
            if (value == running) return
            running = value
            if (value) animator.start() else {
                animator.cancel()
                invalidate()
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val r = 3f * density
            val gap = 8f * density
            val totalW = 3 * r * 2 + 2 * gap
            var cx = (width - totalW) / 2f + r
            val midY = height / 2f
            for (i in 0 until 3) {
                val lift = if (running) {
                    val s = (sin(phase + i * 1.1f) + 1f) / 2f
                    s * 4f * density
                } else 0f
                paint.alpha = if (running) 160 + ((sin(phase + i * 1.1f) + 1f) / 2f * 95).toInt() else 120
                canvas.drawCircle(cx, midY - lift, r, paint)
                cx += r * 2 + gap
            }
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }
    }

    companion object {
        private const val TAG = "VoiceWakeOverlay"

        // 状态色（Color 长整型常量，用前 .toInt()）
        private const val C_ACCENT_BLUE = 0xFF6E9BFF
        private const val C_ACCENT_CYAN = 0xFF4ECDE6
        private const val C_ACCENT_AMBER = 0xFFFFB74D
        private const val C_ACCENT_GREEN = 0xFF69DB7C
    }
}
