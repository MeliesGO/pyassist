package com.pyassist.api.accessibility

import com.pyassist.api.PermissionGate

/**
 * Python→Kotlin：无障碍能力转发层，经 PyAssistBridge.accessibility 暴露给 pyassist 包。
 * 服务未连接（未授权/被系统回收）时降级返回 null/false，不抛异常，脚本不崩溃。
 * P1 权限沙箱：全部方法首行闸 `a11y`（权限拒绝抛 PermissionDeniedException；可用性缺失仍不抛）。
 */
class AccessibilityApi {

    private fun gate() = PermissionGate.check("a11y")

    /** Python→Kotlin：当前界面全部文本（List 由 Chaquopy 自动转 Python list）；未授权返回 null（Python 侧 None）。 */
    fun screenText(): List<String>? {
        gate()
        return PyAccessibilityService.instance?.readScreenText()
    }

    /** Python→Kotlin：当前界面 text 非空节点的文本+屏幕绝对坐标（JSON 数组字符串）；未授权/无根节点返回 null（Python 侧 None）。 */
    fun screenNodesJson(): String? {
        gate()
        return PyAccessibilityService.instance?.readScreenNodesJson()
    }

    /** Python→Kotlin：屏幕绝对像素坐标点击；返回是否成功派发，未授权返回 false。 */
    fun click(x: Int, y: Int): Boolean {
        gate()
        return PyAccessibilityService.instance?.click(x, y) ?: false
    }

    /** Python→Kotlin：全局返回键；未授权返回 false。 */
    fun back(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalBack() ?: false
    }

    /** Python→Kotlin：回桌面；未授权返回 false。 */
    fun home(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalHome() ?: false
    }

    /** Python→Kotlin：屏幕绝对像素坐标长按 holdMs 毫秒；未授权返回 false。 */
    fun longClick(x: Int, y: Int, holdMs: Int): Boolean {
        gate()
        return PyAccessibilityService.instance?.longClick(x, y, holdMs) ?: false
    }

    /** Python→Kotlin：从 (x1, y1) 滑动到 (x2, y2)，时长 durationMs 毫秒；未授权返回 false。 */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        gate()
        return PyAccessibilityService.instance?.swipe(x1, y1, x2, y2, durationMs) ?: false
    }

    /** Python→Kotlin：向当前输入焦点整体注入文本；未授权/无焦点输入框返回 false。 */
    fun inputText(text: String): Boolean {
        gate()
        return PyAccessibilityService.instance?.inputText(text) ?: false
    }

    /** Python→Kotlin：打开最近任务；未授权返回 false。 */
    fun globalRecents(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalRecents() ?: false
    }

    /** Python→Kotlin：展开通知栏；未授权返回 false。 */
    fun globalNotifications(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalNotifications() ?: false
    }

    /** Python→Kotlin：展开快捷设置；未授权返回 false。 */
    fun globalQuickSettings(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalQuickSettings() ?: false
    }

    /** Python→Kotlin：锁屏；未授权返回 false。 */
    fun globalLockScreen(): Boolean {
        gate()
        return PyAccessibilityService.instance?.globalLockScreen() ?: false
    }

    /** Python→Kotlin：截屏 JPEG 字节（宽≤maxWidth 等比缩放；视觉操作用）；API<30/未授权/超时返回 null（Python 侧 None）。 */
    fun screenshotJpeg(maxWidth: Int): ByteArray? {
        gate()
        return PyAccessibilityService.instance?.screenshotJpeg(maxWidth)
    }
}
