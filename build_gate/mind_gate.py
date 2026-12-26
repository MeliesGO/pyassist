# long-run
# mind_gate.py —— 持续心智 M0 门禁：消化批延迟实测（真机）。
# 流程：服务管家托管 llama-server（复用已装 Qwen3-4B，测上限）→ 健康等待 →
#       5 次 M2 形状消化批（严格 JSON，~180 token 输出）→ 延迟统计 → 结果落工作区。
# 结果：mind_gate_result.json（工作区根）；测完拆掉临时服务，设备恢复原状。
import json
import time
import urllib.request

import pyassist

from pyext import services

RESULT = "mind_gate_result.json"
PORT = 11435
HEALTH = "http://127.0.0.1:%d/health" % PORT
CHAT = "http://127.0.0.1:%d/v1/chat/completions" % PORT
MODEL = "Qwen3-4B"
CMD = ("/usr/local/llama/llama-server --host 127.0.0.1 --port %d "
       "-m /root/models/llm/Qwen3-4B-Q4_K_M.gguf -t 6 -c 4096 -fa on -ctk q4_0 -ctv q4_0" % PORT)
BUDGET = {"pass_sec": 60.0, "cond_sec": 120.0}

EVENTS = """- 14:02 通知[菜鸟驿站] 您的包裹已到驿站，取件码 735021
- 14:05 通知[招商银行] 您尾号1234账户消费 ¥399.00（支付宝）
- 14:10 屏幕[com.taobao] 商品页：某品牌运动鞋 透气 缓震 男款 跑鞋
- 14:12 运行[盯价脚本] failed：请求超时（第 2 次）
- 14:15 通知[日历] 明天 14:30 产品评审会议"""


def _post(url, payload, timeout=300):
    req = urllib.request.Request(
        url, data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"}, method="POST")
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = json.loads(resp.read().decode())
    return body, time.time() - t0


def _health(timeout=5):
    try:
        with urllib.request.urlopen(HEALTH, timeout=timeout) as resp:
            return resp.status == 200
    except Exception:
        return False


def _write(result):
    with open(RESULT, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    print("[mind_gate] 结果已落盘：" + json.dumps(result.get("verdict", ""), ensure_ascii=False))


def main():
    result = {"model": MODEL, "ts": time.time(), "server_preexisting": False}
    try:
        r = services.ready()
        for _ in range(6):          # upy 冷启动重试（30s）
            if r.get("ok"):
                break
            time.sleep(5)
            r = services.ready()
        if not r.get("ok"):
            result["error"] = "服务管家未就绪：%s" % r.get("error")
            _write(result)
            return
        pre = _health()
        result["server_preexisting"] = pre
        if not pre:
            sv = services.save({"name": "llamagate", "cmd": CMD, "workdir": "/root",
                                "restart": "no", "autostart": False})
            if not sv.get("ok"):
                result["error"] = "服务登记失败：%s" % sv.get("error")
                _write(result)
                return
            st = services.start("llamagate")
            if not st.get("ok"):
                result["error"] = "服务启动失败：%s" % st.get("error")
                _write(result)
                return
            deadline = time.time() + 180   # 2.3GB 模型加载预算
            while time.time() < deadline and not _health():
                time.sleep(3)
        if not _health():
            result["error"] = "llama-server 健康探测超时"
            _write(result)
            return
        # 1 次冷 + 4 次热消化批
        times, bad = [], 0
        for i in range(5):
            payload = {
                "model": MODEL, "temperature": 0.2, "max_tokens": 180,
                "messages": [
                    {"role": "system", "content": "你是持续心智消化器。只输出严格 JSON，无其他文字。/no_think"},
                    {"role": "user", "content":
                        '把事件增量压缩为 JSON：{"now":"一句话当前情境","attention":["≤3条"],"facts":["≤3条"]}\n'
                        "事件增量：\n" + EVENTS + ("\n（第 %d 批）" % i)},
                ],
            }
            try:
                body, sec = _post(CHAT, payload)
                txt = (body.get("choices") or [{}])[0].get("message", {}).get("content", "")
                # Qwen3 思考模型：剥离 <think>…</think> 后再验 JSON
                import re as _re
                txt = _re.sub(r"<think>[\s\S]*?</think>", "", txt).strip()
                ok = txt.strip().startswith("{")
                times.append(round(sec, 1))
                if not ok:
                    bad += 1
                print("[mind_gate] 批 %d：%.1fs json=%s" % (i, sec, ok))
            except Exception as e:
                bad += 1
                print("[mind_gate] 批 %d 异常：%s" % (i, e))
        result["times"] = times
        result["bad_json"] = bad
        if times:
            warm = sorted(times[1:]) or times
            result["cold_sec"] = times[0]
            result["warm_median_sec"] = warm[len(warm) // 2]
            med = result["warm_median_sec"]
            result["verdict"] = ("PASS" if med <= BUDGET["pass_sec"]
                                 else "CONDITIONAL" if med <= BUDGET["cond_sec"] else "TINY_NEEDED")
    except Exception as e:
        result["error"] = str(e)
    finally:
        try:
            if not result.get("server_preexisting"):
                services.stop("llamagate")
                services.remove("llamagate")
        except Exception:
            pass
        _write(result)


main()
