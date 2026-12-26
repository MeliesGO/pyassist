package com.pyassist.engine.ipc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/** 单条 payload 字段契约（类型名与 contracts/ipc_execution.v1.json 对齐）。 */
data class IpcPayloadField(val name: String, val type: String, val required: Boolean)

/** 单类执行域消息的 payload schema。 */
data class IpcMessageSchema(val type: String, val fields: List<IpcPayloadField>)

/** 执行域 IPC 契约常量（与 contracts/ipc_execution.v1.json 双端同规）。 */
object IpcContract {
    const val PROTOCOL = "pyassist-ipc"
    const val VERSION = 1
    const val DOMAIN = "execution"

    const val TYPE_START = "execution.start"
    const val TYPE_CANCEL = "execution.cancel"
    const val TYPE_OUTPUT = "execution.output"
    const val TYPE_STATUS = "execution.status"

    val ENVELOPE_FIELDS: List<String> = listOf("v", "id", "correlationId", "type", "ts", "payload")
    val TYPES: List<String> = listOf(TYPE_START, TYPE_CANCEL, TYPE_OUTPUT, TYPE_STATUS)
    val OUTPUT_STREAMS: List<String> = listOf("stdout", "stderr", "system")
    val STATUS_VALUES: List<String> = listOf("RUNNING", "SUCCESS", "FAILED", "CANCELED", "TIMEOUT", "KILLED")

    val SCHEMAS: Map<String, IpcMessageSchema> = linkedMapOf(
        TYPE_START to IpcMessageSchema(
            TYPE_START,
            listOf(
                IpcPayloadField("logId", "int", true),
                IpcPayloadField("scriptId", "int", true),
                IpcPayloadField("scriptPath", "string", true),
                IpcPayloadField("scriptName", "string", true),
                IpcPayloadField("extrasJson", "string", true),
                IpcPayloadField("timeoutMs", "int", false)
            )
        ),
        TYPE_CANCEL to IpcMessageSchema(
            TYPE_CANCEL,
            listOf(
                IpcPayloadField("logId", "int", true),
                IpcPayloadField("reason", "string", false)
            )
        ),
        TYPE_OUTPUT to IpcMessageSchema(
            TYPE_OUTPUT,
            listOf(
                IpcPayloadField("logId", "int", true),
                IpcPayloadField("stream", "string", true),
                IpcPayloadField("text", "string", true),
                IpcPayloadField("seq", "int", false)
            )
        ),
        TYPE_STATUS to IpcMessageSchema(
            TYPE_STATUS,
            listOf(
                IpcPayloadField("logId", "int", true),
                IpcPayloadField("status", "string", true),
                IpcPayloadField("ok", "bool", false),
                IpcPayloadField("error", "string", false),
                IpcPayloadField("finishedAt", "int", false)
            )
        )
    )
}

/**
 * 执行域 IPC 信封（带 correlationId 的最小契约脚手架；Phase 1 才接入 ExecutionBus/PythonService）。
 * 协议版本固定 v=1；id 是单条消息标识，correlationId 是执行链路标识（同一 logId 的 start/cancel/output/status 共用）。
 */
