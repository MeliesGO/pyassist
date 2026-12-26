"""执行域 IPC 信封最小契约脚手架（与 contracts/ipc_execution.v1.json 双端同规）。

Phase 0 仅落地 schema / 编解码 / 校验，不接现有 ExecutionBus 消息通道；
Phase 1 任务级隔离/取消上线时，主进程与 :py 进程的 execution.* 消息统一走本模块。
"""
import json
import time
import uuid

PROTOCOL = "pyassist-ipc"
VERSION = 1
DOMAIN = "execution"

TYPE_START = "execution.start"
TYPE_CANCEL = "execution.cancel"
TYPE_OUTPUT = "execution.output"
TYPE_STATUS = "execution.status"

ENVELOPE_FIELDS = ["v", "id", "correlationId", "type", "ts", "payload"]
TYPES = [TYPE_START, TYPE_CANCEL, TYPE_OUTPUT, TYPE_STATUS]
OUTPUT_STREAMS = ["stdout", "stderr", "system"]
STATUS_VALUES = ["RUNNING", "SUCCESS", "FAILED", "CANCELED", "TIMEOUT", "KILLED"]

# type -> (required_fields, optional_fields)，字段值为线类型名（与契约 JSON 的 "int"/"string"/"bool" 对齐）
SCHEMAS = {
    TYPE_START: (
        {
            "logId": "int",
            "scriptId": "int",
            "scriptPath": "string",
            "scriptName": "string",
            "extrasJson": "string",
        },
        {"timeoutMs": "int"},
    ),
    TYPE_CANCEL: (
        {"logId": "int"},
        {"reason": "string"},
    ),
    TYPE_OUTPUT: (
        {"logId": "int", "stream": "string", "text": "string"},
        {"seq": "int"},
    ),
    TYPE_STATUS: (
        {"logId": "int", "status": "string"},
        {"ok": "bool", "error": "string", "finishedAt": "int"},
    ),
}


class IpcValidationError(ValueError):
    """IPC 信封字段缺失/类型不符/取值越界。"""


def _is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _matches_type(value, expected):
    if expected == "int":
        return _is_int(value)
    if expected == "string":
        return isinstance(value, str)
    if expected == "bool":
        return isinstance(value, bool)
    return False


def validate_envelope(envelope):
    """校验信封结构与 payload 字段，通过后原样返回该 dict；失败抛 IpcValidationError。"""
    if not isinstance(envelope, dict):
        raise IpcValidationError("IPC 信封必须是 JSON 对象")
    v = envelope.get("v")
    if not _is_int(v) or v != VERSION:
        raise IpcValidationError("不支持的 IPC 版本：%r" % (v,))
    for key in ("id", "correlationId", "type"):
        value = envelope.get(key)
        if not isinstance(value, str) or not value.strip():
            raise IpcValidationError("%s 不能为空" % key)
    ts = envelope.get("ts")
    if not _is_int(ts) or ts < 0:
        raise IpcValidationError("ts 必须为非负整数")
    msg_type = envelope["type"]
    schema = SCHEMAS.get(msg_type)
    if schema is None:
        raise IpcValidationError("未知 IPC 消息类型：%s" % msg_type)
    payload = envelope.get("payload")
    if not isinstance(payload, dict):
        raise IpcValidationError("payload 必须是 JSON 对象")
    required, optional = schema
    for key, expected in required.items():
        if key not in payload:
            raise IpcValidationError("payload 缺少必填字段：%s" % key)
        if not _matches_type(payload[key], expected):
            raise IpcValidationError("payload.%s 类型应为 %s" % (key, expected))
    for key, expected in optional.items():
        if key in payload and not _matches_type(payload[key], expected):
            raise IpcValidationError("payload.%s 类型应为 %s" % (key, expected))
    if msg_type == TYPE_OUTPUT and payload["stream"] not in OUTPUT_STREAMS:
        raise IpcValidationError("未知输出流：%s" % payload["stream"])
    if msg_type == TYPE_STATUS and payload["status"] not in STATUS_VALUES:
        raise IpcValidationError("未知执行状态：%s" % payload["status"])
    return envelope


def new_envelope(correlation_id, msg_type, payload, *, msg_id=None, ts=None):
    """构造并校验一条新信封（默认自动生成 UUID 消息 id 与当前毫秒时间戳）。"""
    envelope = {
        "v": VERSION,
        "id": msg_id if msg_id is not None else str(uuid.uuid4()),
        "correlationId": correlation_id,
        "type": msg_type,
        "ts": int(time.time() * 1000) if ts is None else ts,
        "payload": payload,
    }
    return validate_envelope(envelope)


def encode_envelope(envelope):
    """校验后序列化为紧凑 JSON 字符串。"""
    validate_envelope(envelope)
    return json.dumps(envelope, ensure_ascii=False, separators=(",", ":"))


def parse_envelope(raw):
    """解析 JSON 文本/字节（或已是 dict 的信封）并校验，返回信封 dict。"""
    if isinstance(raw, (bytes, bytearray)):
        try:
            raw = raw.decode("utf-8")
        except UnicodeDecodeError as e:
            raise IpcValidationError("IPC 信封不是合法 UTF-8：%s" % e)
    if isinstance(raw, str):
        try:
            data = json.loads(raw)
        except (ValueError, TypeError) as e:
            raise IpcValidationError("IPC 信封不是合法 JSON：%s" % e)
    else:
        data = raw
    return validate_envelope(data)
