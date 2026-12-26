# pyext/a11y.py —— 无障碍高阶 API：屏幕节点查询 / 文本点击 / 等待出现 / 节点落盘
# 依赖 Kotlin 侧 AccessibilityApi.screenNodesJson()（调用方向：Python → Kotlin）
import json
import os
import time

from pyassist import _bridge, accessibility


def _screen_nodes_json():
    """取桥读节点 JSON 字符串；未授权/无根节点时 Kotlin 返回 None"""
    return _bridge.get_bridge().accessibility.screenNodesJson()


def nodes():
    """当前界面全部 text 非空节点 [{"t": 文本, "b": [left, top, right, bottom]}]；未授权返回 []"""
    raw = _screen_nodes_json()
    if not raw:
        return []
    try:
        return json.loads(raw)
    except ValueError:
        return []


def _match(node, t, contains):
    """contains=True 子串匹配，False 全等匹配"""
    text = node.get("t") or ""
    return t in text if contains else text == t


def has_text(t):
    """界面上是否存在包含 t 的文本节点"""
    return find(t, True) is not None


def find(t, contains=True):
    """返回第一个匹配节点 dict，找不到返回 None"""
    for node in nodes():
        if _match(node, t, contains):
            return node
    return None


def click_text(t, contains=True):
    """点击第一个匹配节点的屏幕中心坐标；找不到返回 False"""
    node = find(t, contains)
    if node is None:
        return False
    left, top, right, bottom = node["b"]
    return bool(accessibility.click((left + right) // 2, (top + bottom) // 2))


def wait_text(t, timeout=10, interval=0.5, contains=True):
    """轮询等待匹配节点出现，返回节点 dict；超时返回 None"""
    deadline = time.monotonic() + timeout
    while True:
        node = find(t, contains)
        if node is not None:
            return node
        if time.monotonic() >= deadline:
            return None
        time.sleep(interval)


def dump(path="screen_nodes.txt"):
    """当前节点列表写入 workspace 文件（每行：文本 + 坐标），返回文件绝对路径；未授权返回 None"""
    raw = _screen_nodes_json()
    if raw is None:
        return None
    try:
        node_list = json.loads(raw)
    except ValueError:
        node_list = []
    with open(path, "w", encoding="utf-8") as f:
        for node in node_list:
            f.write("{}\t{}\n".format(node.get("t"), node.get("b")))
    return os.path.abspath(path)
