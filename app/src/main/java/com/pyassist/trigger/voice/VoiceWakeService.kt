package com.pyassist.trigger.voice

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 语音唤醒前台服务（Step 15）：SpeechRecognizer 持续监听，命中唤醒词（默认「小P」及谐音）
 * 后提示音+震动；唤醒词后面的剩余文本直接当指令，否则进入 8 秒指令收集窗口，下一句为指令。
 * 指令交给 VoiceCommandDispatcher（LLM 解析+TTS 播报在 :py 进程脚本内完成）。
 *
 * 识别循环：onResults/onError 后自动重启监听，连续错误指数退避（0.5s→8s 封顶）。
 * 指令执行期间（dispatcher.busy）暂停识别，避免助手自己的 TTS 播报被麦克风回采造成自激。
 */
class VoiceWakeService : Service() {

    private lateinit var dispatcher: VoiceCommandDispatcher
    private lateinit var executionBus: com.pyassist.engine.ExecutionBus
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null

    /** 是否期望处于监听中（busy 暂停/服务销毁时会置 false）。 */
    @Volatile
    private var wantListening = false

    /** 是否已有进行中的识别会话（防双重 startListening → ERROR_CLIENT 风暴；真机验证）。 */
    private var sessionActive = false

    /** 指令收集窗口截止时间（elapsedRealtime）；0 = 未唤醒，等待唤醒词。 */
    private var awakeUntil = 0L

    /**
     * 脚本语音问答（pyassist.voice.ask/listen）应答捕获：token 非空期间，
     * 下一句识别文本直接写入 filesDir/voice_answers/<token>.txt 供脚本轮询取回，不查唤醒词。
     */
    private var answerToken: String? = null
    private var answerUntil = 0L

    /** 连续识别错误次数（退避用）。 */
    private var consecutiveErrors = 0

    private var toneGenerator: ToneGenerator? = null

    /** [VOICE_ASK] 行拼接缓冲（按 logId）；对应执行到达终态时即清除。 */
    private val askLineBuffers = HashMap<Long, StringBuilder>()

