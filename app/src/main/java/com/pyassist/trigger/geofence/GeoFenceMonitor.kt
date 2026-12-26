package com.pyassist.trigger.geofence

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerDebounce
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.agenttask.AgentTaskDispatcher
import com.pyassist.trigger.condition.ConditionChecker
import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.event.EventTriggerDispatcher
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 地理围栏监控引擎（仅主进程）：无 GMS 国产 ROM 上系统地理围栏服务不可用，本引擎为替代方案——
 * ① PASSIVE_PROVIDER 搭车定位回调：只在别的应用/系统已唤起定位时顺路收点，自身零耗电；
 * ② WorkManager 15 分钟周期主动取位兜底（被动收不到点/进程被杀时保证围栏迟半天内收敛）。
 * 每个定位修复：逐 enabled 围栏（EVENT + event=geofence + radius_m>0）用
 * android.location.Location.distanceTo 算距 → GeoFenceStateMachine 状态迁移
 * （滞回死区 + dwell 停留防抖）→ 命中走 TriggerManager 正常派发（防抖/条件门控/日志
 * 与 EventTriggerDispatcher 同一套管线）。
 *
 * 围栏 inside/outside 状态持久化在 SharedPreferences geofence_state（triggerId →
 * "pos,pendingSince"），进程重启不丢；触发器删除后的残留键在下一次评估时顺手清理。
 *
 * 权限：ACCESS_FINE_LOCATION = 前台取点/被动回调；ACCESS_BACKGROUND_LOCATION（Android 10+
 * 需在系统设置单独授予「始终允许」）= 后台周期兜底拿得到新点。无权限整体静默降级不崩。
 */
object GeoFenceMonitor {

    private const val TAG = "GeoFence"
    private const val PREFS = "geofence_state"
    private const val WORK_NAME = "geofence_poll"
    private const val POLL_MINUTES = 15L

    // ── extras 契约键（与 tools/tests/vectors/geofence_event.json 对拍，改动须同步） ──
    const val KEY_TRANSITION = "transition"
    const val KEY_FENCE_LAT = "fence_lat"
    const val KEY_FENCE_LNG = "fence_lng"
    const val KEY_FENCE_RADIUS_M = "fence_radius_m"
    const val KEY_LAT = "lat"
    const val KEY_LNG = "lng"
    const val KEY_ACCURACY = "accuracy"
    const val KEY_DISTANCE_M = "distance_m"

    /** 被动回调节流：只影响「别人定位时我们收点的频率」，不产生额外耗电。 */
    private const val PASSIVE_MIN_TIME_MS = 60_000L
    private const val PASSIVE_MIN_DISTANCE_M = 30f

    /** 主动取位：新鲜点等待上限 / lastKnown 可接受年龄。 */
    private const val FRESH_TIMEOUT_MS = 25_000L
    private const val LAST_KNOWN_MAX_AGE_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val passiveRegistered = AtomicBoolean(false)

