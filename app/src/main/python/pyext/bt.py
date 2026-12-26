# pyext/bt.py —— 蓝牙：开关状态 / 已配对 / 已连接 / BLE 扫描 / GATT 服务发现 / 特征读写 / 通知订阅
# 依赖 Kotlin 侧 BtApi（bridge.bt，调用方向：Python → Kotlin）；
# 无权限时底层返回 "no_permission" 或 {"ok":false,...}，本模块统一降级为 []/{}/None，不抛异常
import json

from pyassist import _bridge


def _bt():
    return _bridge.get_bridge().bt


def is_enabled():
    """蓝牙是否已开启"""
    return bool(_bt().isEnabled())


def _load_array(raw):
    """解析底层 JSON 数组字符串；非数组（如 "no_permission"）或解析失败返回 []"""
    if not raw:
        return []
    try:
        data = json.loads(raw)
    except ValueError:
        return []
    return data if isinstance(data, list) else []


def _load_result(raw):
    """解析底层 {"ok":..., ...} 结果对象；解析失败按失败处理"""
    try:
        data = json.loads(raw)
    except (ValueError, TypeError):
        return None
    if not isinstance(data, dict) or not data.get("ok"):
        return None
    return data


def paired():
    """已配对设备 [{"name","mac","type"}]（type: CLASSIC/BLE/DUAL/UNKNOWN）；无权限返回 []"""
    return _load_array(_bt().pairedJson())


def connected():
    """当前已连接设备 [{"name","mac","profile","battery"}]（battery 暂固定 -1）；无权限/无连接返回 []"""
    return _load_array(_bt().connectedJson())


def scan(timeout=5):
    """BLE 扫描 timeout 秒，返回去重设备 [{"name","mac","rssi"}]（name 可为 None）；无权限返回 []"""
    return _load_array(_bt().scanJson(int(timeout * 1000)))


def services(mac, timeout=10):
    """GATT 服务发现，返回 {service_uuid: [char_uuid, ...]}；连接失败/超时返回 {}"""
    data = _load_result(_bt().gattServicesJson(mac, int(timeout * 1000)))
    if data is None:
        return {}
    return data.get("services") or {}


def read(mac, service, char, timeout=10):
    """读取特征值，返回 bytes；连接失败/超时/读失败返回 None"""
    data = _load_result(_bt().gattRead(mac, service, char, int(timeout * 1000)))
    return _hex_to_bytes(data)


def read_text(mac, service, char, timeout=10, encoding="utf-8"):
    """读取特征值并按 encoding 解码为 str；失败返回 None"""
    payload = read(mac, service, char, timeout)
    if payload is None:
        return None
    try:
        return payload.decode(encoding)
    except ValueError:
        return None


def wait_notify(mac, service, char, timeout=15):
    """订阅通知（写 CCC 0x2902）并等待首条数据，传感器数据典型用法；返回 bytes，超时/失败返回 None"""
    data = _load_result(_bt().gattNotify(mac, service, char, int(timeout * 1000)))
    return _hex_to_bytes(data)


def write(mac, service, char, data, with_response=True, timeout=10):
    """写特征值（给 BLE 设备发消息），data 为 bytes/bytearray；with_response=False 走免回应写（更快，无回执）。
    成功返回 True，连接失败/超时/写失败返回 False"""
    payload = bytes(data)
    raw = _bt().gattWrite(mac, service, char, payload.hex(), bool(with_response), int(timeout * 1000))
    return _load_result(raw) is not None


def write_text(mac, service, char, text, with_response=True, timeout=10, encoding="utf-8"):
    """按 encoding 编码文本后写特征值（BLE 串口/UART 类设备典型用法）；成功返回 True"""
    return write(mac, service, char, text.encode(encoding), with_response, timeout)


def write_chunked(mac, service, char, text, chunk=60, timeout=10, encoding="utf-8"):
    """长文本自动分包写入（UTF-8 不断字）：超 chunk 字节的文本拆成 '#i/n|片段' 帧依次写入，
    接收方按同协议收齐重组（PyAssist 的 CoreS3 固件已内置重组逻辑）。全部帧写成功返回 True。
    短文本（≤chunk）不走帧协议，直接写。"""
    data = text.encode(encoding) if isinstance(text, str) else bytes(text)
    if len(data) <= chunk:
        return write(mac, service, char, data, True, timeout)
    # 按字节切分但不断 UTF-8 字符（回退到非续字节边界）
    parts = []
    i = 0
    while i < len(data):
        j = min(i + chunk, len(data))
        while j < len(data) and (data[j] & 0xC0) == 0x80:
            j -= 1
        parts.append(data[i:j])
        i = j
    n = len(parts)
    if n > 20:  # 帧协议序号上限（接收方缓存有限）
        return False
    for idx, part in enumerate(parts):
        frame = ("#%d/%d|" % (idx, n)).encode("ascii") + part
        if not write(mac, service, char, frame, True, timeout):
            return False
    return True


def _hex_to_bytes(data):
    """{"ok":true,"hex":"..."} 的 hex 字段转 bytes；缺字段/非法 hex 返回 None"""
    if data is None:
        return None
    hexstr = data.get("hex")
    if hexstr is None:
        return None
    try:
        return bytes.fromhex(hexstr)
    except ValueError:
        return None
