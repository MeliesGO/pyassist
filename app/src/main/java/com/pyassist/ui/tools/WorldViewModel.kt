package com.pyassist.ui.tools

import android.content.Context
import android.content.pm.PackageManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.WorldModel
import com.pyassist.data.WorldModel.Entity
import com.pyassist.data.WorldModel.Graph
import com.pyassist.data.WorldModel.Mention
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * 世界模型页 ViewModel（空间·足迹）：直读 world.db entities/entity_state/entity_mentions 三表
 * （主进程只读连接，NotifyCenter 同模式），聚合概览/目录/活跃趋势/社交共现图；应用包名→应用名
 * 经 PackageManager 映射；实体重命名走单独短写连接（镜像 pyext/world.py rename 的 name+aliases
 * 语义；backfill 从不碰 name/aliases，无写冲突）。schema 真相源 = pyext/world.py。
 */
@HiltViewModel
class WorldViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context
) : ViewModel() {

    /** 实体详情（实体 + 最近提及时间线）。 */
    data class Detail(val entity: Entity, val mentions: List<Mention>)

    private val dbFile get() = File(ctx.filesDir, "world.db")

    private val _entities = MutableStateFlow<List<Entity>>(emptyList())
    val entities: StateFlow<List<Entity>> = _entities

    private val _counts = MutableStateFlow<List<Pair<String, Int>>>(emptyList())
    val counts: StateFlow<List<Pair<String, Int>>> = _counts

    private val _tops = MutableStateFlow<List<Pair<String, List<Entity>>>>(emptyList())
    val tops: StateFlow<List<Pair<String, List<Entity>>>> = _tops

    private val _trend = MutableStateFlow<List<Pair<Long, Int>>>(emptyList())
    val trend: StateFlow<List<Pair<Long, Int>>> = _trend

    private val _graph = MutableStateFlow(Graph(emptyList(), emptyList()))
    val graph: StateFlow<Graph> = _graph

    private val _detail = MutableStateFlow<Detail?>(null)
    val detail: StateFlow<Detail?> = _detail

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded

    val query = MutableStateFlow("")

    /** 应用包名→可读应用名缓存（查不到回落包名）。 */
    private val appLabels = HashMap<String, String>()

    /** 实体展示名：app 类型映射应用名，其余原样（place 裸坐标由用户在详情重命名锚定）。 */
    fun display(e: Entity): String =
        if (e.type == WorldModel.TYPE_APP) appLabels[e.name] ?: e.name else e.name

    init {
        reload()
    }

    /** 只读聚合一屏数据（实体+状态+近30天提及→概览/趋势/共现图；读取失败按空降级）。 */
    fun reload() {
        viewModelScope.launch(Dispatchers.IO) {
            val entities = mutableListOf<Entity>()
            val mentions = mutableListOf<Mention>()
            runCatching {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                val stateByEntity = HashMap<String, MutableMap<String, String>>()
                db.rawQuery("SELECT entity_id, key, value FROM entity_state", null).use { c ->
                    while (c.moveToNext()) {
                        stateByEntity.getOrPut(c.getString(0)) { HashMap() }[c.getString(1)] = c.getString(2)
                    }
                }
                db.rawQuery(
                    "SELECT entity_id, type, name, aliases, first_seen, last_seen FROM entities", null
                ).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0)
                        entities += Entity(
                            id = id, type = c.getString(1), name = c.getString(2),
                            aliases = WorldModel.parseAliases(c.getString(3)),
                            firstSeen = c.getLong(4), lastSeen = c.getLong(5),
                            state = stateByEntity[id] ?: emptyMap()
                        )
                    }
                }
                val since = System.currentTimeMillis() - TREND_DAYS * 86_400_000L
                db.rawQuery(
                    "SELECT entity_id, space, ts, brief FROM entity_mentions WHERE ts>=? ORDER BY ts DESC LIMIT 20000",
                    arrayOf(since.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        mentions += Mention(c.getString(0), c.getString(1), c.getLong(2), c.getString(3))
                    }
                }
                db.close()
            }
            // 应用名映射（仅 app 类型 distinct 包名，查不到回落包名）
            val pm = ctx.packageManager
            entities.filter { it.type == WorldModel.TYPE_APP }.map { it.name }.distinct().forEach { pkg ->
                if (!appLabels.containsKey(pkg)) {
                    appLabels[pkg] = runCatching {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault(pkg)
                }
            }
            val byId = entities.associateBy { it.id }
            val (counts, tops) = WorldModel.overview(entities, TOP_N)
            _entities.value = entities
            _counts.value = counts
            _tops.value = tops
            _trend.value = WorldModel.activityTrend(mentions, TREND_DAYS, System.currentTimeMillis())
            _graph.value = WorldModel.layoutGraph(
                WorldModel.coMentionEdges(mentions, byId), byId, GRAPH_MAX_NODES
            )
            _loaded.value = true
            _detail.value?.let { d -> openDetail(d.entity.id) }
        }
    }

    /** 打开实体详情：按 entity_id 索引读最近提及（独立只读连接）。 */
    fun openDetail(entityId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val entity = _entities.value.firstOrNull { it.id == entityId } ?: return@launch
            val ms = mutableListOf<Mention>()
            runCatching {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                db.rawQuery(
                    "SELECT space, ts, brief FROM entity_mentions WHERE entity_id=? ORDER BY ts DESC LIMIT 300",
                    arrayOf(entityId)
                ).use { c ->
                    while (c.moveToNext()) {
                        ms += Mention(entityId, c.getString(0), c.getLong(1), c.getString(2))
                    }
                }
                db.close()
            }
            _detail.value = Detail(entity, ms)
        }
    }

    fun closeDetail() {
        _detail.value = null
    }

    /**
     * 重命名实体（人工锚定）：name 换新、旧名进 aliases（身份 entity_id 不变，mentions/状态全保留）。
     * 镜像 pyext/world.py rename 语义；单独短写连接（⚠️文档外决策：Kotlin 直写 name/aliases，
     * backfill 只 upsert last_seen/state/mentions 不碰这两列，故无写冲突）。空名/同名忽略。
     */
    fun rename(entityId: String, newName: String, onDone: (Boolean, String) -> Unit) {
        val name = newName.trim()
        if (name.isEmpty()) {
            onDone(false, "名称为空")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
                )
                var old = ""
                var aliasesJson = "[]"
                db.rawQuery(
                    "SELECT name, aliases FROM entities WHERE entity_id=?", arrayOf(entityId)
                ).use { c -> if (c.moveToNext()) { old = c.getString(0); aliasesJson = c.getString(1) } }
                if (old.isEmpty()) {
                    db.close()
                    error("实体不存在")
                }
                if (name == old) {
                    db.close()
                    return@runCatching true
                }
                val aliases = WorldModel.parseAliases(aliasesJson).toMutableList()
                aliases.remove(name); aliases.remove(old)
                if (old.isNotBlank()) aliases.add(0, old)
                val arr = org.json.JSONArray()
                aliases.forEach { arr.put(it) }
                db.execSQL(
                    "UPDATE entities SET name=?, aliases=? WHERE entity_id=?",
                    arrayOf(name, arr.toString(), entityId)
                )
                db.close()
                true
            }
            val ok = result.getOrElse { false }
            if (ok) reload()
            launch(Dispatchers.Main) {
                onDone(ok, result.exceptionOrNull()?.message ?: if (ok) "" else "重命名失败")
            }
        }
    }

    companion object {
        const val TREND_DAYS = 30
        const val TOP_N = 5
        const val GRAPH_MAX_NODES = 28
    }
}