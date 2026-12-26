# pybus.py —— PyBus 脚本协作引擎（通信层）Python 包装层：Bus 发布订阅 / State 共享状态 / Pipe 管道 / RPC 互调
# 桥接对象由 Kotlin（PythonExecutor.init → PyBusBridge）经 set_bridge 注入。调用方向：Python → Kotlin
#
# 线程模型：多脚本共享同一解释器（GIL 串行执行字节码）。Chaquopy 从 Python 调 Kotlin 时持有 GIL，
# 故所有等待型操作（Pipe.read / Pipe.write 背压 / RPC.call）都实现为
# 「Kotlin 侧 ≤100ms 短等待 + Python 侧 sleep 让出 GIL」的轮询，绝不长阻塞在 Kotlin 调用里，
# 保证并发脚本、Bus 回调、RPC 派发线程都能拿到 GIL。
import json
import threading
import time

from pyext import taskctx

_bridge = None


def set_bridge(b):
    """由 Kotlin 调用一次（引擎 init 阶段）"""
    global _bridge
    _bridge = b


def _b():
    if _bridge is None:
        raise RuntimeError("pybus 未初始化：脚本必须在 PyAssist 内运行")
    return _bridge


# ---------- 供 Kotlin 回调的帮助函数（调用方向：Kotlin → Python） ----------

def invoke_callback(callback, data_json):
    """Bus 订阅派发：解包消息后调订阅回调；异常抛回 Kotlin 侧隔离"""
    callback(json.loads(data_json))


def invoke_change(callback, key, value_json):
    """State 变更派发：回调签名 callback(key, value)"""
    callback(key, json.loads(value_json))


def invoke_rpc(func, args_json, kwargs_json):
    """RPC 派发：解包参数 → 调用 → 结果打包为 JSON 信封 {"ok", "result"|"error"}"""
    try:
        args = json.loads(args_json)
        kwargs = json.loads(kwargs_json)
        return json.dumps({"ok": True, "result": func(*args, **kwargs)})
    except Exception as e:
        return json.dumps({"ok": False, "error": "{}: {}".format(type(e).__name__, e)})


# ---------- Bus：发布/订阅 ----------

_bus_lock = threading.Lock()
_bus_token_seq = [0]
_bus_subs = {}  # (topic, callback) -> token，off 时按 token 精确移除


class Bus:
    """跨脚本消息总线。emit 同步派发：订阅回调在发布方线程执行，回调内 print 记入订阅方脚本日志。"""

    @staticmethod
    def on(topic, callback):
        """订阅 topic；callback(data)，data 为 dict。同一 callback 重复订阅同 topic 只保留最新登记。"""
        with _bus_lock:
            old = _bus_subs.get((topic, callback))
            _bus_token_seq[0] += 1
            token = "sub{}".format(_bus_token_seq[0])
            _bus_subs[(topic, callback)] = token
        if old:
            # 幽灵订阅防护：重订阅先摘旧 token（Kotlin 侧 token 不摘会双倍投递且再也无法移除）
            try:
                _b().busOff(topic, old)
            except Exception:
                pass
        _b().busOn(topic, token, callback)

    @staticmethod
    def off(topic, callback=None):
        """退订：callback=None 移除该 topic 全部订阅；否则只移除该 callback。"""
        if callback is None:
            with _bus_lock:
                for k in [k for k in _bus_subs if k[0] == topic]:
                    del _bus_subs[k]
            _b().busOff(topic, None)
            return
        with _bus_lock:
            token = _bus_subs.pop((topic, callback), None)
        if token is not None:
            _b().busOff(topic, token)

    @staticmethod
    def emit(topic, data, qos=0, to=None):
        """发布消息；data 须可 JSON 序列化。qos 预留（当前 0/1 行为一致，无持久化/重投）。

        除进程内订阅回调外，还会经输出行协议通知主进程触发器系统（Step 20）：
        挂了「内部事件」触发器且 topic 匹配的脚本/工作流会被拉起执行
        （extras 带 event_topic / event_data）。payload 超大时协议行自动省略 data。

        Step 32：to=设备名或设备名列表 时，同时经 pyext.remote 把事件广播到这些
        设备（对方 PyAssist 的「内部事件」触发器同样会命中）。广播失败不影响本地分发。
        """
        _b().busEmit(topic, json.dumps(data), qos)
        # 调用方向：Python → 主进程（输出行协议，PyEventTriggerDispatcher 订阅扫描）
        line = json.dumps({"topic": topic, "data": data}, ensure_ascii=False)
        if len(line) > 4000:
            line = json.dumps({"topic": topic, "data": None, "truncated": True}, ensure_ascii=False)
        print("[PY_EVENT]" + line, flush=True)
        if to:
            from pyext import remote as _remote
            targets = [to] if isinstance(to, str) else list(to)
            for dev in targets:
                try:
                    _remote.emit(dev, topic, data)
                except Exception:
                    pass


