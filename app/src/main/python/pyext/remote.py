# pyext/remote.py —— 设备注册表远程联动：列出/查找设备、在 HTTP 设备上跑脚本、ping、BLE 发文本/通知、
# 桌面端互联（POST /notify 弹桌面通知、/api/files 文件传输、/clipboard 剪贴板同步，见 docs/手机端联动改动方案.md）
# 依赖 Kotlin 侧 RemoteApi（bridge.remote，调用方向：Python → Kotlin）与 pyext.bt；
# 底层失败一律降级为 []/None/False，不抛异常
import json

from pyassist import _bridge

# CoreS3 默认 BLE UART UUID（固件内置，configJson 可覆盖）
DEFAULT_SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
DEFAULT_RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"


def _remote():
    return _bridge.get_bridge().remote


def _load_array(raw):
    """解析底层 JSON 数组字符串；解析失败返回 []"""
    if not raw:
        return []
    try:
        data = json.loads(raw)
    except ValueError:
        return []
    return data if isinstance(data, list) else []


def _http_target(name):
    """按设备名取 HTTP 目标的 (base_url, headers)（查注册表 → 补默认端口 → 带 Bearer）；
    设备不存在/非 HTTP/地址为空返回 (None, None)。桌面端互联六函数与 capabilities 共用此套路。"""
    dev = find(name)
    if not dev or dev.get("channel") != "HTTP":
        return None, None
    addr = (dev.get("address") or "").strip()
    if not addr:
        return None, None
    if ":" not in addr:
        addr += ":8765"
    headers = {"Authorization": "Bearer " + dev["token"]} if dev.get("token") else {}
    return "http://" + addr, headers


def devices():
    """注册表内所有设备 [{"id","name","channel","address","token","configJson","note",...}]；失败返回 []"""
    return _load_array(_remote().listJson())


def find(name):
    """按名字精确找设备，返回 dict；找不到/失败返回 None"""
    raw = _remote().findJson(name)
    if not raw:
        return None
    try:
        data = json.loads(raw)
    except ValueError:
        return None
    return data if isinstance(data, dict) else None


def run(name, script_id, **params):
    """在名为 name 的 HTTP 设备上运行 id=script_id 的脚本，params 打 JSON 原样透传为请求体；
    对方返回 JSON 且 ok 为真时返回 True，否则 False"""
    raw = _remote().runOn(name, int(script_id), json.dumps(params))
    try:
        data = json.loads(raw)
    except (ValueError, TypeError):
        return False
    return isinstance(data, dict) and bool(data.get("ok"))


def capabilities(name):
    """拉取 HTTP 设备已暴露的脚本能力清单（GET /api/capabilities）→
    {"device","items":[{"exposeName","uuid","name","description"}]}；失败返回 None"""
    dev = find(name)
    if not dev or dev.get("channel") != "HTTP":
        return None
    import requests
    addr = dev.get("address") or ""
    if ":" not in addr:
        addr += ":8765"
    headers = {"Authorization": "Bearer " + dev["token"]} if dev.get("token") else {}
    try:
        resp = requests.get("http://%s/api/capabilities" % addr, headers=headers, timeout=3)
        data = resp.json()
    except Exception:
        return None
    return data if isinstance(data, dict) and data.get("ok") else None


def call(name, key, wait=False, timeout=30, **params):
    """按暴露别名/uuid 调用名为 name 的 HTTP 设备上的脚本（POST /call/<key>）。
    key 是对端脚本「对外暴露」里设置的别名（或脚本 uuid）；params 打 JSON 透传为 extras。
    wait=True 时同步等待执行落定（timeout 秒），响应里带 status/output（尾部截断）。
    返回解析后的 dict（ok/logId/status/output...）；网络失败或对端报错时 dict 里 ok=False 且带 err"""
    raw = _remote().call(name, str(key), json.dumps(params), bool(wait), int(timeout))
    try:
        data = json.loads(raw)
    except (ValueError, TypeError):
        return {"ok": False, "err": "响应解析失败"}
    return data if isinstance(data, dict) else {"ok": False, "err": "响应格式异常"}


