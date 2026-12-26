package com.pyassist.api

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Python→Kotlin：蓝牙能力（开关状态/已配对/已连接/BLE 扫描/GATT 读写与通知）。
 * 权限缺失返回 "no_permission" 或 {"ok":false,...}，不抛异常；
 * GATT/profile 异步回调一律 CountDownLatch 转阻塞（调用方是 :py 进程执行线程，非主线程，可安全阻塞）。
 */
@SuppressLint("MissingPermission") // 运行时权限在各方法入口手动检查
class BtApi(private val ctx: Context) {

    /** Python→Kotlin：蓝牙是否已开启（无权限/异常按 false 处理，不崩）。 */
    fun isEnabled(): Boolean = try {
        adapter()?.isEnabled == true
    } catch (t: Throwable) {
        Log.w(TAG, "isEnabled 失败", t)
        false
    }

    /** Python→Kotlin：已配对设备 JSON [{"name","mac","type"}]；无 BLUETOOTH_CONNECT 返回 "no_permission"。 */
    fun pairedJson(): String {
        if (!hasConnectPerm()) return "no_permission"
        val bt = adapter() ?: return "[]"
        return try {
            val arr = JSONArray()
            for (d in bt.bondedDevices) {
                arr.put(
                    JSONObject()
                        .put("name", d.name ?: "")
                        .put("mac", d.address ?: "")
                        .put("type", typeString(d.type))
                )
            }
            arr.toString()
        } catch (t: Throwable) {
            Log.w(TAG, "pairedJson 失败", t)
            "[]"
        }
    }

    /**
     * Python→Kotlin：当前已连接设备 JSON [{"name","mac","profile","battery"}]（HEADSET/A2DP/GATT 三个 profile 汇总）。
     * 无权限返回 "no_permission"，无连接返回 "[]"。
     * battery 固定 -1：BluetoothDevice.getBatteryLevel() 是 @SystemApi（android-35 公开 stub 中不存在），
     * 应用层无法读取外设电量。
     */
    fun connectedJson(): String {
        if (!hasConnectPerm()) return "no_permission"
        val bt = adapter() ?: return "[]"
        val arr = JSONArray()
        for (profile in intArrayOf(BluetoothProfile.HEADSET, BluetoothProfile.A2DP, BluetoothProfile.GATT)) {
            for (d in connectedDevicesOfProfile(bt, profile)) {
                arr.put(
                    JSONObject()
                        .put("name", d.name ?: "")
                        .put("mac", d.address ?: "")
                        .put("profile", profileName(profile))
                        .put("battery", BATTERY_UNAVAILABLE)
                )
            }
        }
        return arr.toString()
    }

    /**
     * Python→Kotlin：连接并发现 GATT 服务，输出
     * {"ok":true,"services":{"<serviceUuid>":["<charUuid>",...]}} 或 {"ok":false,"err":"..."}；必 close gatt。
     */
    fun gattServicesJson(mac: String, timeoutMs: Int): String {
        val session = connectAndDiscover(mac, timeoutMs) ?: return errJson(lastConnectError)
        return try {
            val services = JSONObject()
            for (svc in session.gatt.services) {
                val chars = JSONArray()
                for (ch in svc.characteristics) chars.put(ch.uuid.toString())
                services.put(svc.uuid.toString(), chars)
            }
            JSONObject().put("ok", true).put("services", services).toString()
        } catch (t: Throwable) {
            errJson(t.message ?: t.javaClass.simpleName)
        } finally {
            session.gatt.close()
        }
    }

    /** Python→Kotlin：读取特征值，{"ok":true,"hex":"..."} 或 {"ok":false,"err":"..."}；必 close gatt。 */
    fun gattRead(mac: String, service: String, char: String, timeoutMs: Int): String {
        val session = connectAndDiscover(mac, timeoutMs) ?: return errJson(lastConnectError)
        try {
            val ch = findChar(session.gatt, service, char)
                ?: return errJson("char_not_found")
            if (!session.gatt.readCharacteristic(ch)) return errJson("read_rejected")
            if (!session.cb.readLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
                return errJson("read_timeout")
            }
            val value = session.cb.readValue
            return if (session.cb.readOk && value != null) okHexJson(value)
            else errJson("read_failed")
        } catch (t: Throwable) {
            return errJson(t.message ?: t.javaClass.simpleName)
        } finally {
            session.gatt.close()
        }
    }

