package com.pyassist.trigger.event

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * 蓝牙设备连接事件接收器：ACTION_ACL_CONNECTED/DISCONNECTED → bt_device_connected/bt_device_disconnected。
 *
 * 有线耳机走 ACTION_HEADSET_PLUG（HeadsetReceiver，只覆盖 3.5mm/Type-C）；
 * 蓝牙耳机/音箱/手环等一切 ACL 连接走本通道。extras 带 name/mac，
 * 脚本可按 MAC 过滤只响应自己的设备（蓝牙耳机断连重连频繁，建议过滤）。
 * 注册方式同 HeadsetReceiver：Manifest 静态为主、PythonService 动态兜底，双通道防抖去重。
 */
class BluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> EventConfig.BT_DEVICE_CONNECTED
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> EventConfig.BT_DEVICE_DISCONNECTED
            else -> return
        }
        @Suppress("DEPRECATION")
        val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        val extra = mutableMapOf<String, String>()
        device?.let {
            // API 31+ 读 name/address 需要 BLUETOOTH_CONNECT，未授权时 SecurityException，逐个兜底不崩
            try {
                it.name?.let { n -> extra["name"] = n }
            } catch (_: SecurityException) {}
            try {
                extra["mac"] = it.address
            } catch (_: SecurityException) {}
        }
        EventTriggerDispatcher.dispatch(context, event, extra)
    }

    companion object {
        /** 动态注册蓝牙连接监听（PythonService 内兜底用），返回接收器实例（注销时用）。 */
        fun register(context: Context): BluetoothReceiver {
            val receiver = BluetoothReceiver()
            ContextCompat.registerReceiver(
                context, receiver,
                IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            return receiver
        }

        /** 注销动态监听；重复/异常注销吞掉。 */
        fun unregister(context: Context, receiver: BluetoothReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }
}