data class IpcEnvelope(
    val id: String,
    val correlationId: String,
    val type: String,
    val ts: Long,
    val payload: JsonObject,
    val v: Int = IpcContract.VERSION
) {
    /** 序列化为紧凑 JSON（字段顺序固定：v/id/correlationId/type/ts/payload）。 */
    fun toJson(): String = buildJsonObject {
        put("v", v)
        put("id", id)
        put("correlationId", correlationId)
        put("type", type)
        put("ts", ts)
        put("payload", payload)
    }.toString()

    companion object {
        /** 构造并校验一条新信封（默认自动生成 UUID 消息 id 与当前毫秒时间戳）。 */
        fun create(
            correlationId: String,
            type: String,
            payload: JsonObject,
            id: String = UUID.randomUUID().toString(),
            ts: Long = System.currentTimeMillis()
        ): IpcEnvelope {
            val env = IpcEnvelope(id = id, correlationId = correlationId, type = type, ts = ts, payload = payload)
            validate(env)
            return env
        }

        /** 解析 JSON 文本并校验信封与 payload 字段。 */
        fun parse(text: String): IpcEnvelope {
            val root = try {
                Json.parseToJsonElement(text)
            } catch (e: Exception) {
                throw IllegalArgumentException("IPC 信封不是合法 JSON：${e.message}", e)
            }
            val obj = root as? JsonObject
                ?: throw IllegalArgumentException("IPC 信封必须是 JSON 对象")
            val v = intField(obj, "v")
            val id = stringField(obj, "id")
            val correlationId = stringField(obj, "correlationId")
            val type = stringField(obj, "type")
            val ts = longField(obj, "ts")
            val payload = obj["payload"] as? JsonObject
                ?: throw IllegalArgumentException("payload 必须是 JSON 对象")
            val env = IpcEnvelope(id = id, correlationId = correlationId, type = type, ts = ts, payload = payload, v = v)
            validate(env)
            return env
        }

        /** 校验信封版本/关联标识/消息类型/payload 必填与类型（含 stream/status 取值域）。 */
        fun validate(env: IpcEnvelope) {
            require(env.v == IpcContract.VERSION) { "不支持的 IPC 版本：${env.v}" }
            require(env.id.isNotBlank()) { "id 不能为空" }
            require(env.correlationId.isNotBlank()) { "correlationId 不能为空" }
            require(env.ts >= 0) { "ts 必须为非负整数" }
            val schema = IpcContract.SCHEMAS[env.type]
                ?: throw IllegalArgumentException("未知 IPC 消息类型：${env.type}")
            for (field in schema.fields) {
                val value = env.payload[field.name]
                if (value == null) {
                    if (field.required) throw IllegalArgumentException("payload 缺少必填字段：${field.name}")
                    continue
                }
                if (!matchesType(value, field.type)) {
                    throw IllegalArgumentException("payload.${field.name} 类型应为 ${field.type}")
                }
            }
            when (env.type) {
                IpcContract.TYPE_OUTPUT -> {
                    val stream = (env.payload["stream"] as? JsonPrimitive)?.content.orEmpty()
                    require(stream in IpcContract.OUTPUT_STREAMS) { "未知输出流：$stream" }
                }
                IpcContract.TYPE_STATUS -> {
                    val status = (env.payload["status"] as? JsonPrimitive)?.content.orEmpty()
                    require(status in IpcContract.STATUS_VALUES) { "未知执行状态：$status" }
                }
            }
        }

        private fun matchesType(value: JsonElement, type: String): Boolean {
            if (value !is JsonPrimitive) return false
            return when (type) {
                "int" -> !value.isString && value.longOrNull != null
                "string" -> value.isString
                "bool" -> !value.isString && value.booleanOrNull != null
                else -> false
            }
        }

        private fun intField(obj: JsonObject, name: String): Int {
            val p = obj[name] as? JsonPrimitive
                ?: throw IllegalArgumentException("$name 必须为整数")
            val n = if (p.isString) null else p.intOrNull
            return n ?: throw IllegalArgumentException("$name 必须为整数")
        }

        private fun longField(obj: JsonObject, name: String): Long {
            val p = obj[name] as? JsonPrimitive
                ?: throw IllegalArgumentException("$name 必须为整数")
            val n = if (p.isString) null else p.longOrNull
            return n ?: throw IllegalArgumentException("$name 必须为整数")
        }

        private fun stringField(obj: JsonObject, name: String): String {
            val p = obj[name] as? JsonPrimitive
                ?: throw IllegalArgumentException("$name 必须为字符串")
            if (!p.isString) throw IllegalArgumentException("$name 必须为字符串")
            return p.content
        }
    }
}
