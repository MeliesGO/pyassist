package com.pyassist.trigger.condition

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 法定节假日表（B3 workday 条件）：中国法定假日 + 调休补班日期集合，供工作日条件判定。
 * 数据源：assets 内置 holiday_cn.json（2025/2026 官方安排）；filesDir/holiday_cn.json 存在时优先
 * （脚本/用户可放置次年官方数据，无需发版），解析失败回落 assets。读结果进程内缓存
 * （assets 只读一次；filesDir 按 lastModified 失效）。
 */
object HolidayTable {

    private const val TAG = "HolidayTable"
    private const val ASSET_FILE = "holiday_cn.json"

    @Volatile
    private var assetsLoaded = false

    @Volatile
    private var overrideMtime = -1L

    @Volatile
    private var cachedHolidays = emptySet<String>()

    @Volatile
    private var cachedWorkdays = emptySet<String>()

    /**
     * 纯判定（JVM 可测）：补班表优先 → 假日表 → 周末规则。
     * @param dateIso "yyyy-MM-dd"
     * @param dowIso ISO 星期（1=周一 .. 7=周日）
     */
    fun isWorkday(dateIso: String, dowIso: Int, holidays: Set<String>, workdays: Set<String>): Boolean =
        when {
            dateIso in workdays -> true
            dateIso in holidays -> false
            else -> dowIso in 1..5
        }

    /** 加载生效表（filesDir 优先）。返回 (holidays, workdays)；两者皆空 = 表不可用，调用方按周末规则兜底。 */
    fun load(context: Context): Pair<Set<String>, Set<String>> {
        val override = File(context.filesDir, ASSET_FILE)
        if (override.isFile) {
            val mtime = override.lastModified()
            if (mtime == overrideMtime) return cachedHolidays to cachedWorkdays
            try {
                val (h, w) = parse(override.readText())
                cachedHolidays = h
                cachedWorkdays = w
                overrideMtime = mtime
                return h to w
            } catch (t: Throwable) {
                Log.w(TAG, "filesDir 节假日表解析失败，回落 assets", t)
            }
        }
        if (!assetsLoaded) {
            try {
                val text = context.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
                val (h, w) = parse(text)
                cachedHolidays = h
                cachedWorkdays = w
            } catch (t: Throwable) {
                Log.w(TAG, "内置节假日表不可用", t)
            }
            assetsLoaded = true
        }
        return cachedHolidays to cachedWorkdays
    }

    /** {"holidays":["yyyy-MM-dd",...],"workdays":[...]} → 两个日期集合（非法 JSON 抛出由调用方兜底）。 */
    fun parse(text: String): Pair<Set<String>, Set<String>> {
        val data = json.decodeFromString<HolidayData>(text)
        return data.holidays.toSet() to data.workdays.toSet()
    }

    /** holiday_cn.json 结构（kotlinx-serialization：host 单测可跑，org.json 是 Android stub）。 */
    @kotlinx.serialization.Serializable
    private data class HolidayData(
        val holidays: List<String> = emptyList(),
        val workdays: List<String> = emptyList()
    )

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
}
