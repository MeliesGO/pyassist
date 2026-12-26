# pyext/vision.py —— 视觉 GUI 操作（AI 浪潮 G2 / Phone Use）：截图 → 多模态大模型 → 动作循环。
# 调用方向：Python → 同进程无障碍服务截屏（pyassist.accessibility.screenshot）+ OpenAI 兼容多模态
# 端点（content parts image_url base64）或 Ollama（message.images）。
#
# 本地补充能力（不联网，G2 云端链路的低成本替代/前置定位）：
#   ocr / find_text / click_text —— OcrLite(RapidOCR 系 dbNet+CRNN) 离线中文 OCR（Python → Kotlin VisionApi）
#   find_image / click_image     —— 模板匹配点击（Python → Kotlin VisionApi → TemplateMatcher NCC）
# 本地能力截屏统一走全分辨率截图，返回坐标 = 屏幕真实像素，可直接用于点击。
#
# 动作契约（VLM 每步只回一个 JSON 对象）：
#   {"action":"tap","x":..,"y":..}  {"action":"swipe","x1":..,"y1":..,"x2":..,"y2":..}
#   {"action":"input","text":".."}   {"action":"back"}  {"action":"home"}  {"action":"wait","ms":..}
#   {"action":"done","answer":"完成情况"}
# 坐标系 = 模型看到的缩放图（宽 max_width），执行时按屏幕实际宽度等比换算回真实像素。
# 成本自知：每步一次截图+一次多模态调用（图片 token 不便宜）；失败一律 {"ok": False, "error": ...}。
import base64
import json
import os
import re
import time
import urllib.request

from pyassist import _bridge, accessibility
from pyext import dev, gesture, ollama_llm, openai_llm

DEFAULT_MAX_WIDTH = 720     # 截图宽度（模型看到的图宽；够识别按钮文字，又不至于 token 爆炸）
_DEFAULT_MAX_STEPS = 12
_STEP_INTERVAL_SEC = 0.8    # 动作后等界面响应

_ACT_SYSTEM = (
    "你是手机界面操作员。看截图决定下一步动作，只回一个 JSON 对象，不要任何解释、不要代码块标记。\n"
    "可选动作：\n"
    '{"action":"tap","x":x,"y":y} 点击（坐标以图片像素为准，图宽 __W__）\n'
    '{"action":"swipe","x1":x1,"y1":y1,"x2":x2,"y2":y2} 滑动（列表上滑=从下到上）\n'
    '{"action":"input","text":"文本"} 向当前焦点输入框输入（先 tap 输入框再 input）\n'
    '{"action":"back"} 返回键  {"action":"home"} 回桌面  {"action":"wait","ms":毫秒} 等待加载\n'
    '{"action":"done","answer":"完成情况"} 任务完成或确认无法推进时回这个\n'
    "规则：优先点可点文字/按钮中心；拿不准坐标就先 wait 再看；连续两步无进展就 done 并说明卡点。"
)


def _act_system(img_w):
    """动作契约 system 提示（JSON 示例带花括号，不能用 str.format——占位符走 replace）。"""
    return _ACT_SYSTEM.replace("__W__", str(img_w))


def _cfg(provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
         vision_model, timeout_sec, vision_provider=None):
    """配置归一：视觉模型缺省回落文本模型（若文本模型不支持图片会调不动，设置页可单独配视觉模型）。
    vision_provider: 判图引擎独立选择（设置页「判图引擎」）：follow/None=跟随主引擎 provider；
    ollama=本地（离线但慢）；openai=云端（快）——本地判图慢时可切云端（2026-10-04）。"""
    provider = (provider or "openai").strip()
    vp = (vision_provider or "follow").strip()
    if vp in ("ollama", "openai"):
        provider = vp
    if provider == "ollama":
        return {"provider": "ollama", "url": (ollama_url or ollama_llm.DEFAULT_URL).rstrip("/"),
                "model": vision_model or ollama_model or ollama_llm.DEFAULT_MODEL,
                "key": "", "timeout": timeout_sec or 60}
    base = (openai_base_url or "").strip() or None
    return {"provider": "openai", "url": openai_llm.chat_url(base),
            "model": vision_model or openai_model or openai_llm.DEFAULT_MODEL,
            "key": api_key, "base_url": base, "timeout": timeout_sec or 60}


def _shot_b64(max_width):
    """截屏 → (base64, 图宽)；未授权/失败 → (None, 0)。"""
    jpeg = accessibility.screenshot(max_width)
    if not jpeg:
        return None, 0
    return base64.b64encode(bytes(jpeg)).decode("ascii"), max_width


