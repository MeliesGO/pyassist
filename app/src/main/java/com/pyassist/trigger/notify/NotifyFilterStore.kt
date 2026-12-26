package com.pyassist.trigger.notify

import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * NOTIFICATION 触发器的 configJson（Part 1.6 契约为 {"packages":["com.tencent.mm"],"keyword":"取件"}）。
 * v2 扩展（C1+C2，向后兼容：旧字段语义不变，缺省字段=不过滤）：
 * - packages：空数组 = 全部应用
 * - keyword：旧字段，title+text 普通包含（不受 regex 影响），保留兼容旧数据
 * - title/text：标题/正文分开匹配（空串=不过滤）；regex=true 时按正则解释，多关键词 OR 用 `a|b`
 * - removed：true = 通知被移除时触发（onNotificationRemoved，下载完成/已读撤下类信号），
 *   到达时不再触发；false = 旧行为，到达触发
 * - 匹配语义：所有非空条件 AND；非法正则该条件按不匹配处理（fail-closed，UI 保存时已校验）
 */
@Serializable
data class NotifyConfig(
    val packages: List<String> = emptyList(),
    val keyword: String? = null,
    val title: String = "",
    val text: String = "",
    val regex: Boolean = false,
    /** 通知消失（被移除）时触发；false = 通知到达时触发（旧行为）。 */
    val removed: Boolean = false,
    /** 最小触发间隔（秒），0 = 不限频。 */
    val minIntervalSec: Int = 0
) {
    /** 序列化为落库的 configJson 字符串。 */
    fun toJson(): String = json.encodeToString(serializer(), this)

    /**
     * 匹配判定：包名白名单 → keyword（title/text 包含）→ title → text，非空条件全部 AND。
     * 到达/移除两条通路共用（removed 维度由 findMatches 过滤）。
     * ⚠️ 参数名与字段同名（title/text）：模式一律经 this.title/this.text 取字段，勿混淆。
     */
    fun matches(packageName: String, title: String, text: String): Boolean {
        if (packages.isNotEmpty() && packageName !in packages) return false
        val kw = keyword?.trim().orEmpty()
        if (kw.isNotEmpty() && !(title.contains(kw) || text.contains(kw))) return false
        val titlePattern = this.title.trim()
        if (titlePattern.isNotEmpty() && !fieldMatches(titlePattern, title)) return false
        val textPattern = this.text.trim()
        if (textPattern.isNotEmpty() && !fieldMatches(textPattern, text)) return false
        return true
    }

    /** 单字段匹配：regex=true 按正则（非法正则不匹配），否则普通包含。 */
    private fun fieldMatches(pattern: String, value: String): Boolean =
        if (!regex) value.contains(pattern)
        else try {
            Regex(pattern).containsMatchIn(value)
        } catch (_: Exception) {
            false
        }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** 解析 configJson；空串/非法 JSON 返回 null。 */
        fun parse(configJson: String): NotifyConfig? = try {
            json.decodeFromString(serializer(), configJson)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * 通知过滤规则仓库（Step 11）：从 Room triggers 表读取 type=NOTIFICATION 且 enabled 的
 * 触发器，对到达通知的包名/标题/正文做匹配，返回命中的触发器。
 * NotifyListenerService（分发）与 TriggerViewModel（配置）共用本类的 NotifyConfig 契约。
 */
@Singleton
class NotifyFilterStore @Inject constructor(
    private val triggerDao: TriggerDao
) {
    /**
     * 返回该通知命中的 enabled NOTIFICATION 触发器（configJson 非法的记录视为不匹配）。
     * removed=true 只返回"通知消失触发"的规则，false 只返回"到达触发"的规则（C2）。
     */
    suspend fun findMatches(
        packageName: String,
        title: String,
        text: String,
        removed: Boolean = false
    ): List<TriggerEntity> =
        triggerDao.getEnabled().filter {
            it.type == TriggerManager.TYPE_NOTIFICATION &&
                (NotifyConfig.parse(it.configJson)?.takeIf { cfg -> cfg.removed == removed }
                    ?.matches(packageName, title, text) ?: false)
        }
}