def ping(name):
    """测试 HTTP 设备连通性（GET /health），成功自动回写最近连通时间；BLE/不存在/失败返回 False"""
    return bool(_remote().ping(name))


def ble_send(name, text):
    """给注册表中 channel=BLE 的设备发文本（经 pyext.bt.write_chunked，长文本自动分包）。
    configJson 里可配 {"svc","rx"} 覆盖默认 CoreS3 UUID；设备不存在/非 BLE/写失败返回 False"""
    dev = find(name)
    if not dev or dev.get("channel") != "BLE":
        return False
    svc, rx = DEFAULT_SVC, DEFAULT_RX
    cfg = dev.get("configJson") or ""
    if cfg:
        try:
            c = json.loads(cfg)
            if isinstance(c, dict):
                svc = c.get("svc") or svc
                rx = c.get("rx") or rx
        except ValueError:
            pass
    from pyext import bt
    return bool(bt.write_chunked(dev.get("address") or "", svc, rx, text))


def notify(name, title, body):
    """给设备发通知。BLE 设备发 "N|title|body"（CoreS3 协议，消毒 | 和换行）；HTTP 设备暂不支持返回 False"""
    dev = find(name)
    if not dev or dev.get("channel") != "BLE":
        return False
    title = str(title).replace("|", "/").replace("\r", " ").replace("\n", " ")
    body = str(body).replace("|", "/").replace("\r", " ").replace("\n", " ")
    return ble_send(name, "N|%s|%s" % (title, body))


def emit(name, topic, data=None):
    """向名为 name 的 HTTP 设备注入内部事件（跨设备事件总线）：对方挂了 topic 匹配的
    「内部事件」触发器的脚本/工作流会被拉起（extras 带 event_topic/event_data，event_source=http_remote）。
    成功返回 True"""
    return bool(_remote().emitTo(name, str(topic), json.dumps(data)))


def status(name):
    """拉取 HTTP 设备状态看板（GET /status）→ {"device","battery","running","time"}；失败返回 None"""
    raw = _remote().statusJson(name)
    if not raw:
        return None
    try:
        data = json.loads(raw)
    except ValueError:
        return None
    return data if isinstance(data, dict) and data.get("ok") else None


# ─── 桌面端互联（docs/手机端联动改动方案.md）：通知推送 / 文件传输 / 剪贴板同步 ───


def push_notify(name, title, text=""):
    """POST /notify —— 在对方电脑弹桌面通知（notify-send）。返回 bool。
    注意与 notify() 区分：notify 走 BLE（CoreS3），push_notify 走 HTTP（电脑）。"""
    base, headers = _http_target(name)
    if not base:
        return False
    import requests
    try:
        resp = requests.post(base + "/notify", headers=headers, timeout=5,
                             json={"title": str(title), "text": str(text)})
        return resp.status_code == 200
    except Exception:
        return False


def upload(name, local_path, remote_rel):
    """POST /api/files/upload —— 把手机文件推到电脑脚本目录（body 为文件原始字节，
    remote_rel 为相对电脑脚本目录的路径，中文名自动 URL 编码）。返回 (ok, size)。"""
    base, headers = _http_target(name)
    if not base:
        return False, 0
    import requests
    try:
        with open(local_path, "rb") as f:
            resp = requests.post(base + "/api/files/upload", headers=headers, timeout=60,
                                 params={"path": remote_rel}, data=f)
        if resp.status_code != 200:
            return False, 0
        data = resp.json()
        return bool(data.get("ok")), int(data.get("size") or 0)
    except Exception:
        return False, 0


