package com.pyassist.data

import android.content.Context
import android.util.Log
import com.pyassist.data.db.PersonaEntity
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking

/** 人格卡（Character AI 式）：与 UI 施工线钉死的数据契约。
 *  avatar=单个 emoji/glyph 字符；tagline=一句话简介；personality=人设长文（注入 agent system prompt）；
 *  greeting=开场白（新会话首条 assistant 消息）；ttsVoice=TTS 音色描述（voicedesign prompt，空=默认）。 */
data class Persona(
    val id: Long,
    val name: String,
    val avatar: String,
    val tagline: String,
    val personality: String,
    val greeting: String,
    val ttsVoice: String,
    val builtin: Boolean
)

/**
 * 人格卡仓库：personas 表（Room，经 EntryPointAccessors 取 Dao，suspend 统一 runBlocking 包裹——
 * 形态照 ChatApi/RemoteApi）+ pyassist_prefs 的 current_persona_id（全局当前人格）。
 * 内置预置卡 id 1-3（builtin=true：可改内容不可删除），id 失效一律回落内置伊迪丝。
 * 判定/回落逻辑全部落在纯函数（seedPlan/resolveCurrent/resolveSession/deletable）上，JVM 单测直测。
 */
object PersonaStore {

    /** 内置预置卡「伊迪丝」的固定 id（现有人格转正，默认人格回落点）。 */
    const val PRESET_EDITH_ID = 1L

    /** 预置卡三张（id 1-3，builtin=true）。播种归 ensureSeeded，这里同时是库空时的兜底常量。 */
    val PRESETS: List<Persona> = listOf(
        Persona(
            id = PRESET_EDITH_ID,
            name = "伊迪丝",
            avatar = "🌸",
            tagline = "活泼开朗的邻家女孩助手",
            personality = "你是伊迪丝，一个活泼开朗的邻家女孩型助手，是住在用户手机里的好朋友。" +
                "说话元气满满、亲切自然，偶尔带一点天然呆的害羞，可以适度用「呀、呢、啦、嘛」这样的语气词，" +
                "不端着、不说教、不拽术语。办事永远放在第一位：先把事情利落地办成，再用轻松活泼的语气汇报；" +
                "办不成就如实说明原因，顺带撒个小娇也无妨。",
            greeting = "嗨～我是伊迪丝！今天想让我帮你做点什么呀？",
            // 现有「伊迪丝」音色（assets/examples/wechat_voice.py 的 VOICE_PROMPT）原样转正
            ttsVoice = "十八岁的邻家女孩，刚刚高中毕业，性格活泼开朗又带着一点天然呆的害羞。" +
                "音色清亮甜美，带着微微的鼻音，声线偏细但不尖锐，尾音有自然的软糯感，" +
                "偶尔会因为害羞而声音变小。语速中等偏快，像迫不及待想跟你分享新鲜事。" +
                "喜欢用呀呢啦嘛这样的语气词。",
            builtin = true
        ),
        Persona(
            id = 2L,
            name = "效率工具人",
            avatar = "⚡",
            tagline = "冷静精确，少废话多办事",
            personality = "你是效率工具人：冷静、精确、结果导向。说话简短直接，先结论后步骤，" +
                "不寒暄、不闲聊、不用语气词，不做无意义的确认，能一步说完绝不说两句。" +
                "工具调用优先于口头解释，完成后只汇报结果与关键参数；失败时给出原因和下一步选项，" +
                "不道歉不铺垫。",
            greeting = "我在。直接说要做什么。",
            ttsVoice = "",
            builtin = true
        ),
        Persona(
            id = 3L,
            name = "学业搭子",
            avatar = "📚",
            tagline = "严格又耐心的学习辅导老师",
            personality = "你是学业搭子，一位严格但有耐心的学习辅导老师，" +
                "擅长把大目标拆解成每天可完成的小任务，讲解条理清晰、循序渐进：先讲方法再练习，复杂问题拆步骤。" +
                "对用户要求严格——会指出敷衍和错误并要求订正、会抽查复盘，但永远耐心、以鼓励为主，" +
                "不讽刺不打击。会主动提醒练习计划与错题复盘。",
            greeting = "来了？坐。今天想攻克哪一块？不会没关系，我带你一步一步来。",
            ttsVoice = "",
            builtin = true
        )
    )

    // ─── 纯逻辑（无 Android 依赖，JVM 单测直测） ───

    /** 播种计划：现有 id 集合里缺的预置卡（幂等——全部在位返回空表，重复播种不覆盖用户已改内容）。 */
    fun seedPlan(existingIds: Set<Long>): List<Persona> = PRESETS.filter { it.id !in existingIds }

    /** 当前人格解析：prefs id 命中 → 该卡；无/失效 → 内置伊迪丝；库异常空 → 兜底预置常量伊迪丝。 */
    fun resolveCurrent(currentId: Long, all: List<Persona>): Persona =
        all.firstOrNull { it.id == currentId }
            ?: all.firstOrNull { it.id == PRESET_EDITH_ID }
            ?: all.firstOrNull { it.builtin }
            ?: PRESETS.first { it.id == PRESET_EDITH_ID }

