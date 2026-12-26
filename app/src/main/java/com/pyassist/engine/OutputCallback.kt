package com.pyassist.engine

/** Python→Kotlin 输出回调。实现里禁止直接操作 UI。 */
interface OutputCallback {
    fun onOutput(tag: String, text: String)   // tag: "OUT" | "ERR"
}