    /** 唤醒悬浮条（仿小爱同学）：仅 prefs 开启且悬浮窗权限在手时才真正弹出。 */
    private lateinit var overlay: VoiceWakeOverlay

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 第一优先级转前台：FGS 有 10s 时限，任何可能阻塞的 IPC 都必须排在 startForeground 之后
        // （真机教训：HyperOS 上 SpeechRecognizer 可用性查询/创建可能长时间阻塞，
        //  先 startForeground 再初始化，否则 ForegroundServiceDidNotStartInTime 崩调用方进程）
        startForegroundNow("语音助手启动中…")
        Log.i(TAG, "服务已创建并转前台")

        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        dispatcher = entryPoint.voiceDispatcher()
        executionBus = entryPoint.executionBus()

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "麦克风权限未授予，服务退出")
            Toast.makeText(this, "语音助手需要麦克风权限", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        updateNotification("正在聆听唤醒词「${currentWakeWord()}」")
        toneGenerator = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        } catch (t: Throwable) {
            Log.w(TAG, "ToneGenerator 创建失败", t)
            null
        }
        // 候选识别组件：系统默认 + 设备上全部识别服务；致命错误按序轮换
        // （真机实测：HyperOS 默认指向小米 mibrain，会对自家权限校验回 ERROR_INSUFFICIENT_PERMISSIONS，
        //  必须能轮换到 Google 识别服务）
        buildCandidates()
        if (!tryNextCandidate()) {
            Toast.makeText(this, "语音识别服务初始化失败", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        // 指令链路执行期间暂停识别（TTS 播报防回采），结束后恢复
        overlay = VoiceWakeOverlay(this)
        scope.launch {
            dispatcher.busy.collect { busy ->
                if (busy) {
                    pauseListening()
                    if (overlayVisible()) overlay.showProcessing()
                } else {
                    // P1 连续对话：语音指令且助手有回复 → 开 10s 追问窗口（不用再说唤醒词）；
                    // 聊天页（静默）/无回复（本地快速意图不算）不开窗
                    val canFollowUp = !dispatcher.silentMode.value &&
                        !dispatcher.lastReply.value.isNullOrBlank()
                    if (canFollowUp) {
                        awakeUntil = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS
                        if (overlayAllowed()) overlay.showListening()
                        if (isOfflineAsr()) startOfflineCapture(forCommand = true) else startListening()
                    } else {
                        resumeListening()
                    }
                    // 全链路完成：阶段行全勾，回复再留一阵给视线，然后收起悬浮条
                    overlay.showDone()
                    overlay.scheduleHide(if (canFollowUp) FOLLOW_UP_WINDOW_MS + 1000L else 3000L)
                }
            }
        }
        // 助手回复文本（Python 侧 [VOICE_SAY] 行）→ 悬浮条展示
        scope.launch {
            dispatcher.lastReply.collect { reply ->
                if (!reply.isNullOrEmpty() && dispatcher.busy.value && overlayVisible()) {
                    overlay.showReply(reply)
                }
            }
        }
        // 流式回复（[VOICE_STREAM] 行，边生成边上屏）
        scope.launch {
            dispatcher.streamText.collect { s ->
                if (!s.isNullOrEmpty() && dispatcher.busy.value && overlayVisible()) {
                    overlay.showStream(s)
                }
            }
        }
        // 链路阶段（[VOICE_STAGE] 行：think/codegen/speak）→ 阶段进度行
        scope.launch {
            dispatcher.stage.collect { st ->
                if (!st.isNullOrEmpty() && dispatcher.busy.value && overlayVisible()) {
                    overlay.showStage(st)
                }
            }
        }
        // 执行结果（「已启动脚本：XX」「已创建脚本：XX」）→ 悬浮条副行
        scope.launch {
            dispatcher.lastResult.collect { result ->
                if (!result.isNullOrEmpty() && dispatcher.busy.value && overlayVisible()) {
                    overlay.showStatus(result)
                }
            }
        }
        // 脚本语音问答（voice.ask/listen）：订阅全局脚本输出的 [VOICE_ASK] 行，进入应答捕获模式
        scope.launch {
            executionBus.outputEvents.collect { ev ->
                val sb = askLineBuffers.getOrPut(ev.logId) { StringBuilder() }
                sb.append(ev.text)
                while (true) {
                    val idx = sb.indexOf('\n')
                    if (idx < 0) break
                    val line = sb.substring(0, idx)
                    sb.delete(0, idx + 1)
                    handleAskLine(line)
                }
            }
        }
        // 执行终态时清掉对应行缓冲，否则 buffers 按 logId 只增不清（长期运行缓慢泄漏）
        scope.launch {
            executionBus.statusEvents.collect { ev -> askLineBuffers.remove(ev.logId) }
        }
        wantListening = true
        resumeListening()
        Log.i(TAG, "监听已启动（引擎：${if (isKwsMode()) "sherpa-ONNX KWS 离线" else "系统语音识别"}，唤醒词：${wakeWords()}）")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wantListening = true
        resumeListening()
        return START_STICKY
    }

    override fun onDestroy() {
        wantListening = false
        mainHandler.removeCallbacksAndMessages(null)
        stopKws()
        kwsEngine = null
        try {
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "识别器销毁异常", t)
        }
        recognizer = null
        toneGenerator?.release()
        toneGenerator = null
        overlay.hide()
        scope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ─── KWS 离线唤醒引擎（Step 16） ───

    /** KWS 引擎实例（KWS 模式下懒创建）。 */
    private var kwsEngine: KwsWakeEngine? = null

    /** 当前是否 sherpa KWS 离线唤醒模式（设置页选择 + 模型就绪才成立）。 */
    private fun isKwsMode(): Boolean =
        prefs(this).getString(KEY_WAKE_ENGINE, WAKE_ENGINE_SPEECH) == WAKE_ENGINE_KWS &&
            KwsWakeEngine.isModelReady(this)

    private fun startKws() {
        if (kwsEngine == null) {
            kwsEngine = KwsWakeEngine(this) { keyword ->
                mainHandler.post { onKwsWake(keyword) }
            }
        }
        kwsEngine?.start()
    }

    private fun stopKws() {
        kwsEngine?.stop()
    }

    /**
     * KWS 检出唤醒词（主线程）：停 KWS 让出麦克风 → 收一句指令。
     * 收指令的通道按识别引擎选择：离线 ASR（Step 18）或 SpeechRecognizer 单发。
     * 指令链路结束后由 busy 收集器调 resumeListening() 回到 KWS 常开监听。
     * P1 打断：busy（播报/执行中）检出唤醒词 = 停止全部运行（默认开，设置页可关；KEY_INTERRUPT_WITH_WAKE）。
     */
    private fun onKwsWake(keyword: String) {
        if (dispatcher.busy.value) {
            if (prefs(this).getBoolean(KEY_INTERRUPT_WITH_WAKE, true)) {
                Log.i(TAG, "唤醒词打断（KWS）：停止当前链路")
                wakeFeedback()
                executionBus.stopAllRunning()
            }
            return
        }
        Log.i(TAG, "KWS 唤醒: $keyword")
        wakeFeedback()
        stopKws()
        awakeUntil = SystemClock.elapsedRealtime() + COMMAND_WINDOW_MS
        if (overlayAllowed()) overlay.showListening()
        if (isOfflineAsr()) startOfflineCapture(forCommand = true) else startListening()
    }

    // ─── 离线 ASR 指令捕获（Step 18，paraformer 整段解码） ───

    /** 离线 ASR 引擎实例（懒创建；模型主进程级缓存在引擎内部）。 */
    private var asrEngine: OfflineAsrEngine? = null

    /** 是否有一进行中的离线捕获（防重入）。 */
    @Volatile
    private var offlineCapturing = false

    /**
     * 离线识别是否生效：设置页选了离线 且 模型已下载 且 KWS 模式。
     * speech 模式下唤醒检测本身依赖系统识别循环，指令捕获一并在在线通道完成（离线 ASR 不参与）。
     */
    private fun isOfflineAsr(): Boolean =
        isKwsMode() &&
            prefs(this).getString(KEY_ASR_ENGINE, ASR_ENGINE_SYSTEM) == ASR_ENGINE_OFFLINE &&
            OfflineAsrEngine.isModelReady(this)

    /**
     * 离线捕获一句（IO 线程录音+解码，主线程收口）。
     * forCommand=true：唤醒后的指令捕获——唤醒窗口在捕获开始前已校验，解码收口时不再复查
     * awakeUntil（录音最长 8s + 解码 1-2s，跑满窗口时收口时刻必然已超窗，复查会把合法指令误丢）。
     * forCommand=false：voice.ask 应答捕获，走 handleRecognized 统一状态机（answerToken 优先）。
     */
    private fun startOfflineCapture(forCommand: Boolean) {
        if (offlineCapturing) return
        offlineCapturing = true
        if (asrEngine == null) asrEngine = OfflineAsrEngine(this)
        scope.launch(Dispatchers.IO) {
            val text = asrEngine!!.captureOnce(COMMAND_WINDOW_MS.toInt()) { !wantListening }
            mainHandler.post {
                offlineCapturing = false
                if (text.isBlank()) {
                    Log.i(TAG, "离线识别没听到内容，回到唤醒监听")
                    if (forCommand) {
                        awakeUntil = 0L
                        overlay.hide()
                    }
                } else if (forCommand && answerToken == null) {
                    // 指令捕获：直接按指令分发，跳过 handleRecognized 的窗口复查（见上方说明）
                    awakeUntil = 0L
                    if (!dispatcher.busy.value) {
                        Log.i(TAG, "收到指令（离线）：$text")
                        if (overlayAllowed()) overlay.showCommand(text)
                        dispatcher.dispatch(text)
                    }
                } else {
                    // 应答捕获（voice.ask）：answerToken 有效期 20s > 捕获 8s，窗口复查无问题
                    handleRecognized(text)
                }
                // 指令场景 dispatch 置 busy，resume 空转（busy 收集器稍后恢复 KWS）；应答/空捕获场景立即回 KWS
                resumeListening()
            }
        }
    }

    // ─── 识别循环 ───

    /** 候选识别组件（null = 系统默认）；致命错误时按序轮换。 */
    private var candidates = mutableListOf<android.content.ComponentName?>()
    private var candidateIndex = -1

    /** 当前候选组件启用时间与 CLIENT 错误计数（判断组件是否先天不可用）。 */
    private var currentCandidateStartedAt = 0L
    private var clientErrorsInSession = 0

    private fun buildCandidates() {
        candidates.clear()
        candidates.add(null)
        packageManager.queryIntentServices(
            Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0
        ).mapTo(candidates) {
            android.content.ComponentName(it.serviceInfo.packageName, it.serviceInfo.name)
        }
        candidates = candidates.distinct().toMutableList()
        Log.i(TAG, "识别服务候选 ${candidates.size} 个: ${candidates.map { it?.flattenToShortString() ?: "系统默认" }}")
    }

    /** 销毁旧识别器并尝试下一个候选组件；全部失败返回 false。 */
    private fun tryNextCandidate(): Boolean {
        sessionActive = false
        recognizer?.let {
            try {
                it.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
        }
        candidateIndex++
        while (candidateIndex < candidates.size) {
            val c = candidates[candidateIndex]
            try {
                recognizer = (
                    if (c == null) SpeechRecognizer.createSpeechRecognizer(this)
                    else SpeechRecognizer.createSpeechRecognizer(this, c)
                    ).apply { setRecognitionListener(listener) }
                Log.i(TAG, "使用识别服务: ${c?.flattenToShortString() ?: "系统默认"}")
                clientErrorsInSession = 0
                currentCandidateStartedAt = SystemClock.elapsedRealtime()
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "识别服务 ${c?.flattenToShortString() ?: "系统默认"} 创建失败", t)
                candidateIndex++
            }
        }
        return false
    }

    /** 当前组件不可用：轮换下一个候选继续监听；全部耗尽则关闭开关并停服务。 */
    private fun rotateOrStop(reason: String) {
        if (tryNextCandidate()) {
            consecutiveErrors = 0
            mainHandler.postDelayed({ startListening() }, 500)
        } else {
            Log.w(TAG, "所有识别服务均不可用（$reason），停止语音助手")
            Toast.makeText(this, "语音识别服务不可用（$reason）", Toast.LENGTH_LONG).show()
            prefs(this).edit().putBoolean(KEY_ENABLED, false).apply()
            stopSelf()
        }
    }

    private fun startListening(force: Boolean = false) {
        // force：voice.ask 应答捕获场景——busy 是为防 TTS 回采暂停识别，而 ASK 行到达时提问已播完，需强制起会话
        if (!wantListening || sessionActive) return
        if (!force && dispatcher.busy.value) return
        val r = recognizer ?: return
        try {
            r.startListening(recognizerIntent())
            sessionActive = true
        } catch (t: Throwable) {
            Log.w(TAG, "startListening 失败，退避后重试", t)
            scheduleRestart()
        }
    }

    private fun pauseListening() {
        sessionActive = false
        try {
            recognizer?.stopListening()
        } catch (_: Throwable) {
        }
        // P1 打断：KWS 模式且开关开时，busy 期间 KWS 不下班（不收指令，只等唤醒词做打断）
        val keepKws = isKwsMode() && prefs(this).getBoolean(KEY_INTERRUPT_WITH_WAKE, true)
        if (!keepKws) stopKws()
    }

    /** 恢复监听（引擎感知）：KWS 模式回 KWS 常开监听（识别会话只用于收指令）；Speech 模式重启识别循环。 */
    private fun resumeListening() {
        if (!wantListening || dispatcher.busy.value) return
        if (isKwsMode()) {
            sessionActive = false
            try {
                recognizer?.stopListening()
            } catch (_: Throwable) {
            }
            startKws()
        } else {
            startListening()
        }
    }

    /** 错误退避重试：0.5s 起步翻倍，8s 封顶。KWS 模式下识别会话只用于收指令，结束即回 KWS。 */
    private fun scheduleRestart() {
        if (!wantListening) return
        if (isKwsMode()) {
            // 等一拍让 dispatch 有机会置 busy（置了则由 busy 收集器负责恢复 KWS）
            mainHandler.postDelayed({ if (!dispatcher.busy.value) resumeListening() }, 500)
            return
        }
        val delayMs = (500L shl consecutiveErrors.coerceAtMost(4)).coerceAtMost(8000L)
        consecutiveErrors++
        mainHandler.postDelayed({ startListening() }, delayMs)
    }

    private fun recognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 短句优化：1.5s 静音判结束，整段最短 3s（覆盖「小P，运行签到」这种连贯句）
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }

    private val listener = object : RecognitionListener {
        override fun onResults(results: android.os.Bundle?) {
            sessionActive = false
            consecutiveErrors = 0
            clientErrorsInSession = 0
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (text.isNotBlank()) handleRecognized(text.trim())
            scheduleRestart()
        }

        override fun onError(error: Int) {
            sessionActive = false
            when (error) {
                // 权限错误：真机实测 HyperOS 默认识别服务（小米 mibrain）会对自家权限校验
                // 报此错，并非运行时权限缺失——轮换到下一个识别组件再试，全部失败才停
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    Log.w(TAG, "当前识别服务报权限错误，轮换组件")
                    rotateOrStop("权限错误")
                    return
                }
                SpeechRecognizer.ERROR_CLIENT -> {
                    clientErrorsInSession++
                    // 刚启用就连报 CLIENT 错误 = 该组件先天不可用，轮换
                    if (clientErrorsInSession >= 3 &&
                        SystemClock.elapsedRealtime() - currentCandidateStartedAt < 10_000L
                    ) {
                        Log.w(TAG, "当前识别服务连报客户端错误，轮换组件")
                        rotateOrStop("连续客户端错误")
                        return
                    }
                }
                // 指令收集窗口内没听到东西：退出唤醒态，回退到等唤醒词
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (SystemClock.elapsedRealtime() < awakeUntil) {
                        awakeUntil = 0L
                        Log.i(TAG, "指令窗口超时，回到唤醒词监听")
                        overlay.hide()
                    }
                }
            }
            Log.d(TAG, "识别错误 error=$error，重启监听")
            scheduleRestart()
        }

        // 以下回调本功能不用
        override fun onReadyForSpeech(params: android.os.Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: android.os.Bundle?) {}
        override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
    }

    // ─── 唤醒词与指令状态机 ───

    /** 主线程回调：处理一句最终识别文本。指令链路执行中（busy）的识别结果直接丢弃（多为 TTS 回采）。 */
    private fun handleRecognized(text: String) {
        val now = SystemClock.elapsedRealtime()
        // 脚本语音问答应答捕获：优先于一切（不查唤醒词、不受 busy 丢弃影响）
        answerToken?.let { token ->
            if (now < answerUntil) {
                answerToken = null
                answerUntil = 0L
                Log.i(TAG, "捕获语音回答：$text")
                writeAnswerFile(token, text)
                if (overlayAllowed()) {
                    overlay.showCommand(text)
                    overlay.scheduleHide(1500L)
                }
                return
            }
            // 已过期（Python 侧也超时退出了），落回正常唤醒流程
            answerToken = null
            answerUntil = 0L
        }
        if (dispatcher.busy.value) return
        if (now < awakeUntil) {
            // 唤醒态：这句就是指令
            awakeUntil = 0L
            Log.i(TAG, "收到指令：$text")
            if (overlayAllowed()) overlay.showCommand(text)
            dispatcher.dispatch(text)
            return
        }
        val words = wakeWords()
        val hit = words.firstOrNull { text.contains(it, ignoreCase = true) } ?: return
        Log.i(TAG, "唤醒词命中「$hit」：$text")
        wakeFeedback()
        val idx = text.indexOf(hit, ignoreCase = true) + hit.length
        val rest = text.substring(idx).trimStart('，', ',', '。', '.', '、', ' ', '！', '!')
        if (rest.isNotEmpty()) {
            // 「伊迪丝，运行签到」：唤醒词后面直接跟着指令
            if (overlayAllowed()) overlay.showCommand(rest)
            dispatcher.dispatch(rest)
        } else {
            // 只说了唤醒词：进入指令收集窗口
            awakeUntil = now + COMMAND_WINDOW_MS
            if (overlayAllowed()) overlay.showListening()
        }
    }

    /** 悬浮条开关 + 悬浮窗权限都在手才允许弹出。 */
    private fun overlayAllowed(): Boolean =
        prefs(this).getBoolean(KEY_OVERLAY_ENABLED, true) &&
            android.provider.Settings.canDrawOverlays(this)

    /** 真正会弹悬浮卡片的条件：权限/开关具备 且 当前指令不是静默模式（AI 聊天页气泡已是完整反馈）。 */
    private fun overlayVisible(): Boolean = overlayAllowed() && !dispatcher.silentMode.value

    /** 脚本语音问答：解析 [VOICE_ASK]{token,question} 行，进入应答捕获模式并上悬浮条。 */
    private fun handleAskLine(line: String) {
        val p = line.indexOf(ASK_PREFIX)
        if (p < 0) return
        val obj = try {
            org.json.JSONObject(line.substring(p + ASK_PREFIX.length))
        } catch (t: Throwable) {
            Log.w(TAG, "ASK 行 JSON 解析失败: $line", t)
            return
        }
        val token = obj.optString("token")
        if (token.isEmpty()) return
        val question = obj.optString("question")
        answerToken = token
        answerUntil = SystemClock.elapsedRealtime() + ANSWER_WINDOW_MS
        Log.i(TAG, "进入应答捕获模式 token=$token question=$question")
        if (overlayAllowed()) {
            if (question.isNotEmpty()) overlay.showCommand(question) else overlay.showListening()
        }
        // KWS+离线识别模式：没有在线识别会话在跑，应答要用离线捕获收（Step 18）
        if (isOfflineAsr()) {
            stopKws()
            startOfflineCapture(forCommand = false)
        } else {
            // KWS+系统识别 / busy 暂停中的 speech 模式：都没有活的识别会话在收音，
            // 必须显式起一个会话，否则用户回答无人接收、脚本只能等超时
            if (isKwsMode()) stopKws()
            sessionActive = false
            startListening(force = true)
        }
    }

    /** 主进程→Python：把识别到的回答写入 filesDir/voice_answers/<token>.txt（voice.ask/listen 轮询取回）。 */
    private fun writeAnswerFile(token: String, text: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val dir = java.io.File(filesDir, "voice_answers").apply { mkdirs() }
                java.io.File(dir, "$token.txt").writeText(text)
            } catch (t: Throwable) {
                Log.w(TAG, "语音回答写入失败", t)
            }
        }
    }

    /** 唤醒反馈：短提示音 + 震动（设置开关可关）。 */
    private fun wakeFeedback() {
        val p = prefs(this)
        if (p.getBoolean(KEY_PLAY_SOUND, true)) {
            try {
                toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 200)
            } catch (t: Throwable) {
                Log.w(TAG, "提示音失败", t)
            }
        }
        if (p.getBoolean(KEY_VIBRATE, true)) {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (t: Throwable) {
                Log.w(TAG, "震动失败", t)
            }
        }
    }

    private fun currentWakeWord(): String =
        prefs(this).getString(KEY_WAKE_WORD, DEFAULT_WAKE_WORD).orEmpty().ifBlank { DEFAULT_WAKE_WORD }

    /** 默认唤醒词时附带常见谐音（音译名「伊迪丝」识别转写极不稳定）；自定义词只用自定义。 */
    private fun wakeWords(): List<String> {
        val w = currentWakeWord()
        return if (w == DEFAULT_WAKE_WORD) DEFAULT_WAKE_WORDS else listOf(w)
    }

    // ─── 前台通知 ───

    private fun startForegroundNow(text: String) {
        val notification = buildNotification(text)
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
    }

    /** 更新常驻通知文案（启动中 / 正在聆听）。无通知权限时静默失败，不影响服务存活。 */
    private fun updateNotification(text: String) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 常驻通知双态（锁屏 Public 脱敏 + 解锁 Private 自定义，语音蓝主题）
        return com.pyassist.ui.NotificationStyle.build(
            ctx = this,
            channelId = PyAssistApp.CHANNEL_ENGINE,
            title = "语音助手",
            status = "监听中",
            detailLines = listOf(text, "唤醒词：${currentWakeWord()}"),
            lockText = "监听唤醒词",
            actions = listOf("打开" to pendingIntent),
            accent = com.pyassist.ui.NotificationStyle.BRAND_VOICE
        )
    }

    companion object {
        private const val TAG = "VoiceWakeService"
        private const val NOTIFICATION_ID = 3

        const val PREFS_NAME = "voice_wake"
        const val KEY_ENABLED = "enabled"
        const val KEY_WAKE_WORD = "wake_word"
        const val KEY_TTS_VOICE = "tts_voice"
        const val KEY_TTS_STYLE = "tts_style"
        const val KEY_API_KEY = "api_key"
        const val KEY_PLAY_SOUND = "play_sound"
        const val KEY_VIBRATE = "vibrate"
        const val KEY_OVERLAY_ENABLED = "overlay_enabled"

        /** P1：播报/执行中允许用唤醒词打断（KWS 模式生效：busy 期间 KWS 不下班）。 */
        const val KEY_INTERRUPT_WITH_WAKE = "interrupt_with_wake"

        /** P3：手机静音/震动时跳过 TTS 播报（文字照常），默认开。 */
        const val KEY_MUTE_ON_SILENT = "mute_on_silent"

        /** 唤醒引擎选择：speech=系统语音识别循环；kws=sherpa-ONNX 离线 KWS（Step 16）。 */
        const val KEY_WAKE_ENGINE = "wake_engine"
        const val WAKE_ENGINE_SPEECH = "speech"
        const val WAKE_ENGINE_KWS = "kws"

        /** 指令识别引擎（Step 18）：system=系统 SpeechRecognizer；offline=sherpa paraformer 离线（仅 KWS 模式生效）。 */
        const val KEY_ASR_ENGINE = "asr_engine"
        const val ASR_ENGINE_SYSTEM = "system"
        const val ASR_ENGINE_OFFLINE = "offline"

        /** 播报引擎（Step 18）：mimo=云端 MiMo TTS；local=sherpa vits 本地合成（Python 侧读 voice_config）。 */
        const val KEY_TTS_ENGINE = "tts_engine"
        const val TTS_ENGINE_MIMO = "mimo"
        const val TTS_ENGINE_LOCAL = "local"

        /** 意图解析 LLM 后端：openai=OpenAI 兼容云端（DeepSeek/通义/OpenAI 等，未配置平台时缺省走内置 MiMo 端点）；ollama=本机 Ollama（如 Termux，默认 127.0.0.1:11434）。 */
        const val KEY_LLM_PROVIDER = "llm_provider"
        /** 旧版取值（已并入 openai），仅存于存量 prefs，由 [llmProvider] 归一化处理，勿再写入。 */
        const val LLM_PROVIDER_MIMO = "mimo"
        const val LLM_PROVIDER_OLLAMA = "ollama"
        const val LLM_PROVIDER_OPENAI = "openai"
        const val KEY_OLLAMA_URL = "ollama_url"
        const val KEY_OLLAMA_MODEL = "ollama_model"
        const val DEFAULT_OLLAMA_URL = "http://127.0.0.1:11434"
        const val DEFAULT_OLLAMA_MODEL = "qwen2.5-coder:3b"
        /** OpenAI 兼容自定义端点（C3 后端插件化）：base_url 如 https://api.openai.com/v1 或 https://api.deepseek.com/v1。 */
        const val KEY_OPENAI_URL = "openai_base_url"
        const val KEY_OPENAI_MODEL = "openai_model"
        const val KEY_OPENAI_API_KEY = "openai_api_key"

        /** LLM 请求超时（秒）：意图解析/代码生成/Agent 共用；推理模型与长代码生成可调大。 */
        const val KEY_LLM_TIMEOUT_SEC = "llm_timeout_sec"
        const val DEFAULT_LLM_TIMEOUT_SEC = 180

        /** 视觉模型（G2 视觉屏幕操作 screen_act 用；空=回落意图解析同款模型——文本模型不支持图片时会调不动）。 */
        const val KEY_VISION_MODEL = "vision_model"

        /** 判图引擎（多模态：screen_act/view_image 用）：follow=跟随意图解析引擎（现状默认）；
         *  ollama=本地（离线但慢）；openai=云端（快）。模型名仍用「视觉模型」字段。 */
        const val KEY_VISION_ENGINE = "vision_engine"

        /** 判图引擎归一：非法/空回落 follow（跟随意图解析引擎）。 */
        fun visionEngine(prefs: SharedPreferences): String =
            when (prefs.getString(KEY_VISION_ENGINE, "follow")) {
                "ollama" -> "ollama"
                "openai" -> "openai"
                else -> "follow"
            }

        const val DEFAULT_WAKE_WORD = "伊迪丝"
        const val DEFAULT_TTS_VOICE = "冰糖"
        const val DEFAULT_TTS_STYLE = "自然、亲切的助手语气"

        /** 默认唤醒词的常见谐音误识别（「伊迪丝」三字音译组合极多，识别转写不稳定）；含英文 Edith。 */
        val DEFAULT_WAKE_WORDS = listOf(
            "伊迪丝", "伊迪斯", "伊蒂丝", "依迪丝", "衣迪丝", "伊迪思", "伊迪司",
            "艾迪丝", "爱迪丝", "埃迪丝", "Edith"
        )

        /** 唤醒后指令收集窗口（毫秒）。 */
        const val COMMAND_WINDOW_MS = 8000L

        /** P1：连续对话追问窗口（毫秒）——语音指令回复完成后，这段时间内直接说下一句即追问。 */
        const val FOLLOW_UP_WINDOW_MS = 10_000L

        /** 脚本语音问答输出行前缀（Python 侧契约，改动需同步 python/pyassist/voice.py）。 */
        const val ASK_PREFIX = "[VOICE_ASK]"

        /** 应答捕获窗口（毫秒），略大于 voice.ask 默认 timeout。 */
        private const val ANSWER_WINDOW_MS = 20_000L

        fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)!!

        /** 读取 LLM 后端并归一化：旧值 mimo 与缺省一律归为 openai（MiMo 云端即 OpenAI 兼容缺省端点）。 */
        fun llmProvider(prefs: SharedPreferences): String =
            if (prefs.getString(KEY_LLM_PROVIDER, LLM_PROVIDER_OPENAI) == LLM_PROVIDER_OLLAMA)
                LLM_PROVIDER_OLLAMA else LLM_PROVIDER_OPENAI

        /** 读取 LLM 请求超时（秒）并归一化：非法/缺省用默认 180，钳制 10~3600。 */
        fun llmTimeoutSec(prefs: SharedPreferences): Int =
            (prefs.getString(KEY_LLM_TIMEOUT_SEC, "") ?: "").trim().toIntOrNull()
                ?.coerceIn(10, 3600) ?: DEFAULT_LLM_TIMEOUT_SEC

        /**
         * 内置助手 voice_config（llm 后端/TTS/静默）JSON：语音分发/每日反思/MCP run_task/通知摘要共用。
         * 只传 silent 自构 config 会回落内置 MiMo 缺省端点（已 401 失效）——所有无头 agent 调用方必须走这里。
         */
        fun assistantConfigJson(context: Context, silent: Boolean, running: String = ""): String {
            val prefs = prefs(context)
            return org.json.JSONObject()
                .put("api_key", prefs.getString(KEY_API_KEY, ""))
                .put("voice", prefs.getString(KEY_TTS_VOICE, DEFAULT_TTS_VOICE))
                .put("style", prefs.getString(KEY_TTS_STYLE, DEFAULT_TTS_STYLE))
                .put("running", running)
                .put("llm_provider", llmProvider(prefs))
                .put("ollama_url", prefs.getString(KEY_OLLAMA_URL, DEFAULT_OLLAMA_URL))
                .put("ollama_model", prefs.getString(KEY_OLLAMA_MODEL, DEFAULT_OLLAMA_MODEL))
                .put("openai_base_url", prefs.getString(KEY_OPENAI_URL, ""))
                .put("openai_model", prefs.getString(KEY_OPENAI_MODEL, ""))
                .put("openai_api_key", prefs.getString(KEY_OPENAI_API_KEY, ""))
                .put("openai_vision_model", prefs.getString(KEY_VISION_MODEL, ""))
                .put("vision_provider", visionEngine(prefs))
                .put("llm_timeout_sec", llmTimeoutSec(prefs))
                .put("tts_engine", prefs.getString(KEY_TTS_ENGINE, TTS_ENGINE_MIMO))
                .put("silent", silent)
                .put("mute_on_silent", prefs.getBoolean(KEY_MUTE_ON_SILENT, true))
                .toString()
        }

        fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

        /** 开启入口（设置页开关 / App 启动 / 开机广播）。后台拉起失败时静默吞掉（下次前台启动再试）。 */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, VoiceWakeService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "语音助手服务拉起失败（后台启动限制）: $t")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceWakeService::class.java))
        }
    }
}
