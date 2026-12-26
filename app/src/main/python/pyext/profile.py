# pyext/profile.py —— 常驻用户画像（心智层 S2b）：$HOME/agent_profile.md 读写。
# 调用方向：agent.py 的 update_profile 工具（每日反思蒸馏，无头）→ profile.write()；
#   agent.py run() / mindctx.build() → profile.read() 注入画像块。纯本进程文件读写，无 Kotlin 方向。
# 存储：$HOME/agent_profile.md（原子写 tmp+replace，同 situation.py 落盘惯例）。
#   ⚠️ 放 $HOME 而非工作区：画像是引擎内部状态，不宜被 reconcile/备份当用户文件搬运。
# 单入口纪律：只许每日反思（update_profile，无头通道）写；任务内不随手改，防幻觉写脏。
# 硬上限 800 字符（超了截断并 log）；格式约定三段式——「TA 是谁」「TA 在意什么」「相处要点」。
import os

_PROFILE_FILE = "agent_profile.md"
MAX_CHARS = 800


def _path():
    return os.path.join(os.environ.get("HOME") or ".", _PROFILE_FILE)


def read():
    """读画像（缺失/损坏→空串；多出的字符截掉）。损坏 = utf-8 解码失败。"""
    try:
        with open(_path(), "rb") as f:
            t = f.read().decode("utf-8").strip()
        return t[:MAX_CHARS] if t else ""
    except Exception:
        return ""


def write(text):
    """写画像（原子写）。text 超 800 字符截断并 log；空内容拒绝。
    返回 {"ok", "chars", "truncated"}。"""
    text = (text or "").strip()
    truncated = False
    if len(text) > MAX_CHARS:
        text = text[:MAX_CHARS]
        truncated = True
        print("[profile] 画像超 %d 字符，已截断" % MAX_CHARS)
    if not text:
        return {"ok": False, "error": "画像内容为空"}
    p = _path()
    tmp = p + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(text)
        os.replace(tmp, p)
    except Exception as e:
        print("[profile] 画像写入失败（忽略）: %s" % e)
        return {"ok": False, "error": str(e)}
    return {"ok": True, "chars": len(text), "truncated": truncated}
