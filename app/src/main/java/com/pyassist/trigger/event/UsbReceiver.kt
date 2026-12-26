package com.pyassist.trigger.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * USB 连接/断开触发器。
 */
class UsbReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                Log.i(TAG, "USB 设备连接")
                EventTriggerDispatcher.dispatch(context, EventConfig.USB_CONNECTED, emptyMap())
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                Log.i(TAG, "USB 设备断开")
                EventTriggerDispatcher.dispatch(context, EventConfig.USB_DISCONNECTED, emptyMap())
            }
        }
    }

    companion object {
        private const val TAG = "UsbReceiver"

        fun register(context: Context): UsbReceiver {
            val receiver = UsbReceiver()
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            context.registerReceiver(receiver, filter)
            return receiver
        }

        fun unregister(context: Context, receiver: UsbReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
        }
    }
}
