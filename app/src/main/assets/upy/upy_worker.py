#!/usr/bin/env python3
# upy_worker.py —— Ubuntu 常驻 Python worker（upy）：proot Ubuntu 内长活进程，
# 127.0.0.1:8899 TCP HTTP JSON 协议，模型/模块常驻内存，调用方 = Chaquopy 侧 pyext.upy。
# 由 Kotlin UpyWorkerManager 安装到 rootfs /root/upy_worker.py 并经 spawnInteractive 拉起。
# 纯 stdlib（embedding 的 onnxruntime/numpy 懒载）；自身日志一律走 stderr（stdout 保持干净）。
#
# 协议：
#   POST /call  {"id","code"}            —— code 先试 eval（表达式取值），SyntaxError 则 exec（取命名空间里的 result 变量）
#   POST /call  {"id","func","params"}   —— 调用预置/已定义函数 func(**params)
#   响应 {"id","ok":true,"result":...} / {"id","ok":false,"error":"..."}
#   结果必须可 JSON 序列化；不可序列化返回 repr 前 500 字符并标 ok:false
#   GET /health {"ok","version","python","modules","embed_ready","embed_loaded","supervisor"}
# 预置函数：embed（本地向量）+ svc_* 常驻服务管理面（v1.1，supervisor 角色 = 同目录 upy_supervisor.py）：
#   svc_list() / svc_status(name) / svc_start(name) / svc_stop(name) / svc_restart(name)
#   svc_tail_log(name, lines=200) / svc_save(definition) / svc_remove(name)
import json
import os
import sys
import threading
import traceback
import unicodedata
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WORKER_VERSION = "1.1"
HOST = "127.0.0.1"
PORT = int(os.environ.get("UPY_PORT", "8899"))          # 端口常量，环境变量可覆盖（测试用）
MODEL_DIR = os.environ.get("UPY_MODEL_DIR", "/root/models/bge-small-zh-v1.5")
MAX_BATCH = 64        # embed 批量上限
MAX_SEQ = 512         # bge max_position_embeddings（超长截断）
_ERROR_TAIL = 500     # 错误/不可序列化 repr 截断长度


def log(msg):
    """worker 自身日志只走 stderr。"""
    print("[upy] %s" % msg, file=sys.stderr, flush=True)


# ─── BERT WordPiece tokenizer（纯 Python 零依赖） ───
# 对齐 Xenova/bge-small-zh-v1.5 tokenizer.json 实测配置（2026-09-17）：
# BertNormalizer(clean_text=true, handle_chinese_chars=true, lowercase=false)
# + BertPreTokenizer + WordPiece(unk="[UNK]") + [CLS] A [SEP] 模板；vocab 直接读 tokenizer.json。

def _is_whitespace(ch):
    """BERT tokenization.py 语义：\\t\\n\\r + Unicode Zs。"""
    return ch in " \t\n\r" or unicodedata.category(ch) == "Zs"


def _is_control(ch):
    """BERT tokenization.py 语义：Cc/Cf（\\t\\n\\r 例外按空白处理）。"""
    if ch in "\t\n\r":
        return False
    return unicodedata.category(ch) in ("Cc", "Cf")


def _is_punctuation(ch):
    """BERT tokenization.py 语义：ASCII 标点区间 + Unicode P* 类别。"""
    cp = ord(ch)
    if 33 <= cp <= 47 or 58 <= cp <= 64 or 91 <= cp <= 96 or 123 <= cp <= 126:
        return True
    return unicodedata.category(ch).startswith("P")


def _is_chinese_char(cp):
    """BERT tokenization.py 的 CJK 区间（handle_chinese_chars：前后加空格独立成 token）。"""
    return (0x4E00 <= cp <= 0x9FFF or 0x3400 <= cp <= 0x4DBF or 0x20000 <= cp <= 0x2A6DF
            or 0x2A700 <= cp <= 0x2B73F or 0x2B740 <= cp <= 0x2B81F or 0x2B820 <= cp <= 0x2CEAF
            or 0xF900 <= cp <= 0xFAFF or 0x2F800 <= cp <= 0x2FA1F)