    /** 前台定位权限（细/粗任一）。 */
    fun locationGranted(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 后台定位权限（Android 10 以下无此概念，恒 true）。 */
    fun backgroundLocationGranted(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 进程启动登记（仅主进程，幂等）：被动监听 + 周期兜底排程（UPDATE 不重置既有周期）。
     *  兜底取位是非紧急收敛路径（被动监听才是实时主路），加电量不低约束——低电延后兜底，省电。 */
    fun init(ctx: Context) {
        ensurePassiveListener(ctx)
        val request = PeriodicWorkRequestBuilder<GeoFencePollWorker>(POLL_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** 注册被动定位监听（搭车，零耗电）；无权限/受后台限制时静默跳过，下次可重试。幂等。 */
    fun ensurePassiveListener(ctx: Context) {
        if (!passiveRegistered.compareAndSet(false, true)) return
        try {
            if (!locationGranted(ctx)) {
                passiveRegistered.set(false)
                return
            }
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val listener = LocationListener { loc ->
                val appCtx = ctx.applicationContext
                scope.launch { evaluateFix(appCtx, loc) }
            }
            lm.requestLocationUpdates(
                LocationManager.PASSIVE_PROVIDER,
                PASSIVE_MIN_TIME_MS, PASSIVE_MIN_DISTANCE_M,
                listener, Looper.getMainLooper()
            )
            Log.i(TAG, "被动定位监听已注册（搭车模式）")
        } catch (t: Throwable) {
            passiveRegistered.set(false)
            Log.w(TAG, "被动定位监听注册失败: $t")
        }
    }

    /** 一次定位修复 → 逐围栏评估迁移并触发（被动回调与周期兜底共用入口）。 */
    suspend fun evaluateFix(ctx: Context, fix: Location) {
        val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
        val now = System.currentTimeMillis()
        val fences = ep.triggerDao().getEnabled().mapNotNull { t ->
            if (t.type != TriggerManager.TYPE_EVENT) return@mapNotNull null
            val cfg = EventConfig.parse(t.configJson) ?: return@mapNotNull null
            if (cfg.event != EventConfig.GEOFENCE || cfg.radiusM <= 0) return@mapNotNull null
            t to cfg
        }
        pruneState(ctx, fences.map { it.first.id }.toSet())
        if (fences.isEmpty()) return
        fences.forEach { (trigger, cfg) ->
            try {
                val target = Location("geofence").apply {
                    latitude = cfg.lat
                    longitude = cfg.lng
                }
                val distance = fix.distanceTo(target)
                // dwell 计时用评估墙钟（lastKnown 点的 fix.time 可能是旧时刻）
                val sample = GeoFenceStateMachine.Sample(
                    distanceMeters = distance,
                    accuracyMeters = if (fix.hasAccuracy()) fix.accuracy else 0f,
                    timestampMs = now
                )
                val prev = loadState(ctx, trigger.id)
                val r = GeoFenceStateMachine.eval(
                    prev, GeoFenceStateMachine.Spec(cfg.radiusM.toDouble(), cfg.transition, cfg.dwellSec), sample
                )
                if (r.state != prev) saveState(ctx, trigger.id, r.state)
                val transition = r.transition ?: return@forEach
                fire(ctx, ep, trigger, cfg, transition, fix, distance)
            } catch (t: Throwable) {
                Log.w(TAG, "围栏评估失败 trigger=${trigger.id}", t)
            }
        }
    }

    /** 命中派发：触发器级防抖 → 条件门控 → 按目标形态 fire（与 EventTriggerDispatcher 同一套管线）。 */
    private suspend fun fire(
        ctx: Context, ep: AppEntryPoint, trigger: TriggerEntity,
        cfg: EventConfig, transition: String, fix: Location, distanceM: Float
    ) {
        if (cfg.debounceSec > 0 &&
            !TriggerDebounce.shouldFire(ctx, "t${trigger.id}", cfg.debounceSec * 1000L)
        ) {
            Log.d(TAG, "触发器 ${trigger.id} 命中 ${cfg.debounceSec}s 防抖，跳过")
            return
        }
        val extras = mapOf(
            TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_EVENT,
            EventTriggerDispatcher.KEY_EVENT to EventConfig.GEOFENCE,
            KEY_TRANSITION to transition,
            KEY_FENCE_LAT to cfg.lat.toString(),
            KEY_FENCE_LNG to cfg.lng.toString(),
            KEY_FENCE_RADIUS_M to cfg.radiusM.toString(),
            KEY_LAT to fix.latitude.toString(),
            KEY_LNG to fix.longitude.toString(),
            KEY_ACCURACY to (if (fix.hasAccuracy()) fix.accuracy else 0f).toString(),
            KEY_DISTANCE_M to distanceM.toInt().toString()
        )
        val (pass, unmet) = ConditionChecker.evaluateDetailed(ctx, trigger.conditionsJson, extras)
        if (!pass) {
            Log.i(TAG, "围栏迁移 $transition 条件不满足，跳过 scriptId=${trigger.scriptId}")
            TriggerLogRecorder.log(ctx, trigger.id, fired = false, reason = "条件未满足：$unmet")
            return
        }
        val label = if (transition == GeoFenceStateMachine.TRANSITION_ENTER) "进入围栏" else "离开围栏"
        TriggerLogRecorder.log(ctx, trigger.id, fired = true, reason = "$label（距圆心 ${distanceM.toInt()}m）")
        if (AgentTaskDispatcher.isAgentTask(trigger)) {
            AgentTaskDispatcher.logSkip(ctx, trigger.id,
                AgentTaskDispatcher.fire(ctx, trigger, TriggerManager.TYPE_EVENT, extras))
        } else if (trigger.targetType == "WORKFLOW") {
            Log.i(TAG, "$label 触发工作流 workflowId=${trigger.scriptId}")
            ep.triggerManager().fireWorkflow(ctx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
        } else if (trigger.targetType == "WEBAPP") {
            Log.i(TAG, "$label 触发 WebApp 脚本 ${trigger.targetPath}")
            ep.triggerManager().fireWebapp(ctx, trigger.targetPath, TriggerManager.TYPE_EVENT, extras)
        } else {
            Log.i(TAG, "$label 触发脚本 scriptId=${trigger.scriptId}")
            ep.triggerManager().fire(ctx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
        }
    }

    /**
     * 是否存在启用的地理围栏触发器（EVENT + event=geofence + radius_m>0，与 evaluateFix 同口径）。
     * 周期兜底取位前的零对象闸：无围栏不唤起 GPS（被动监听仍搭车零耗电），省电。
     */
    suspend fun hasEnabledGeofence(ctx: Context): Boolean {
        val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
        return ep.triggerDao().getEnabled().any { t ->
            t.type == TriggerManager.TYPE_EVENT &&
                EventConfig.parse(t.configJson)?.let { it.event == EventConfig.GEOFENCE && it.radiusM > 0 } == true
        }
    }

    /**
     * 取一次「尽量新鲜」的定位：lastKnown 在 maxAgeMs 内直接秒回，否则注册 gps/network
     * 单次监听等一个新鲜回调（最长 timeoutMs），超时回退 lastKnown（可能为 null）。
     * UI「使用当前位置」与周期兜底 Worker 共用；无权限/无可用 provider 返回 null 不抛。
     */
    suspend fun currentLocation(
        ctx: Context,
        timeoutMs: Long = FRESH_TIMEOUT_MS,
        maxAgeMs: Long = LAST_KNOWN_MAX_AGE_MS
    ): Location? {
        if (!locationGranted(ctx)) return null
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val best = lm.getProviders(true)
                .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
            if (best != null && System.currentTimeMillis() - best.time <= maxAgeMs) return best
            freshFix(lm, timeoutMs) ?: best
        } catch (t: Throwable) {
            Log.w(TAG, "取位失败", t)
            null
        }
    }

    /** 等一个新鲜定位回调（gps+network 同时注册，先到先收）；超时/失败返回 null。 */
    private suspend fun freshFix(lm: LocationManager, timeoutMs: Long): Location? =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            lateinit var listener: LocationListener
            val timeout = Runnable {
                runCatching { lm.removeUpdates(listener) }
                if (cont.isActive) cont.resume(null)
            }
            listener = LocationListener { loc ->
                handler.removeCallbacks(timeout)
                runCatching { lm.removeUpdates(listener) }
                if (cont.isActive) cont.resume(loc)
            }
            try {
                val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                    .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
                if (providers.isEmpty()) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                providers.forEach { p -> lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper()) }
                handler.postDelayed(timeout, timeoutMs)
                cont.invokeOnCancellation {
                    handler.removeCallbacks(timeout)
                    runCatching { lm.removeUpdates(listener) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "新鲜定位注册失败", t)
                if (cont.isActive) cont.resume(null)
            }
        }

    // ── 围栏状态持久化（SharedPreferences；监控只在主进程跑，无跨进程竞态） ──

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读取围栏状态（无记录 = UNKNOWN，首采样静默落位）。 */
    fun loadState(ctx: Context, triggerId: Long): GeoFenceStateMachine.State {
        val raw = prefs(ctx).getString("t$triggerId", null) ?: return GeoFenceStateMachine.State()
        val parts = raw.split(",")
        val pos = when (parts.getOrNull(0)) {
            "inside" -> GeoFenceStateMachine.Position.INSIDE
            "outside" -> GeoFenceStateMachine.Position.OUTSIDE
            else -> GeoFenceStateMachine.Position.UNKNOWN
        }
        return GeoFenceStateMachine.State(pos, parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }

    private fun saveState(ctx: Context, triggerId: Long, s: GeoFenceStateMachine.State) {
        val pos = when (s.position) {
            GeoFenceStateMachine.Position.INSIDE -> "inside"
            GeoFenceStateMachine.Position.OUTSIDE -> "outside"
            GeoFenceStateMachine.Position.UNKNOWN -> "unknown"
        }
        prefs(ctx).edit().putString("t$triggerId", "$pos,${s.pendingSinceMs}").apply()
    }

    /** 触发器删除后的残留状态键清理（每次评估顺路，keys 量级=围栏数）。 */
    private fun pruneState(ctx: Context, aliveIds: Set<Long>) {
        val p = prefs(ctx)
        val stale = p.all.keys.filter { k ->
            k.startsWith("t") && k.removePrefix("t").toLongOrNull() !in aliveIds
        }
        if (stale.isEmpty()) return
        p.edit().apply { stale.forEach { remove(it) } }.apply()
    }

    /** UI 展示用：当前判定位置标签。 */
    fun positionLabel(ctx: Context, triggerId: Long): String = when (loadState(ctx, triggerId).position) {
        GeoFenceStateMachine.Position.INSIDE -> "栏内"
        GeoFenceStateMachine.Position.OUTSIDE -> "栏外"
        GeoFenceStateMachine.Position.UNKNOWN -> "未判定"
    }
}

/**
 * 周期兜底 Worker（15 分钟，WorkManager 下限，电量不低约束）：被动监听收不到点（无其他应用定位/进程被杀）
 * 时主动取位兜底。零对象闸——无启用围栏直接跳过取位（不唤起 GPS）。后台取新点需 ACCESS_BACKGROUND_LOCATION，
 * 无则退回 lastKnown，仍拿不到本轮跳过（永不 retry，下一轮自然覆盖）。Worker 被系统拉起时顺带补注册被动监听。
 */
class GeoFencePollWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        runCatching {
            GeoFenceMonitor.ensurePassiveListener(applicationContext)
            // 零对象闸：无启用围栏不主动取位（GPS 唤醒省电；被动监听零耗电仍搭车）
            if (!GeoFenceMonitor.hasEnabledGeofence(applicationContext)) return@runCatching
            val loc = GeoFenceMonitor.currentLocation(applicationContext)
            if (loc != null) GeoFenceMonitor.evaluateFix(applicationContext, loc)
        }.onFailure { Log.w("GeoFence", "周期兜底失败", it) }
        return Result.success()
    }
}
