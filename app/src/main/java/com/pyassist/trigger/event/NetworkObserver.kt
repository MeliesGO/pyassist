package com.pyassist.trigger.event

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log

/**
 * 网络变化监听（Step 10）：ConnectivityManager.registerDefaultNetworkCallback，
 * 在 PythonService（:py 进程）内注册/注销——因此网络事件依赖引擎服务存活。
 * 触发 network_change 事件，extras 带 {"transport":"wifi|cellular"}。
 *
 * ⚠️ 文档外决策：
 * 1. 注册瞬间系统会立即回调一次当前网络状态，这次不算"变化"，跳过；
 * 2. 非 wifi/cellular 的网络（以太网/VPN 等）不在契约取值内，不触发。
 */
class NetworkObserver(context: Context) {

    private val appCtx = context.applicationContext
    private val connectivityManager = appCtx.getSystemService(ConnectivityManager::class.java)

    @Volatile
    private var registered = false

    /** 注册成功后的第一次回调是注册时的当前网络快照，跳过。 */
    @Volatile
    private var skipInitial = true

    /** 上次已知的 WiFi SSID（SSID 变化才发 wifi_connected，防同网抖动重发）。 */
    @Volatile
    private var lastSsid: String? = null

    /** 上次网络类型（wifi_connected 在「非 wifi → wifi」迁移时即使同 SSID 也要发）。 */
    @Volatile
    private var lastTransport: String? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (skipInitial) {
                skipInitial = false
                // 初始快照也记录一次 SSID/类型（不作为「连接」事件发）
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    lastSsid = currentSsid()
                    lastTransport = "wifi"
                }
                return
            }
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> return
            }
            // Step 27：连上/切换 WiFi → wifi_connected（extras 带 ssid，触发器按 SSID 过滤）。
            // 触发条件：从非 wifi 迁到 wifi（断网重连同 SSID 也算），或在线时 SSID 变化
            if (transport == "wifi") {
                val ssid = currentSsid()
                if (ssid != null && (lastTransport != "wifi" || ssid != lastSsid)) {
                    EventTriggerDispatcher.dispatch(
                        appCtx, EventConfig.WIFI_CONNECTED, mapOf("ssid" to ssid)
                    )
                }
                lastSsid = ssid
            }
            lastTransport = transport
            EventTriggerDispatcher.dispatch(
                appCtx, EventConfig.NETWORK_CHANGE,
                mapOf(EventTriggerDispatcher.KEY_TRANSPORT to transport)
            )
        }

        override fun onLost(network: Network) {
            // 断网：重置迁移判定，下次连上任何 WiFi 都算一次「连接」
            lastTransport = null
        }
    }

    /**
     * 当前 WiFi SSID（去引号）；无定位权限/未连 WiFi 返回 null。
     * （Android 8.1+ 读 SSID 需定位权限，扩展权限里已有；读不到就静默跳过 wifi_connected。）
     */
    private fun currentSsid(): String? {
        return try {
            val wm = appCtx.getSystemService(android.net.wifi.WifiManager::class.java)
            val raw = wm?.connectionInfo?.ssid ?: return null
            val cleaned = raw.removePrefix("\"").removeSuffix("\"")
            if (cleaned.isBlank() || cleaned == "<unknown ssid>") null else cleaned
        } catch (t: Throwable) {
            Log.w(TAG, "读取 SSID 失败", t)
            null
        }
    }

    /** 注册默认网络回调（幂等）。 */
    fun register() {
        if (registered) return
        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (t: Throwable) {
            Log.e(TAG, "注册网络回调失败", t)
        }
    }

    /** 注销网络回调（幂等）。 */
    fun unregister() {
        if (!registered) return
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (t: Throwable) {
            Log.e(TAG, "注销网络回调失败", t)
        }
        registered = false
    }

    companion object {
        private const val TAG = "NetworkObserver"
    }
}