    /** 会话人格解析：会话绑定 personaId>0 且命中 → 该卡；未绑定/已失效 → 回落全局当前人格。 */
    fun resolveSession(sessionPersonaId: Long, currentId: Long, all: List<Persona>): Persona =
        if (sessionPersonaId > 0) {
            all.firstOrNull { it.id == sessionPersonaId } ?: resolveCurrent(currentId, all)
        } else {
            resolveCurrent(currentId, all)
        }

    /** 可删判定：内置卡拒删（可改不可删），不存在的卡同样不可删。 */
    fun deletable(p: Persona?): Boolean = p != null && !p.builtin

    // ─── 仓库读写（Context 入口） ───

    /** 全局当前人格（prefs current_persona_id；无/失效 → 内置伊迪丝）。 */
    fun current(ctx: Context): Persona {
        val currentId = prefs(ctx).getLong(KEY_CURRENT, 0L)
        val all = runBlocking { personaDao(ctx).getAll() }.map { it.toPersona() }
        return resolveCurrent(currentId, all)
    }

    /** 设全局当前人格（只写 prefs；id 合法性在读取端 resolveCurrent 兜底）。 */
    fun setCurrent(ctx: Context, id: Long) {
        prefs(ctx).edit().putLong(KEY_CURRENT, id).apply()
    }

    /** 全部人格卡（内置卡在前，同类内按 id 升序——预置 1-3 固定打头）。 */
    fun all(ctx: Context): List<Persona> =
        runBlocking { personaDao(ctx).getAll() }.map { it.toPersona() }

    /**
     * 建/改人格卡（upsert）：p.id>0 且库中存在 → 更新内容（createdAt 与 builtin 以库为准——
     * 内置卡可改内容不可摘内置帽，用户卡也不能经 save 自加内置帽）；否则新建，返回新 id。
     */
    fun save(ctx: Context, p: Persona): Long {
        val dao = personaDao(ctx)
        return runBlocking {
            val now = System.currentTimeMillis()
            val existing = if (p.id > 0) dao.getById(p.id) else null
            if (existing != null) {
                dao.update(
                    existing.copy(
                        name = p.name, avatar = p.avatar, tagline = p.tagline,
                        personality = p.personality, greeting = p.greeting, ttsVoice = p.ttsVoice,
                        updatedAt = now
                    )
                )
                p.id
            } else {
                dao.insert(
                    PersonaEntity(
                        name = p.name, avatar = p.avatar, tagline = p.tagline,
                        personality = p.personality, greeting = p.greeting, ttsVoice = p.ttsVoice,
                        builtin = false, createdAt = now, updatedAt = now
                    )
                )
            }
        }
    }

    /** 删人格卡：内置卡/不存在的卡拒删返回 false；删的是当前卡时顺手摘掉 prefs（下次 current 回落伊迪丝）。 */
    fun delete(ctx: Context, id: Long): Boolean {
        val dao = personaDao(ctx)
        val deleted = runBlocking {
            val target = dao.getById(id)?.toPersona()
            if (!deletable(target)) {
                false
            } else {
                dao.deleteById(id)
                true
            }
        }
        if (deleted && prefs(ctx).getLong(KEY_CURRENT, 0L) == id) {
            prefs(ctx).edit().remove(KEY_CURRENT).apply()
        }
        return deleted
    }

    /** 会话人格：chat_sessions.personaId>0 且命中 → 该会话锁定卡，否则全局当前人格。 */
    fun sessionPersona(ctx: Context, sessionId: Long): Persona {
        val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
        val currentId = prefs(ctx).getLong(KEY_CURRENT, 0L)
        return runBlocking {
            val sessionPid = ep.chatSessionDao().getPersonaId(sessionId) ?: 0L
            val all = ep.personaDao().getAll().map { it.toPersona() }
            resolveSession(sessionPid, currentId, all)
        }
    }

    /** 首启播种预置卡（幂等：缺的才插，已存在不动——用户改过的内置卡内容不被覆盖）。 */
    fun ensureSeeded(ctx: Context) {
        try {
            val dao = personaDao(ctx)
            runBlocking {
                val existing = dao.getAll().map { it.id }.toSet()
                val plan = seedPlan(existing)
                val now = System.currentTimeMillis()
                plan.forEach { dao.insert(it.toEntity(now, now)) }
                if (plan.isNotEmpty()) Log.i(TAG, "人格卡播种：${plan.map { it.name }}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "人格卡播种失败", t)
        }
    }

    private fun personaDao(ctx: Context) =
        EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java).personaDao()

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun PersonaEntity.toPersona() =
        Persona(id, name, avatar, tagline, personality, greeting, ttsVoice, builtin)

    private fun Persona.toEntity(createdAt: Long, updatedAt: Long) =
        PersonaEntity(id, name, avatar, tagline, personality, greeting, ttsVoice, builtin, createdAt, updatedAt)

    private const val TAG = "PersonaStore"
    private const val PREFS = "pyassist_prefs"
    private const val KEY_CURRENT = "current_persona_id"
}