class BertTokenizer:
    """tokenizer.json 版 BERT WordPiece（不 lowercase，与 bge 配置一致）。"""

    def __init__(self, vocab):
        self.vocab = vocab
        self.cls_id = vocab["[CLS]"]
        self.sep_id = vocab["[SEP]"]
        self.unk = "[UNK]"

    @classmethod
    def from_tokenizer_json(cls, path):
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        return cls(d["model"]["vocab"])

    def _normalize(self, text):
        """BertNormalizer：clean_text（去控制符/空白归一）+ handle_chinese_chars（CJK 加空格）。"""
        out = []
        for ch in text:
            cp = ord(ch)
            if cp in (0, 0xFFFD) or _is_control(ch):
                continue
            if _is_whitespace(ch):
                ch = " "
            if _is_chinese_char(cp):
                out.append(" ")
                out.append(ch)
                out.append(" ")
            else:
                out.append(ch)
        return "".join(out)

    def _basic_tokenize(self, text):
        """BertPreTokenizer：空白切分 + 标点独立成 token。"""
        tokens = []
        for piece in self._normalize(text).split():
            buf = []
            for ch in piece:
                if _is_punctuation(ch):
                    if buf:
                        tokens.append("".join(buf))
                        buf = []
                    tokens.append(ch)
                else:
                    buf.append(ch)
            if buf:
                tokens.append("".join(buf))
        return tokens

    def _wordpiece(self, token):
        """贪心最长匹配；>100 字符或匹配失败整词 [UNK]（BERT 原文语义）。"""
        if len(token) > 100:
            return [self.unk]
        subs = []
        start = 0
        while start < len(token):
            end = len(token)
            cur = None
            while start < end:
                s = token[start:end]
                if start > 0:
                    s = "##" + s
                if s in self.vocab:
                    cur = s
                    break
                end -= 1
            if cur is None:
                return [self.unk]
            subs.append(cur)
            start = end
        return subs

    def encode(self, text):
        """文本 → [CLS] … [SEP] id 序列（截断 MAX_SEQ）。"""
        ids = [self.cls_id]
        for tok in self._basic_tokenize(text or ""):
            for sub in self._wordpiece(tok):
                ids.append(self.vocab[sub])
        ids.append(self.sep_id)
        return ids[:MAX_SEQ]


# ─── 本地 embedding（bge-small-zh-v1.5 ONNX，懒载；CLS pooling + L2 归一 = bge 规范） ───

_ORT = {"session": None, "tokenizer": None}
_ORT_LOCK = threading.Lock()


def _load_model():
    """首次调用懒载 onnxruntime 会话与 tokenizer（线程安全）；未安装/未下载抛明确错误。"""
    if _ORT["session"] is not None:
        return
    with _ORT_LOCK:
        if _ORT["session"] is not None:
            return
        import onnxruntime as ort  # 懒载：pip3 install --break-system-packages onnxruntime
        model_path = os.path.join(MODEL_DIR, "model.onnx")
        tok_path = os.path.join(MODEL_DIR, "tokenizer.json")
        if not os.path.isfile(model_path):
            raise RuntimeError("模型未下载：%s（设置页「embedding 后端」一键安装）" % model_path)
        if not os.path.isfile(tok_path):
            raise RuntimeError("tokenizer 未下载：%s" % tok_path)
        log("加载 ONNX 模型 %s …" % model_path)
        sess = ort.InferenceSession(model_path, providers=["CPUExecutionProvider"])
        _ORT["tokenizer"] = BertTokenizer.from_tokenizer_json(tok_path)
        _ORT["session"] = sess
        log("模型已常驻内存（%d 维）" % sess.get_outputs()[0].shape[-1])


def embed(texts):
    """文本嵌入：texts(字符串列表，≤64 条) → list[list[float]]（bge CLS + L2 归一，512 维）。
    异常 = 未装 onnxruntime / 模型缺失 / 参数非法（调用方按路由回落）。"""
    if not isinstance(texts, (list, tuple)) or any(not isinstance(t, str) for t in texts):
        raise TypeError("texts 必须是字符串列表")
    texts = list(texts)
    if len(texts) > MAX_BATCH:
        raise ValueError("批量上限 %d 条（收到 %d）" % (MAX_BATCH, len(texts)))
    if not texts:
        return []
    _load_model()
    import numpy as np  # onnxruntime 的传递依赖，必在
    tk = _ORT["tokenizer"]
    sess = _ORT["session"]
    batch = [tk.encode(t) for t in texts]
    width = max(len(x) for x in batch)
    input_ids = np.array([x + [0] * (width - len(x)) for x in batch], dtype=np.int64)
    attn = np.array([[1] * len(x) + [0] * (width - len(x)) for x in batch], dtype=np.int64)
    feeds = {"input_ids": input_ids, "attention_mask": attn}
    input_names = {i.name for i in sess.get_inputs()}
    if "token_type_ids" in input_names:
        feeds["token_type_ids"] = np.zeros((len(batch), width), dtype=np.int64)
    last_hidden = sess.run(None, feeds)[0]          # [B, T, 512]
    cls = last_hidden[:, 0, :]                       # bge 规范：CLS pooling
    norms = np.linalg.norm(cls, axis=1, keepdims=True)
    vecs = cls / np.maximum(norms, 1e-12)            # L2 归一
    return vecs.tolist()


# ─── 常驻服务 supervisor（同目录 upy_supervisor.py，Kotlin UpyWorkerManager 随 worker 一并安装） ───
# 管理面 = 本 worker 的 /call func=svc_*（回环端口，局域网到不了）；supervisor 缺失/损坏不拖垮 worker。

