package com.pyassist.trigger.event

import android.app.Activity
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * NFC 标签跳板（无 UI）：系统 TAG_DISCOVERED → 读 Tag.getId() 转 hex + 尝试 Ndef TextRecord 文本
 * （失败容忍为空串）→ 投递 nfc_tag 事件给 EventTriggerDispatcher（与 SystemEventReceiver 同一
 * 分发路径，防抖/过滤/条件门控全沿用）→ 立即 finish。无 NFC 硬件时静默 finish，不崩。
 */
class NfcTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            // 无 NFC 硬件（uses-feature required=false，可能仍被唤起）：判空静默跳过
            if (NfcAdapter.getDefaultAdapter(this) == null) return
            val tag: Tag? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            } else {
                @Suppress("DEPRECATION") intent?.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            }
            if (tag == null) {
                Log.w(TAG, "NFC intent 无 EXTRA_TAG，忽略")
                return
            }
            val tagId = tag.id?.joinToString("") { "%02X".format(it) }.orEmpty()
            val ndefText = readNdefText(tag)
            Log.i(TAG, "识别 NFC 标签 tag_id=$tagId ndef=${ndefText.length}字")
            EventTriggerDispatcher.dispatch(
                applicationContext, EventConfig.NFC_TAG,
                mapOf("tag_id" to tagId, "ndef_text" to ndefText)
            )
        } catch (t: Throwable) {
            Log.e(TAG, "NFC 标签处理失败", t)
        } finally {
            finish()
        }
    }

    /** 尝试读 NDEF 第一条 TextRecord 文本；卡不支持 Ndef/读失败/无文本记录一律返回空串。 */
    private fun readNdefText(tag: Tag): String = try {
        val ndef = Ndef.get(tag) ?: return ""
        ndef.connect()
        try {
            val msg: NdefMessage? = ndef.cachedNdefMessage ?: ndef.ndefMessage
            msg?.records?.firstNotNullOfOrNull { parseTextRecord(it) }.orEmpty()
        } finally {
            runCatching { ndef.close() }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "NDEF 读取失败（按无文本处理）", t)
        ""
    }

    /** 解析 NDEF Text Record（RTD_TEXT）：首字节 bit7=编码（0=UTF-8/1=UTF-16），低 6 位=语言码长度。 */
    private fun parseTextRecord(record: NdefRecord): String? {
        if (record.tnf != NdefRecord.TNF_WELL_KNOWN || !record.type.contentEquals(NdefRecord.RTD_TEXT)) {
            return null
        }
        val payload = record.payload ?: return null
        if (payload.isEmpty()) return null
        val status = payload[0].toInt()
        val langLen = status and 0x3F
        if (payload.size < 1 + langLen) return null
        val charset = if (status and 0x80 == 0) Charsets.UTF_8 else Charsets.UTF_16
        return String(payload, 1 + langLen, payload.size - 1 - langLen, charset)
    }

    private companion object {
        const val TAG = "NfcTrampoline"
    }
}