# ---------- State：共享状态 ----------

class State:
    """跨脚本共享键值。persist=True 落 Room（重启保留）；ttl 秒，0=不过期。值须可 JSON 序列化。"""

    @staticmethod
    def get(key, default=None):
        r = _b().stateGet(key)
        return default if r is None else json.loads(r)

    @staticmethod
    def set(key, value, persist=False, ttl=0):
        _b().stateSet(key, json.dumps(value), bool(persist), float(ttl))

    @staticmethod
    def on_change(key, callback):
        """监听 key 变更：callback(key, value)，在 set 方线程同步触发。"""
        _b().stateOnChange(key, callback)


# ---------- Pipe：命名管道 ----------

_PIPE_WRITE_TIMEOUT = 5.0   # 写满背压总上限（秒）：超时返回 False
_WAIT_SLICE_MS = 100        # 单次 Kotlin 侧等待上限（毫秒），期间持有 GIL
_WAIT_YIELD = 0.02          # 轮询间隙 sleep（秒），让出 GIL


class Pipe:
    """命名 FIFO 管道（容量 100 条）。消息以 JSON 信封传输，format='json' 存任意可序列化对象，'text' 存字符串。"""

    @staticmethod
    def write(name, data, format="json"):
        """写一条消息。队列满时等待空位，总上限 5 秒；超时返回 False（不阻塞更久、不丢已入队消息）。"""
        if format == "json":
            payload = json.dumps({"f": "json", "d": data})
        elif format == "text":
            payload = json.dumps({"f": "text", "d": str(data)})
        else:
            raise ValueError("不支持的 format: {}".format(format))
        deadline = time.monotonic() + _PIPE_WRITE_TIMEOUT
        while True:
            taskctx.check_cancel()
            if _b().pipeOffer(name, payload, _WAIT_SLICE_MS):
                return True
            if time.monotonic() >= deadline:
                return False
            taskctx.sleep(_WAIT_YIELD)

    @staticmethod
    def read(name, block=True, timeout=10):
        """读一条消息。block=True 等待至多 timeout 秒（超时返回 None）；block=False 立即返回（空队列 None）。"""
        if not block:
            taskctx.check_cancel()
            r = _b().pipePoll(name, 0)
            return None if r is None else _decode_pipe(r)
        deadline = time.monotonic() + float(timeout)
        while True:
            taskctx.check_cancel()
            r = _b().pipePoll(name, _WAIT_SLICE_MS)
            if r is not None:
                return _decode_pipe(r)
            if time.monotonic() >= deadline:
                return None
            taskctx.sleep(_WAIT_YIELD)


def _decode_pipe(payload):
    env = json.loads(payload)
    return env["d"] if env.get("f") in ("json", "text") else env.get("d")


# ---------- RPC：服务互调 ----------

class RPC:
    """命名服务注册与同步调用。函数在服务方独立的 RPC 派发线程执行；参数/返回值须可 JSON 序列化。"""

    @staticmethod
    def register(name, func):
        """注册服务（同名覆盖）。func 内的 print 记入注册方脚本日志。"""
        _b().rpcRegister(name, func)

    @staticmethod
    def call(name, args=None, kwargs=None, timeout=5):
        """同步调用：成功返回结果；服务未注册/函数异常抛 RuntimeError；超时抛 TimeoutError。"""
        req = _b().rpcSubmit(name, json.dumps(args or []), json.dumps(kwargs or {}))
        deadline = time.monotonic() + float(timeout)
        while True:
            taskctx.check_cancel()
            r = _b().rpcAwait(req, _WAIT_SLICE_MS)
            if r is not None:
                env = json.loads(r)
                if env.get("ok"):
                    return env.get("result")
                raise RuntimeError("RPC 调用失败({}): {}".format(name, env.get("error")))
            if time.monotonic() >= deadline:
                raise TimeoutError("RPC 调用超时({}s): {}".format(timeout, name))
            taskctx.sleep(_WAIT_YIELD)