_SUP = None
_SUP_LOCK = threading.Lock()


def _supervisor():
    """懒取 supervisor 单例（首次调用加载模块 + 拉起 autostart 服务）；模块缺失抛明确错误。"""
    global _SUP
    if _SUP is not None:
        return _SUP
    with _SUP_LOCK:
        if _SUP is not None:
            return _SUP
        import upy_supervisor
        sup = upy_supervisor.Supervisor()
        sup.start_autostart()
        _SUP = sup
        log("supervisor 已加载（服务目录 %s）" % sup.services_dir)
        return _SUP


def svc_list():
    """全部服务状态（含 def_error 坏定义）。"""
    return _supervisor().svc_list()


def svc_status(name):
    return _supervisor().svc_status(str(name))


def svc_start(name):
    return _supervisor().svc_start(str(name))


def svc_stop(name):
    return _supervisor().svc_stop(str(name))


def svc_restart(name):
    return _supervisor().svc_restart(str(name))


def svc_tail_log(name, lines=200):
    return _supervisor().svc_tail_log(str(name), int(lines))


def svc_save(definition):
    """新建/更新服务定义（definition = 服务定义 JSON 对象）。"""
    return _supervisor().svc_save(definition)


def svc_remove(name):
    return _supervisor().svc_remove(str(name))


# ─── 调用分发 ───

_NS = {"embed": embed, "BertTokenizer": BertTokenizer}   # exec/eval 与 func 共用命名空间（code 里 def 的函数随后可被 func 调）
_NS.update({
    "svc_list": svc_list, "svc_status": svc_status, "svc_start": svc_start,
    "svc_stop": svc_stop, "svc_restart": svc_restart, "svc_tail_log": svc_tail_log,
    "svc_save": svc_save, "svc_remove": svc_remove,
})


def _exec_call(body):
    """执行一次调用，返回响应 dict（异常/不可序列化都在这里收口）。"""
    rid = body.get("id")
    try:
        if "code" in body:
            code = str(body["code"])
            try:
                compiled = compile(code, "<upy>", "eval")
            except SyntaxError:
                _NS.pop("result", None)
                exec(compile(code, "<upy>", "exec"), _NS)
                result = _NS.get("result")
            else:
                result = eval(compiled, _NS)
        elif "func" in body:
            name = str(body["func"])
            fn = _NS.get(name)
            if not callable(fn):
                avail = ", ".join(sorted(k for k, v in _NS.items() if callable(v)))
                raise KeyError("未知函数「%s」（可用：%s）" % (name, avail))
            params = body.get("params") or {}
            if not isinstance(params, dict):
                raise TypeError("params 必须是对象（关键字参数）")
            result = fn(**params)
        else:
            raise ValueError("请求须含 code 或 func")
    except Exception as e:
        msg = "%s: %s" % (type(e).__name__, e)
        log("调用失败 %s\n%s" % (msg, traceback.format_exc(limit=3)))
        return {"id": rid, "ok": False, "error": msg[:_ERROR_TAIL]}
    try:
        json.dumps(result)
    except (TypeError, ValueError):
        return {"id": rid, "ok": False,
                "error": ("结果不可 JSON 序列化：%s" % repr(result))[:_ERROR_TAIL]}
    return {"id": rid, "ok": True, "result": result}


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):   # 访问日志并到 stderr 通道
        log(fmt % args)

    def _send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path.split("?")[0] == "/health":
            self._send(200, {
                "ok": True,
                "version": WORKER_VERSION,
                "python": sys.version.split()[0],
                "modules": sorted(list(sys.modules)),
                "embed_ready": os.path.isfile(os.path.join(MODEL_DIR, "model.onnx")),
                "embed_loaded": "onnxruntime" in sys.modules,
                "supervisor": _SUP is not None,
            })
        else:
            self._send(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        if self.path.split("?")[0] != "/call":
            return self._send(404, {"ok": False, "error": "not found"})
        try:
            n = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(n).decode("utf-8"))
            if not isinstance(body, dict):
                raise ValueError("请求体必须是 JSON 对象")
        except Exception as e:
            return self._send(400, {"id": None, "ok": False, "error": "请求体解析失败：%s" % e})
        self._send(200, _exec_call(body))


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def _bootstrap_supervisor():
    """worker 启动即拉起 autostart 服务；supervisor 模块缺失/损坏只记日志，不影响 embed 等本职。"""
    try:
        _supervisor()
    except Exception as e:
        log("supervisor 加载失败（服务管理不可用，embed 不受影响）：%s" % e)


def main():
    _bootstrap_supervisor()
    srv = _Server((HOST, PORT), _Handler)
    log("upy worker v%s 就绪：http://%s:%d（模型目录 %s）" % (WORKER_VERSION, HOST, PORT, MODEL_DIR))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
