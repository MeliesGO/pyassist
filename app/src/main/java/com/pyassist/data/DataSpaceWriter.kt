package com.pyassist.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

/**
 * DataSpace 观察写入器（A+B Phase 2 观察聚合器）：把主进程/:py 进程的观察信号（运行终态、
 * 通知、触发器命中）追加进 files/dataspace.db，供面板数据源与 AI 的 query_data/data_stats
 * 工具消费。与 Python 端 pyext/dspace.py 共享同一 SQLite 文件与 schema
 * （entries(space, ts, data JSON)，default journal 模式，禁用 WAL——只读/多进程 + WAL 的
 * -shm 创建在部分场景会失败）。
 *
 * 定位：观察永远尽力而为——写失败只记日志，绝不反噬触发/执行主链路；调用方在任何
 * Dispatchers.IO 上下文直接调（内部无线程切换，量级为每天数百行）。
 */
object DataSpaceWriter {

    private const val TAG = "DataSpaceWriter"
    private const val DB_FILE = "dataspace.db"

    /** 追加一行（context 入口）。data 用 org.json 序列化为字符串。 */
    fun append(
        context: Context,
        space: String,
        data: org.json.JSONObject,
        ts: Long = System.currentTimeMillis()
    ): Boolean = append(File(context.filesDir, DB_FILE), space, data.toString(), ts)

    /** 追加一行（File 入口，schema 与 pyext/dspace.py 完全一致；Kotlin 侧只写不查）。 */
    fun append(dbFile: File, space: String, dataJson: String, ts: Long = System.currentTimeMillis()): Boolean {
        if (space.isBlank()) return false
        try {
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile.path, null)
            try {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS entries (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "space TEXT NOT NULL, " +
                        "ts INTEGER NOT NULL, " +
                        "data TEXT NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_space_ts ON entries(space, ts)")
                val cv = android.content.ContentValues().apply {
                    put("space", space.trim())
                    put("ts", ts)
                    put("data", dataJson)
                }
                db.insertWithOnConflict("entries", null, cv, SQLiteDatabase.CONFLICT_FAIL)
                return true
            } finally {
                db.close()
            }
        } catch (t: Throwable) {
            // 进程锁竞争/磁盘异常：观察信号可丢
            Log.w(TAG, "DataSpace 观察写入失败 space=$space: ${t.message}")
            return false
        }
    }
}