def _vlm_reply(cfg, user_text, b64, img_w, system=None):
    """一次多模态问答：system 默认动作契约（act 循环），see 传自由问答提示 → 回复文本。异常抛给调用方。"""
    sys_prompt = system or _act_system(img_w)
    if cfg["provider"] == "ollama":
        payload = json.dumps({
            "model": cfg["model"], "stream": False,
            "messages": [
                {"role": "system", "content": sys_prompt},
                {"role": "user", "content": user_text, "images": [b64]},
            ],
        }).encode("utf-8")
        req = urllib.request.Request(cfg["url"] + "/api/chat", data=payload, method="POST",
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=cfg["timeout"]) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return (data.get("message") or {}).get("content") or ""
    payload = {
        "model": cfg["model"], "stream": False,
        "messages": [
            {"role": "system", "content": sys_prompt},
            {"role": "user", "content": [
                {"type": "text", "text": user_text},
                {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + b64}},
            ]},
        ],
    }
    with openai_llm.post_chat(cfg["url"], payload,
                              openai_llm.auth_headers(cfg.get("key"), cfg.get("base_url")),
                              cfg["timeout"]) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return ((data.get("choices") or [{}])[0].get("message") or {}).get("content") or ""


def _parse_action(reply):
    """从回复里挖第一个 JSON 对象并校验动作合法；非法返回 None。"""
    m = re.search(r"\{[^{}]*\}", reply or "", re.S)
    if not m:
        return None
    try:
        a = json.loads(m.group(0))
    except Exception:
        return None
    act = a.get("action")
    if act in ("tap",):
        if isinstance(a.get("x"), (int, float)) and isinstance(a.get("y"), (int, float)):
            return a
        return None
    if act == "swipe":
        if all(isinstance(a.get(k), (int, float)) for k in ("x1", "y1", "x2", "y2")):
            return a
        return None
    if act == "input" and isinstance(a.get("text"), str):
        return a
    if act in ("back", "home"):
        return a
    if act == "wait":
        return a
    if act == "done":
        return a
    return None


def _execute(a, scale):
    """执行动作（坐标按缩放比换算回真实像素）；返回描述文本（成功/失败供下一步上下文）。"""
    act = a["action"]
    if act == "tap":
        ok = gesture.tap(int(a["x"] * scale), int(a["y"] * scale))
        return "tap(%d,%d)→%s" % (a["x"], a["y"], "成功" if ok else "失败")
    if act == "swipe":
        ok = gesture.swipe(int(a["x1"] * scale), int(a["y1"] * scale),
                           int(a["x2"] * scale), int(a["y2"] * scale))
        return "swipe→%s" % ("成功" if ok else "失败")
    if act == "input":
        ok = gesture.input_text(a["text"])
        return "input(%s)→%s" % (a["text"][:20], "成功" if ok else "失败（无焦点输入框？先 tap 它）")
    if act == "back":
        accessibility.back()
        return "back→已发"
    if act == "home":
        accessibility.home() if hasattr(accessibility, "home") else gesture_home()
        return "home→已发"
    if act == "wait":
        time.sleep(min(int(a.get("ms") or 1000), 5000) / 1000.0)
        return "wait→已等"
    return "未知动作"


def gesture_home():
    """pyassist.accessibility 无 home 时经 bridge 直发（门面版本差异兜底）。"""
    from pyassist import _bridge
    _bridge.get_bridge().accessibility.home()


def act(task, max_steps=_DEFAULT_MAX_STEPS, max_width=DEFAULT_MAX_WIDTH,
        provider="openai", api_key=None, ollama_url=None, ollama_model=None,
        openai_base_url=None, openai_model=None, vision_model=None, timeout_sec=None,
        vision_provider=None, **_ignored):
    """视觉操作循环：截图→模型决策→执行→再截图，直到 done 或步数耗尽。
    **_ignored 吞掉 _RUN_CFG_TLS.kwargs 里的无关键（source/headless/auto_allow 等）——
    screen_act 以 **cfg 整包透传，此前多余键会 TypeError（存量 bug，2026-10-04 修）。
    返回 {"ok": bool, "answer"/"error": str, "steps": int, "log": [每步描述]}。"""
    task = (task or "").strip()
    if not task:
        return {"ok": False, "error": "任务为空"}
    cfg = _cfg(provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
               vision_model, timeout_sec, vision_provider=vision_provider)
    screen_w = 0   # 惰性：首帧截图成功后才取（截屏失败时无需碰设备桥）
    log = []
    for step in range(1, max_steps + 1):
        b64, img_w = _shot_b64(max_width)
        if not b64:
            return {"ok": False, "error": "截屏失败（无障碍未授权或系统拒绝）", "steps": step - 1, "log": log}
        if screen_w <= 0:
            screen_w, _ = dev.screen_size()
        scale = screen_w / float(img_w)
        history = "\n".join("%d. %s" % (i + 1, s) for i, s in enumerate(log[-8:]))
        user_text = "任务：%s\n%s" % (task, ("已执行：\n" + history) if history else "（尚未执行任何动作）")
        try:
            reply = _vlm_reply(cfg, user_text, b64, img_w)
        except Exception as e:
            return {"ok": False, "error": "多模态调用失败：%s" % e, "steps": step - 1, "log": log}
        a = _parse_action(reply)
        if a is None:
            log.append("模型回复无法解析：%s" % (reply or "")[:60])
            continue
        if a["action"] == "done":
            return {"ok": True, "answer": str(a.get("answer") or "完成"), "steps": step, "log": log}
        log.append(_execute(a, scale))
        time.sleep(_STEP_INTERVAL_SEC)
    return {"ok": False, "error": "达到最大步数 %d 仍未完成" % max_steps, "steps": max_steps, "log": log}


