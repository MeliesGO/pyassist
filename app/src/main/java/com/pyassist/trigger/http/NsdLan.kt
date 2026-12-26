package com.pyassist.trigger.http

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.pyassist.webide.WebIdeServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** 一台已解析出地址的局域网对端。serviceName 是 NSD 服务名（去重/丢失移除的键）。 */
data class DiscoveredPeer(
    val serviceName: String,
    val name: String,
    val host: String,
    val port: Int,
    val wsPort: Int = 0,
    val role: String = "phone",
    val foundAt: Long
)

/**
 * 局域网 mDNS（NSD）设备发现（Step 43）：设备管理页免手输 IP 直选对端。
 *
 * 双向职责：
 * - 注册侧：HttpTriggerServer 启动时把本机服务广播为 `_pyassist._tcp.` 服务
 *   （服务名 PyAssist-<型号>，TXT 仅带 model——**绝不广播 token**，交换凭证仍走 /pair 配对码）；
 * - 发现侧：设备管理页可见期间持续监听同类型服务并解析出 host:port，
 *   本机自己注册的服务会被过滤，不出现在发现列表。
 *
 * 权限：Manifest 已声明 CHANGE_WIFI_MULTICAST_STATE + NEARBY_WIFI_DEVICES（neverForLocation）；
 * API 33+ 后者是运行时权限，设备管理页先引导授权再调 startDiscovery。
 * 发现期间持有组播锁（HyperOS 等 ROM 不持锁收不到 mDNS 报文）。
 */
object NsdLan {

    /** mDNS 服务类型（PC 桌面端以后按同一类型加入即可互发现）。 */
    const val SERVICE_TYPE = "_pyassist._tcp."

    private const val TAG = "NsdLan"

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** 本机实际注册成功的服务名（冲突时系统会自动改名），发现侧据此过滤自己。 */
    @Volatile
    private var ownServiceName: String? = null

    private val peerMap = ConcurrentHashMap<String, DiscoveredPeer>()

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())

    /** 当前发现的局域网对端列表（发现停止时清空）。 */
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _discovering = MutableStateFlow(false)

    /** 发现是否在进行中（UI 扫描动画用）。 */
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    // ─── 注册侧（被 HttpTriggerServer.start/stop 调用） ───

    /** 把本机 HTTP 服务广播到局域网（幂等：已注册则跳过）。 */
    @Synchronized
    fun registerService(context: Context) {
        if (registrationListener != null) return
        val manager = nsdManager(context)
        val model = (android.os.Build.MODEL ?: "unknown").ifBlank { "unknown" }
        val info = NsdServiceInfo().apply {
            serviceName = "PyAssist-$model"
            serviceType = SERVICE_TYPE
            port = HttpTriggerServer.PORT
            // TXT 只放展示性元数据；token 等凭证一律不走 mDNS
            setAttribute("model", model)
            setAttribute("role", "phone")
            setAttribute("wsPort", WebIdeServer.PORT.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                ownServiceName = serviceInfo.serviceName
                Log.i(TAG, "mDNS 服务已注册：${serviceInfo.serviceName} port=${serviceInfo.port}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS 注册失败 errorCode=$errorCode（不影响 HTTP 服务本身）")
                registrationListener = null
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS 服务已注销：${serviceInfo.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS 注销失败 errorCode=$errorCode")
            }
        }
        registrationListener = listener
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS 注册调用失败", t)
            registrationListener = null
        }
    }

    /** 停止广播（幂等）。 */
    @Synchronized
    fun unregisterService() {
        val listener = registrationListener ?: return
        registrationListener = null
        ownServiceName = null
        try {
            nsdManager?.unregisterService(listener)
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS 注销调用失败", t)
        }
    }

    // ─── 发现侧（设备管理页可见期间调用） ───

    /** 开始监听局域网内的 PyAssist 服务（幂等）。调用方需已持有 NEARBY_WIFI_DEVICES（API 33+）。 */
    @Synchronized
    fun startDiscovery(context: Context) {
        if (discoveryListener != null) return
        val manager = nsdManager(context)
        peerMap.clear()
        publishPeers()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == ownServiceName) return // 过滤自己
                Log.d(TAG, "发现服务：${serviceInfo.serviceName}，解析中…")
                try {
                    manager.resolveService(serviceInfo, resolveListener)
                } catch (t: Throwable) {
                    Log.w(TAG, "解析调用失败：${serviceInfo.serviceName}", t)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (peerMap.remove(serviceInfo.serviceName) != null) {
                    Log.i(TAG, "服务离线：${serviceInfo.serviceName}")
                    publishPeers()
                }
            }

            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "mDNS 发现已启动：$serviceType")
                _discovering.value = true
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "mDNS 发现已停止：$serviceType")
                _discovering.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS 发现启动失败 errorCode=$errorCode")
                _discovering.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS 发现停止失败 errorCode=$errorCode")
            }
        }
        discoveryListener = listener
        acquireMulticastLock(context)
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS 发现调用失败", t)
            discoveryListener = null
            releaseMulticastLock()
        }
    }

    /** 解析监听器：单个实例复用（API 34 支持并发解析；失败仅记日志不重试）。 */
    private val resolveListener = object : NsdManager.ResolveListener {
        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            val host = serviceInfo.host?.hostAddress ?: return
            if (serviceInfo.serviceName == ownServiceName) return
            val attrs = serviceInfo.attributes ?: emptyMap()
            fun attr(key: String) = attrs[key]?.let { String(it, Charsets.UTF_8) } ?: ""
            val model = attr("model")
            val wsPort = attr("wsPort").toIntOrNull() ?: 0
            val role = attr("role").ifBlank { "phone" }
            peerMap[serviceInfo.serviceName] = DiscoveredPeer(
                serviceName = serviceInfo.serviceName,
                name = model.ifBlank { null } ?: serviceInfo.serviceName.removePrefix("PyAssist-"),
                host = host,
                port = serviceInfo.port,
                wsPort = wsPort,
                role = role,
                foundAt = System.currentTimeMillis()
            )
            publishPeers()
            Log.i(TAG, "解析成功：${serviceInfo.serviceName} → $host:${serviceInfo.port}")
        }

        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "解析失败：${serviceInfo.serviceName} errorCode=$errorCode")
        }
    }

    /** 停止监听并清空发现列表（幂等）。 */
    @Synchronized
    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        _discovering.value = false
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS 停止发现调用失败", t)
        }
        releaseMulticastLock()
        peerMap.clear()
        publishPeers()
    }

    /** 重新扫描：停掉当前发现立即重启（设备管理页「重新扫描」按钮用）。 */
    fun rescan(context: Context) {
        stopDiscovery()
        startDiscovery(context)
    }

    private fun publishPeers() {
        _peers.value = peerMap.values.sortedBy { it.name }
    }

    private fun nsdManager(context: Context): NsdManager {
        return nsdManager ?: run {
            val m = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsdManager = m
            m
        }
    }

    /** 组播锁：部分 ROM（HyperOS）不持锁时 mDNS 报文被 WiFi 驱动过滤，发现不到任何服务。 */
    private fun acquireMulticastLock(context: Context) {
        if (multicastLock?.isHeld == true) return
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("pyassist_nsd").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "组播锁获取失败（可能发现不到设备）", t)
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "组播锁释放失败", t)
        }
        multicastLock = null
    }
}