def download(name, remote_rel, local_path, resume=True):
    """GET /api/files/download —— 从电脑脚本目录拉文件写到手机 local_path。
    resume=True 且本地已有部分文件时，发 Range 头从断点续传（服务器 206 支持）。
    返回 (ok, 写入字节数, 错误说明)。"""
    base, headers = _http_target(name)
    if not base:
        return False, 0, "设备不存在或非 HTTP 通道"
    import os
    import requests
    offset = 0
    if resume and os.path.isfile(local_path):
        offset = os.path.getsize(local_path)
        if offset > 0:
            headers = dict(headers)
            headers["Range"] = "bytes=%d-" % offset
    try:
        resp = requests.get(base + "/api/files/download", headers=headers, timeout=90,
                            params={"path": remote_rel}, stream=True)
        if resp.status_code == 403:
            return False, 0, "路径越界或被拒绝（bad_path）"
        if resp.status_code == 404:
            return False, 0, "远程文件不存在"
        if resp.status_code == 401:
            return False, 0, "鉴权失败（token 不匹配）"
        if resp.status_code not in (200, 206):
            return False, 0, "HTTP %s" % resp.status_code
        # 206=续传命中（追加写）；200=服务器不支持 Range 或本地无断点（全量覆盖写）
        mode = "ab" if (offset > 0 and resp.status_code == 206) else "wb"
        written = 0
        with open(local_path, mode) as f:
            for chunk in resp.iter_content(64 * 1024):
                if chunk:
                    f.write(chunk)
                    written += len(chunk)
        return True, written, ""
    except requests.exceptions.ConnectionError as e:
        return False, 0, "连接失败（网络不通或对端服务未开）：%s" % type(e).__name__
    except requests.exceptions.Timeout:
        return False, 0, "连接超时（网络不稳定）——已下载部分保留，重试自动续传"
    except Exception as e:
        return False, 0, "下载异常：%s" % e


def list_files(name, remote_rel=""):
    """GET /api/files/list —— 列电脑端目录，返回 [{"name","size","is_dir","mtime"}]；失败返回 None"""
    base, headers = _http_target(name)
    if not base:
        return None
    import requests
    try:
        resp = requests.get(base + "/api/files/list", headers=headers, timeout=5,
                            params={"path": remote_rel})
        if resp.status_code != 200:
            return None
        files = resp.json().get("files")
        return files if isinstance(files, list) else None
    except Exception:
        return None


def clip_get(name):
    """GET /clipboard —— 读电脑剪贴板文本；电脑无剪贴板后端/失败返回 ''"""
    base, headers = _http_target(name)
    if not base:
        return ""
    import requests
    try:
        resp = requests.get(base + "/clipboard", headers=headers, timeout=5)
        if resp.status_code != 200:
            return ""
        return str(resp.json().get("text") or "")
    except Exception:
        return ""


def clip_set(name, text):
    """POST /clipboard —— 写电脑剪贴板。返回 bool"""
    base, headers = _http_target(name)
    if not base:
        return False
    import requests
    try:
        resp = requests.post(base + "/clipboard", headers=headers, timeout=5,
                             json={"text": str(text)})
        return resp.status_code == 200
    except Exception:
        return False


def call_file(name, key, save_dir, wait=True, timeout=30, **params):
    """产物回传（docs/手机端联动改动方案.md 第五节）：POST /call/<key>?wait=1 调用对端脚本，
    把响应 artifacts 里的产物落盘到 save_dir——≤256KB 的内联 data_base64 直接解码写入，
    大产物按 path 自动走 download 二次拉取。
    返回 (result_dict|None, [本地路径])：result_dict 即 /call wait 的完整响应（含 status/output/
    result_text/artifacts 元数据），调用失败为 None；无产物时第二个元素为 []。"""
    r = call(name, key, wait=wait, timeout=timeout, **params)
    if not isinstance(r, dict) or not r.get("ok"):
        return None, []
    import base64
    import os
    try:
        os.makedirs(save_dir, exist_ok=True)
    except Exception:
        return r, []
    saved = []
    for a in r.get("artifacts") or []:
        aname = os.path.basename(str(a.get("name") or ""))
        if not aname:
            continue
        dst = os.path.join(save_dir, aname)
        b64 = a.get("data_base64")
        if b64:
            try:
                with open(dst, "wb") as f:
                    f.write(base64.b64decode(b64))
                saved.append(dst)
            except Exception:
                pass
        elif a.get("path"):
            if download(name, a["path"], dst):
                saved.append(dst)
    return r, saved