    /**
     * Python→Kotlin：订阅通知（setCharacteristicNotification + 写 CCC 0x2902）并等待首条数据，
     * 返回格式同 gattRead；必 close gatt。
     */
    fun gattNotify(mac: String, service: String, char: String, timeoutMs: Int): String {
        val session = connectAndDiscover(mac, timeoutMs) ?: return errJson(lastConnectError)
        try {
            val ch = findChar(session.gatt, service, char)
                ?: return errJson("char_not_found")
            if (!session.gatt.setCharacteristicNotification(ch, true)) return errJson("notify_rejected")
            val ccc = ch.getDescriptor(CCC_UUID) ?: return errJson("ccc_not_found")
            val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // API 33+ 新签名：返回值即时告知是否受理
                session.gatt.writeDescriptor(ccc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ccc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    session.gatt.writeDescriptor(ccc)
                }
            }
            if (!accepted) return errJson("ccc_write_rejected")
            if (!session.cb.descLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
                return errJson("ccc_write_timeout")
            }
            if (!session.cb.descOk) return errJson("ccc_write_failed")
            if (!session.cb.notifyLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
                return errJson("notify_timeout")
            }
            val value = session.cb.notifyValue ?: return errJson("notify_failed")
            return okHexJson(value)
        } catch (t: Throwable) {
            return errJson(t.message ?: t.javaClass.simpleName)
        } finally {
            session.gatt.close()
        }
    }

    /**
     * Python→Kotlin：BLE 扫描 timeoutMs 毫秒，输出去重设备 [{"name","mac","rssi"}]（name 可为 null）；
     * 无 BLUETOOTH_SCAN 返回 "no_permission"；结束（含超时/失败）必 stopScan。
     */
    fun scanJson(timeoutMs: Int): String {
        if (!hasScanPerm()) return "no_permission"
        if (!hasConnectPerm()) return "no_permission" // 读 device.name 需要 CONNECT
        val bt = adapter() ?: return "[]"
        val scanner = try {
            bt.bluetoothLeScanner
        } catch (t: Throwable) {
            null
        } ?: return "[]" // 蓝牙关闭时 scanner 为 null
        val seen = LinkedHashMap<String, JSONObject>()
        val done = CountDownLatch(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val mac = result.device?.address ?: return
                if (!seen.containsKey(mac)) {
                    seen[mac] = JSONObject()
                        .put("name", result.device.name ?: JSONObject.NULL)
                        .put("mac", mac)
                        .put("rssi", result.rssi)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "扫描失败: $errorCode")
                done.countDown()
            }
        }
        return try {
            scanner.startScan(cb)
            done.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            JSONArray(seen.values.toList()).toString()
        } catch (t: Throwable) {
            Log.w(TAG, "scanJson 失败", t)
            "[]"
        } finally {
            try {
                scanner.stopScan(cb)
            } catch (t: Throwable) {
                Log.w(TAG, "stopScan 失败", t)
            }
        }
    }

    /**
     * Python→Kotlin：写特征值（hex 负载）。withResponse=true 走 WRITE_TYPE_DEFAULT 等 onCharacteristicWrite 回执；
     * false 走 WRITE_TYPE_NO_RESPONSE（写队列受理即算成功）。{"ok":true} 或 {"ok":false,"err":"..."}；必 close gatt。
     */
    fun gattWrite(mac: String, service: String, char: String, hex: String, withResponse: Boolean, timeoutMs: Int): String {
        val payload = try {
            hexToBytes(hex)
        } catch (t: Throwable) {
            return errJson("bad_hex")
        }
        val session = connectAndDiscover(mac, timeoutMs) ?: return errJson(lastConnectError)
        try {
            val ch = findChar(session.gatt, service, char)
                ?: return errJson("char_not_found")
            val writeType = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // API 33+ 新签名：返回值即时告知是否受理
                session.gatt.writeCharacteristic(ch, payload, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.writeType = writeType
                    ch.value = payload
                    session.gatt.writeCharacteristic(ch)
                }
            }
            if (!accepted) return errJson("write_rejected")
            if (!withResponse) return JSONObject().put("ok", true).toString() // 免回应写无回执可等
            if (!session.cb.writeLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
                return errJson("write_timeout")
            }
            return if (session.cb.writeOk) JSONObject().put("ok", true).toString()
            else errJson("write_failed")
        } catch (t: Throwable) {
            return errJson(t.message ?: t.javaClass.simpleName)
        } finally {
            session.gatt.close()
        }
    }

    // ===== 内部实现 =====

    private fun adapter(): BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun hasConnectPerm(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasScanPerm(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    /** 经 BluetoothProfile.ServiceListener 取某 profile 的已连接设备（3 秒代理连接超时）。 */
    private fun connectedDevicesOfProfile(bt: BluetoothAdapter, profile: Int): List<BluetoothDevice> {
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<BluetoothProfile>(1)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                holder[0] = proxy
                latch.countDown()
            }

            override fun onServiceDisconnected(profileId: Int) {
                // 无持续操作，无需处理
            }
        }
        val ok = try {
            bt.getProfileProxy(ctx, listener, profile)
        } catch (t: Throwable) {
            Log.w(TAG, "getProfileProxy 失败: $profile", t)
            false
        }
        if (!ok) return emptyList()
        latch.await(PROFILE_PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val proxy = holder[0] ?: return emptyList()
        return try {
            proxy.connectedDevices ?: emptyList()
        } catch (t: Throwable) {
            Log.w(TAG, "读已连接设备失败: $profile", t)
            emptyList()
        } finally {
            try {
                bt.closeProfileProxy(profile, proxy)
            } catch (t: Throwable) {
                Log.w(TAG, "closeProfileProxy 失败: $profile", t)
            }
        }
    }

    private class GattSession(val gatt: BluetoothGatt, val cb: GattCallback)

    /** connectGatt(autoConnect=false) → 等连接 → discoverServices → 等服务发现；任一步失败/超时返回 null。 */
    private fun connectAndDiscover(mac: String, timeoutMs: Int): GattSession? {
        lastConnectError = "unknown"
        if (!hasConnectPerm()) {
            lastConnectError = "no_permission"
            return null
        }
        val bt = adapter() ?: run {
            lastConnectError = "no_adapter"
            return null
        }
        val device = try {
            bt.getRemoteDevice(mac)
        } catch (t: Throwable) {
            lastConnectError = "bad_mac"
            return null
        }
        val cb = GattCallback()
        val gatt = try {
            device.connectGatt(ctx, false, cb)
        } catch (t: Throwable) {
            lastConnectError = t.message ?: "connect_error"
            null
        } ?: run {
            lastConnectError = "connect_rejected"
            return null
        }
        val fail = { err: String ->
            lastConnectError = err
            try {
                gatt.close()
            } catch (_: Throwable) {
            }
            null
        }
        if (!cb.connLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
            return fail("connect_timeout")
        }
        if (!cb.connected) return fail("connect_failed")
        if (!cb.svcLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
            return fail("discover_timeout")
        }
        if (!cb.svcOk) return fail("discover_failed")
        // MTU 协商（中文文本写入超 20 字节默认载荷时必需）：尽力而为，失败不阻断（退化为 20 字节分包前的默认行为）
        try {
            if (gatt.requestMtu(MTU_REQUEST)) {
                cb.mtuLatch.await(MTU_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "requestMtu 失败（按默认 MTU 继续）", t)
        }
        return GattSession(gatt, cb)
    }

    /** 最近一次 connectAndDiscover 的失败原因（gatt* 系列方法共用，执行器单线程调用，无并发问题）。 */
    @Volatile
    private var lastConnectError: String = "unknown"

    private fun findChar(
        gatt: BluetoothGatt,
        service: String,
        char: String
    ): BluetoothGattCharacteristic? {
        val svc = gatt.getService(UUID.fromString(service)) ?: return null
        return svc.getCharacteristic(UUID.fromString(char))
    }

    private fun okHexJson(value: ByteArray): String =
        JSONObject().put("ok", true).put("hex", toHex(value)).toString()

    private fun errJson(err: String): String =
        JSONObject().put("ok", false).put("err", err).toString()

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace(":", "")
        require(clean.length % 2 == 0) { "odd_hex_len" }
        return clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun typeString(type: Int): String = when (type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
        BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
        else -> "UNKNOWN"
    }

    private fun profileName(profile: Int): String = when (profile) {
        BluetoothProfile.HEADSET -> "HEADSET"
        BluetoothProfile.A2DP -> "A2DP"
        BluetoothProfile.GATT -> "GATT"
        else -> "P$profile"
    }

    /**
     * GATT 回调：连接/服务发现/读/通知/描述符写各一对 latch+结果。
     * 注意 targetSdk 34：onCharacteristicRead/onCharacteristicChanged 以 API 33+ 带 ByteArray 的新签名为准
     * （characteristic.value 在新 target 下不再回填），旧签名仅 API <33 兜底。
     */
    private class GattCallback : BluetoothGattCallback() {
        val connLatch = CountDownLatch(1)
        val svcLatch = CountDownLatch(1)
        val readLatch = CountDownLatch(1)
        val writeLatch = CountDownLatch(1)
        val notifyLatch = CountDownLatch(1)
        val descLatch = CountDownLatch(1)
        val mtuLatch = CountDownLatch(1)

        @Volatile
        var connected = false

        @Volatile
        var svcOk = false

        @Volatile
        var readOk = false

        @Volatile
        var readValue: ByteArray? = null

        @Volatile
        var writeOk = false

        @Volatile
        var notifyValue: ByteArray? = null

        @Volatile
        var descOk = false

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connected = true
                    if (!gatt.discoverServices()) {
                        svcLatch.countDown() // discoverServices 被拒，svcOk 保持 false
                    }
                    connLatch.countDown()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    connLatch.countDown()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            svcOk = status == BluetoothGatt.GATT_SUCCESS
            svcLatch.countDown()
        }

        // API 33+ 新签名（targetSdk 34 走这里，value 直接携带）
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            readOk = status == BluetoothGatt.GATT_SUCCESS
            readValue = value
            readLatch.countDown()
        }

        // 旧签名兜底（API <33 才生效；33+ 框架只回调新签名，此处不会被触发）
        @Deprecated("deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                readOk = status == BluetoothGatt.GATT_SUCCESS
                @Suppress("DEPRECATION")
                readValue = characteristic.value
                readLatch.countDown()
            }
        }

        // API 33+ 新签名
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            notifyValue = value
            notifyLatch.countDown()
        }

        // 旧签名兜底（API <33）
        @Deprecated("deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                notifyValue = characteristic.value
                notifyLatch.countDown()
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            descOk = status == BluetoothGatt.GATT_SUCCESS
            descLatch.countDown()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writeOk = status == BluetoothGatt.GATT_SUCCESS
            writeLatch.countDown()
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "MTU 协商结果: $mtu (status=$status)")
            mtuLatch.countDown()
        }
    }

    companion object {
        private const val TAG = "BtApi"
        private const val BATTERY_UNAVAILABLE = -1
        private const val PROFILE_PROXY_TIMEOUT_MS = 3000L

        /** 连接后协商的目标 MTU（覆盖一条中文通知的写入长度）。 */
        private const val MTU_REQUEST = 185
        private const val MTU_TIMEOUT_MS = 1500L
        private val CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
