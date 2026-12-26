package com.pyassist.trigger.geofence

/**
 * 地理围栏状态机（纯类，无 Android 依赖，JVM 单测直测）：
 * 输入一次测距采样，输出新状态 + 命中的迁移（enter/exit/null），由调用方持久化状态并派发。
 *
 * 边界抖动抑制两手：
 * ① 滞回死区——inside 判定 ≤ radius，outside 判定 > radius + max(定位精度, 20m)；
 *    死区内采样维持原状（GPS 静态漂移典型 10-20m，不会把 inside 抖成 outside）；
 * ② dwell 停留——反向迁移需候选态持续 dwellSec 秒才确认（0=立即）；
 *    挂起期间采样回到原确认态则挂起作废。
 * UNKNOWN（首采样/状态丢失）静默落位不触发——避免建围栏瞬间对「已在栏内」误补 enter。
 */
object GeoFenceStateMachine {

    const val TRANSITION_ENTER = "enter"
    const val TRANSITION_EXIT = "exit"
    const val TRANSITION_BOTH = "both"

    /** 滞回死区下限（米）。 */
    const val MIN_HYSTERESIS_M = 20f

    enum class Position { UNKNOWN, INSIDE, OUTSIDE }

    /** 持久化状态：确认位置 + 反向迁移挂起起点墙钟（0=无挂起）。 */
    data class State(val position: Position = Position.UNKNOWN, val pendingSinceMs: Long = 0L)

    /** 一次测距采样：到圆心距离（米）、定位精度（0=未知，滞回取死区下限）、采样墙钟 ms。 */
    data class Sample(val distanceMeters: Float, val accuracyMeters: Float, val timestampMs: Long)

    /** 围栏规格：半径米 + 关注迁移（enter/exit/both）+ 停留确认秒（0=立即）。 */
    data class Spec(val radiusM: Double, val transition: String = TRANSITION_BOTH, val dwellSec: Int = 0)

    /** 评估结果：新状态（无论是否触发都应持久化）+ 命中的迁移（null=不触发）。 */
    data class Eval(val state: State, val transition: String? = null)

    /** 评估一次采样。迁移命中但不在 spec.transition 关注范围时状态照常迁移、不发出触发。 */
    fun eval(state: State, spec: Spec, sample: Sample): Eval {
        val hysteresis = maxOf(MIN_HYSTERESIS_M, sample.accuracyMeters)
        val observed = when {
            sample.distanceMeters <= spec.radiusM -> Position.INSIDE
            sample.distanceMeters > spec.radiusM + hysteresis -> Position.OUTSIDE
            else -> null // 死区：维持原状（含挂起）
        } ?: return Eval(state)

        // 首采样静默落位
        if (state.position == Position.UNKNOWN) return Eval(State(observed))

        // 回到确认态：作废反向挂起
        if (observed == state.position) {
            return if (state.pendingSinceMs != 0L) Eval(state.copy(pendingSinceMs = 0L)) else Eval(state)
        }

        // 反向迁移：dwell 停留确认
        val dwellMs = spec.dwellSec.coerceAtLeast(0) * 1000L
        if (dwellMs > 0) {
            if (state.pendingSinceMs == 0L) return Eval(state.copy(pendingSinceMs = sample.timestampMs))
            if (sample.timestampMs - state.pendingSinceMs < dwellMs) return Eval(state)
        }
        val raw = if (observed == Position.INSIDE) TRANSITION_ENTER else TRANSITION_EXIT
        val fire = spec.transition == TRANSITION_BOTH || spec.transition == raw
        return Eval(State(observed), if (fire) raw else null)
    }
}
