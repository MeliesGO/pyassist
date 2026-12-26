package com.pyassist.api

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray

/**
 * Python→Kotlin：全局弹窗（TYPE_APPLICATION_OVERLAY 悬浮窗卡片），
 * 脚本在任何 App 上方展示信息用。需要悬浮窗权限（设置页"悬浮球"行可开）。
 * 同一时间只保留一张卡片，再次 show 会替换旧的。
 */
class PopupApi(private val ctx: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var currentView: View? = null
    private var autoDismiss: Runnable? = null
    // 展示型卡片的标题/正文引用，popup.update 原位更新用
    private var cardTitleTv: TextView? = null
    private var cardBodyTv: TextView? = null

    /** dp 换算（所有弹窗内部共用）。 */
    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics
    ).toInt()

    /**
     * 展示全局弹窗。
     * @param timeoutSec >0 到时自动关闭；=0 常驻直到点按卡片关闭
     * @param actionsJson 按钮动作 JSON 数组 [{"label","action","arg"}]：
     *   action="copy"（复制 arg 到剪贴板）/"run"（运行 id=arg 的脚本，extras 带 trigger=popup）/"dismiss"（仅关闭）。
     *   空数组/空串 = 无按钮（点卡片任意处关闭）。点按钮执行动作后弹窗自动关闭。
     * @return false = 无悬浮窗权限
     */
    fun show(title: String, text: String, timeoutSec: Int, actionsJson: String): Boolean {
        PermissionGate.check("popup")
        if (!Settings.canDrawOverlays(ctx)) return false
        handler.post { showInternal(title, text, timeoutSec, parseActions(actionsJson)) }
        return true
    }

    /** 立即关闭当前弹窗（无弹窗时无副作用）。 */
    fun dismiss() {
        PermissionGate.check("popup")
        handler.post { dismissInternal() }
    }

    /** 一个按钮动作：label 显示文本，action 动作类型，arg 动作参数，extras 运行脚本时附加的参数。 */
    private data class PopupAction(
        val label: String,
        val action: String,
        val arg: String,
        val extras: Map<String, String> = emptyMap()
    )

    /** 解析按钮 JSON；非法返回空列表（不阻塞弹窗）。 */
    private fun parseActions(actionsJson: String): List<PopupAction> {
        if (actionsJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(actionsJson)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val extrasObj = o.optJSONObject("extras")
                val extras = extrasObj?.let { ex ->
                    ex.keys().asSequence().associateWith { k -> ex.optString(k) }
                } ?: emptyMap()
                PopupAction(
                    o.optString("label"),
                    o.optString("action"),
                    o.optString("arg"),
                    extras
                )
            }.filter { it.label.isNotEmpty() }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    /** 执行按钮动作：copy 写剪贴板 / run 走 TriggerManager（合并 extras）/ dismiss 无操作；随后统一关闭弹窗。 */
    private fun runAction(action: PopupAction) {
        when (action.action) {
            "copy" -> {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("pyassist", action.arg))
                android.widget.Toast.makeText(ctx, "已复制：${action.arg.take(30)}", android.widget.Toast.LENGTH_SHORT).show()
            }
            "run" -> {
                val scriptId = action.arg.toLongOrNull()
                if (scriptId != null) {
                    val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
                        ctx, com.pyassist.di.AppEntryPoint::class.java
                    )
                    kotlinx.coroutines.runBlocking {
                        entryPoint.triggerManager().fire(
                            ctx, scriptId, com.pyassist.trigger.TriggerManager.TYPE_MANUAL_RUN,
                            mapOf(com.pyassist.trigger.TriggerManager.KEY_TRIGGER to "popup") + action.extras
                        )
                    }
                }
            }
        }
        dismissInternal()
    }

    /**
     * 弹输入框并**阻塞等待**用户输入（调用方是 :py 执行线程，允许阻塞）。
     * @param numeric true 时弹数字键盘（金额/分钟等场景）
     * @return 用户输入的文本；用户取消/超时/无权限返回 null（Python 侧 None）
     */
    fun ask(title: String, hint: String, defaultText: String, timeoutSec: Int, numeric: Boolean): String? {
        PermissionGate.check("popup")
        if (!Settings.canDrawOverlays(ctx)) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = arrayOfNulls<String>(1)
        handler.post {
            showInputInternal(title, hint, defaultText, timeoutSec, numeric) { text ->
                result[0] = text
                latch.countDown()
            }
        }
        latch.await(timeoutSec + 10L, java.util.concurrent.TimeUnit.SECONDS)
        handler.post { dismissInternal() }
        return result[0]
    }

    /**
     * 弹确认框并**阻塞等待**：确定返回 "ok"，取消返回 "cancel"，超时/无权限返回 null。
     */
    fun confirm(title: String, text: String, timeoutSec: Int, okLabel: String, cancelLabel: String): String? {
        PermissionGate.check("popup")
        if (!Settings.canDrawOverlays(ctx)) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = arrayOfNulls<String>(1)
        handler.post {
            showConfirmInternal(title, text, timeoutSec, okLabel, cancelLabel) { r ->
                result[0] = r
                latch.countDown()
            }
        }
        latch.await(timeoutSec + 10L, java.util.concurrent.TimeUnit.SECONDS)
        handler.post { dismissInternal() }
        return result[0]
    }

    /**
     * 三态确认框（agent mid 级危险工具用）并**阻塞等待**：在确定/取消之间多一个
     * 「本次任务都允许」按钮——确定返回 "ok"，都允许返回 "ok_all"，取消返回 "cancel"，
     * 超时/无权限返回 null。
     */
    fun confirmAllowAll(
        title: String, text: String, timeoutSec: Int,
        okLabel: String, okAllLabel: String, cancelLabel: String
    ): String? {
        PermissionGate.check("popup")
        if (!Settings.canDrawOverlays(ctx)) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = arrayOfNulls<String>(1)
        handler.post {
            showConfirmInternal(title, text, timeoutSec, okLabel, cancelLabel, okAllLabel) { r ->
                result[0] = r
                latch.countDown()
            }
        }
        latch.await(timeoutSec + 10L, java.util.concurrent.TimeUnit.SECONDS)
        handler.post { dismissInternal() }
        return result[0]
    }

    /**
     * 弹单选列表并**阻塞等待**：返回选项下标（0 起）；取消/超时/无权限返回 -1。
     */
    fun choose(title: String, optionsJson: String, timeoutSec: Int): Int {
        PermissionGate.check("popup")
        if (!Settings.canDrawOverlays(ctx)) return -1
        val options = parseOptions(optionsJson)
        if (options.isEmpty()) return -1
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = intArrayOf(-1)
        handler.post {
            showChooseInternal(title, options, timeoutSec) { i ->
                result[0] = i ?: -1
                latch.countDown()
            }
        }
        latch.await(timeoutSec + 10L, java.util.concurrent.TimeUnit.SECONDS)
        handler.post { dismissInternal() }
        return result[0]
    }

    /** 原位更新当前展示型卡片的标题/正文（空字符串表示不更新该项；卡片不存在时无效果）。 */
    fun update(title: String, text: String) {
        PermissionGate.check("popup")
        handler.post { updateInternal(title, text) }
    }

    private fun updateInternal(title: String, text: String) {
        if (title.isNotEmpty()) cardTitleTv?.text = title
        if (text.isNotEmpty()) cardBodyTv?.text = text
    }

    private fun parseOptions(optionsJson: String): List<String> = try {
        val arr = JSONArray(optionsJson)
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
    } catch (t: Throwable) {
        emptyList()
    }

    /** 输入弹窗内部实现：可聚焦窗口（要弹键盘），确定带回文本、取消带回 null。 */
    private fun showInputInternal(
        title: String, hint: String, defaultText: String, timeoutSec: Int, numeric: Boolean,
        onDone: (String?) -> Unit
    ) {
        dismissInternal()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics
        ).toInt()
        var finished = false
        fun finish(text: String?) {
            if (finished) return
            finished = true
            dismissInternal()
            onDone(text)
        }
        val input = android.widget.EditText(ctx).apply {
            setText(defaultText)
            this.hint = hint
            setSelectAllOnFocus(true)
            if (numeric) {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
            }
            elevation = dp(8).toFloat()
        }
        if (title.isNotEmpty()) {
            container.addView(TextView(ctx).apply {
                this.text = title
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
        container.addView(input)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(TextView(ctx).apply {
            text = "取消"
            setTextColor(Color.DKGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { finish(null) }
        })
        row.addView(TextView(ctx).apply {
            text = "确定"
            setTextColor(Color.rgb(0x5B, 0x4D, 0xC5))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { finish(input.text.toString()) }
        })
        container.addView(row)

        val lp = WindowManager.LayoutParams(
            (ctx.resources.displayMetrics.widthPixels * 0.86).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 输入弹窗需要焦点以弹键盘（与展示型弹窗的 FLAG_NOT_FOCUSABLE 不同）
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (ctx.resources.displayMetrics.heightPixels * 0.18).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        wm.addView(container, lp)
        currentView = container
        if (timeoutSec > 0) {
            val r = Runnable { finish(null) }
            autoDismiss = r
            handler.postDelayed(r, timeoutSec * 1000L)
        }
    }

    /** 确认框内部实现：标题 + 正文 + 确定/取消（okAllLabel 非空时中间多一个「都允许」按钮），
     *  阻塞回调 "ok"/"ok_all"/"cancel"/null（超时）。
     *  正文区包 ScrollView 并封顶 45% 屏高：agent 危险确认的长参数（>200 字符走全文通道）
     *  可在弹窗内滑动看全文，短文本测量表现与直挂 TextView 一致（高度=内容）。 */
    private fun showConfirmInternal(
        title: String, text: String, timeoutSec: Int, okLabel: String, cancelLabel: String,
        okAllLabel: String? = null,
        onDone: (String?) -> Unit
    ) {
        dismissInternal()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                var finished = false
        fun finish(r: String?) {
            if (finished) return
            finished = true
            dismissInternal()
            onDone(r)
        }
        val container = baseCard()
        container.addView(titleTv(title))
        val maxBodyH = (ctx.resources.displayMetrics.heightPixels * 0.45f).toInt()
        val bodyScroll = object : android.widget.ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(maxBodyH, View.MeasureSpec.AT_MOST)
                )
            }
        }
        bodyScroll.addView(bodyTv(text))
        container.addView(bodyScroll)
        container.addView(buttonRow().apply {
            addView(btn(cancelLabel.ifEmpty { "取消" }, false) { finish("cancel") })
            if (!okAllLabel.isNullOrEmpty()) {
                addView(btn(okAllLabel, false) { finish("ok_all") })
            }
            addView(btn(okLabel.ifEmpty { "确定" }, true) { finish("ok") })
        })
        addOverlay(wm, container, focusable = false)
        if (timeoutSec > 0) {
            val r = Runnable { finish(null) }
            autoDismiss = r
            handler.postDelayed(r, timeoutSec * 1000L)
        }
    }

    /** 单选列表内部实现：标题 + 选项行（超出可滚）+ 取消；点选项带回下标。 */
    private fun showChooseInternal(
        title: String, options: List<String>, timeoutSec: Int,
        onDone: (Int?) -> Unit
    ) {
        dismissInternal()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                var finished = false
        fun finish(i: Int?) {
            if (finished) return
            finished = true
            dismissInternal()
            onDone(i)
        }
        val container = baseCard()
        container.addView(titleTv(title))
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        options.forEachIndexed { i, opt ->
            list.addView(TextView(ctx).apply {
                this.text = opt
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener { finish(i) }
            })
        }
        container.addView(android.widget.ScrollView(ctx).apply { addView(list) })
        container.addView(buttonRow().apply {
            addView(btn("取消", false) { finish(null) })
        })
        addOverlay(wm, container, focusable = false)
        if (timeoutSec > 0) {
            val r = Runnable { finish(null) }
            autoDismiss = r
            handler.postDelayed(r, timeoutSec * 1000L)
        }
    }

    private fun buttonRow(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(0, dp(10), 0, 0)
    }

    private fun baseCard(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(16), dp(20), dp(12))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(16).toFloat()
        }
        elevation = dp(8).toFloat()
    }

    private fun titleTv(title: String): TextView = TextView(ctx).apply {
        this.text = title
        setTextColor(Color.BLACK)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun bodyTv(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.DKGRAY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(0, dp(6), 0, 0)
    }

    private fun btn(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = label
            setTextColor(if (primary) Color.rgb(0x5B, 0x4D, 0xC5) else Color.DKGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            if (primary) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onClick() }
        }

    /** 把容器挂到悬浮窗；focusable=false 时触摸穿透给下层 App（展示/确认/选择型用）。 */
    private fun addOverlay(wm: WindowManager, view: View, focusable: Boolean) {
        val lp = WindowManager.LayoutParams(
            (ctx.resources.displayMetrics.widthPixels * 0.86).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            if (focusable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (ctx.resources.displayMetrics.heightPixels * 0.14).toInt()
        }
        wm.addView(view, lp)
        currentView = view
    }

    private fun showInternal(title: String, text: String, timeoutSec: Int, actions: List<PopupAction>) {
        dismissInternal()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = buildCard(title, text, actions)
        val lp = WindowManager.LayoutParams(
            (ctx.resources.displayMetrics.widthPixels * 0.86).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 不抢焦点：卡片本身可点（关闭），卡片外的触摸穿透给下层 App
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (ctx.resources.displayMetrics.heightPixels * 0.12).toInt()
        }
        view.setOnClickListener { dismissInternal() }
        wm.addView(view, lp)
        currentView = view
        if (timeoutSec > 0) {
            val r = Runnable { dismissInternal() }
            autoDismiss = r
            handler.postDelayed(r, timeoutSec * 1000L)
        }
    }

    private fun dismissInternal() {
        autoDismiss?.let { handler.removeCallbacks(it) }
        autoDismiss = null
        cardTitleTv = null
        cardBodyTv = null
        currentView?.let {
            runCatching {
                (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it)
            }
        }
        currentView = null
    }

    /** 代码构建卡片视图（不用 XML 布局）：圆角白底，标题加粗 + 正文 + 可选按钮行。 */
    private fun buildCard(title: String, text: String, actions: List<PopupAction>): View {
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics
        ).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
            }
            elevation = dp(8).toFloat()
        }
        if (title.isNotEmpty()) {
            container.addView(TextView(ctx).apply {
                this.text = title
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                cardTitleTv = this
            })
        }
        if (text.isNotEmpty()) {
            container.addView(TextView(ctx).apply {
                this.text = text
                setTextColor(Color.DKGRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, dp(6), 0, 0)
                cardBodyTv = this
            })
        }
        if (actions.isNotEmpty()) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            actions.forEach { action ->
                row.addView(TextView(ctx).apply {
                    this.text = action.label
                    setTextColor(Color.rgb(0x5B, 0x4D, 0xC5))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setOnClickListener { runAction(action) }
                })
            }
            container.addView(row)
        }
        return container
    }
}