def see(question, max_width=DEFAULT_MAX_WIDTH, provider="openai", api_key=None, ollama_url=None,
        ollama_model=None, openai_base_url=None, openai_model=None, vision_model=None, timeout_sec=None,
        vision_provider=None, **_ignored):
    """看一眼屏幕回答问题（单步，不执行动作）；失败返回 None。"""
    cfg = _cfg(provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
               vision_model, timeout_sec, vision_provider=vision_provider)
    b64, img_w = _shot_b64(max_width)
    if not b64:
        return None
    try:
        return _vlm_reply(cfg, "看截图回答（一两句话）：" + (question or "屏幕上是什么"), b64, img_w,
                          system="你是读屏助手。看截图如实、简短地回答用户问题，用中文，别编造看不清的内容。")
    except Exception:
        return None


# ─── 本地视觉能力：离线 OCR + 模板匹配点击 ─────────────────────────────────
# 调用方向：Python → Kotlin VisionApi（PyAssistBridge.vision）。OcrLite 模型打进 APK 全离线，
# 小米国行无 GMS 也能用；模板匹配为 Kotlin 纯 CPU NCC 实现。全程不联网。
# 图片路径约定同 fileops：绝对路径原样，相对路径基于 HOME（App files 目录）。


def _img_path(path):
    """图片路径解析（与 fileops._resolve 同一约定）：绝对路径原样，相对路径基于 HOME。
    HOME 调用时现读（不做模块级缓存——测试套件内各用例会换 HOME，缓存会拿到过期值）。"""
    if os.path.isabs(path):
        return path
    return os.path.join(os.environ.get("HOME", "."), path)


def _vision():
    """Kotlin 侧 VisionApi 桥对象（Python → Kotlin）。"""
    return _bridge.get_bridge().vision


def ocr(path=None):
    """离线 OCR（OcrLite 中文模型，不联网）：path=None 识别当前屏幕截图，否则识别图片文件；
    返回 {"text": 全文, "blocks": [{"text","left","top","right","bottom"}]}（坐标=屏幕/图片真实像素）；
    无障碍未授权/文件不可读/识别失败返回 None"""
    v = _vision()
    raw = v.ocrScreen() if path is None else v.ocrImage(_img_path(path))
    if not raw:
        return None
    try:
        return json.loads(raw)
    except ValueError:
        return None


def find_text(keyword, path=None):
    """在 OCR 结果里找包含 keyword 的文本块 → [{"text","center_x","center_y","box":[left,top,right,bottom]}]
    （center 为块中心，可直接点击）；无匹配/识别失败返回 []"""
    result = ocr(path)
    if not result:
        return []
    hits = []
    for b in result.get("blocks") or []:
        text = b.get("text") or ""
        if keyword and keyword in text:
            left, top = int(b.get("left") or 0), int(b.get("top") or 0)
            right, bottom = int(b.get("right") or 0), int(b.get("bottom") or 0)
            hits.append({"text": text,
                         "center_x": (left + right) // 2,
                         "center_y": (top + bottom) // 2,
                         "box": [left, top, right, bottom]})
    return hits


def click_text(keyword, index=0):
    """点击 OCR 结果中第 index 个（0 起）包含 keyword 的文本块中心；无该匹配/点击派发失败返回 False"""
    hits = find_text(keyword)
    if index < 0 or index >= len(hits):
        return False
    h = hits[index]
    return bool(gesture.tap(h["center_x"], h["center_y"]))


def find_image(template_path, threshold=0.85, region=None):
    """模板匹配（本地 NCC，不联网）：在当前屏幕找 template_path 小图，region=[left,top,right,bottom]
    可限定搜索矩形（匹配框整体须落在内）；返回 {"found","x","y","score"}（x,y=匹配中心真实像素，
    score 为 NCC 得分 0..1）；截屏失败/模板不可读返回 found=False"""
    left, top, right, bottom = (list(region) + [0, 0, 0, 0])[:4] if region else (0, 0, 0, 0)
    raw = _vision().findTemplate(_img_path(template_path), float(threshold),
                                 int(left), int(top), int(right), int(bottom))
    if not raw:
        return {"found": False, "x": 0, "y": 0, "score": 0.0}
    try:
        r = json.loads(raw)
    except ValueError:
        return {"found": False, "x": 0, "y": 0, "score": 0.0}
    return {"found": bool(r.get("found")), "x": int(r.get("x") or 0),
            "y": int(r.get("y") or 0), "score": float(r.get("score") or 0.0)}


def click_image(template_path, threshold=0.85):
    """模板匹配命中（score≥threshold）后点击匹配中心；未命中/点击派发失败返回 False"""
    r = find_image(template_path, threshold)
    if not r["found"]:
        return False
    return bool(gesture.tap(r["x"], r["y"]))
