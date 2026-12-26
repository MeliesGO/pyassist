# screen_save.py —— 一键读取当前屏幕文字存文件（悬浮球/磁贴触发 + 无障碍）
from pyassist import accessibility, toast, clipboard
from pyext import dstore

lines = accessibility.screen_text()
if not lines:
    toast("无障碍未授权或界面无文字")
else:
    content = "\n".join(lines)
    clipboard.set(content)
    # 数据页保留最近一次速存的摘要
    dstore.set("最近速存", {"lines": len(lines), "preview": content[:200]})
    toast(f"已复制 {len(lines)} 行屏幕文字")
