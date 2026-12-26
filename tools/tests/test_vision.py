# test_vision.py —— pyext/vision.py（视觉 GUI 操作，G2）主机用例。
# 覆盖：动作解析（合法/非法/markdown 包裹/缺字段）、配置归一（视觉模型回落）、
# act() 动作循环（mock VLM + 打桩截屏/手势：坐标缩放换算、done 收口、步数耗尽、解析失败不计动作）。
import json
import os
import sys
import tempfile
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import vision  # noqa: E402


class MockVlmServer:
    """mock 多模态端点：按队列依次回放回复；记录请求供断言。"""

    def __init__(self, replies):
        self.replies = list(replies)
        self.requests = []

        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                outer.requests.append(body)
                answer = outer.replies.pop(0) if outer.replies else '{"action":"done","answer":"兜底完成"}'
                out = {"choices": [{"message": {"content": answer}}]}
                data = json.dumps(out).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    @property
    def base_url(self):
        return "http://127.0.0.1:%d/v1" % self.port

    def shutdown(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class _Stub:
    """打桩容器：动态挂函数。"""


def _stub_device(vision_mod, taps):
    """打桩截屏/屏幕尺寸/手势；返回记录器。"""
    vision_mod.accessibility = _Stub()
    vision_mod.accessibility.screenshot = lambda max_width: b"\xff\xd8\xff" + b"0" * 64  # 假 JPEG
    vision_mod.dev = _Stub()
    vision_mod.dev.screen_size = lambda: (1080, 2400)
    vision_mod.gesture = _Stub()
    vision_mod.gesture.tap = lambda x, y: taps.append((x, y)) or True
    vision_mod.gesture.swipe = lambda *a, **k: True
    vision_mod.gesture.input_text = lambda t: True
    vision_mod.time.sleep = lambda s: None  # 加速测试


class TestParseAction(unittest.TestCase):
    def test_valid_actions(self):
        self.assertEqual(vision._parse_action('{"action":"tap","x":100,"y":200}'),
                         {"action": "tap", "x": 100, "y": 200})
        self.assertEqual(vision._parse_action('{"action":"swipe","x1":1,"y1":2,"x2":3,"y2":4}')["action"], "swipe")
        self.assertEqual(vision._parse_action('{"action":"input","text":"你好"}')["text"], "你好")
        self.assertEqual(vision._parse_action('{"action":"back"}')["action"], "back")
        self.assertEqual(vision._parse_action('{"action":"done","answer":"搞定了"}')["answer"], "搞定了")
        # markdown 包裹/解释文字里挖 JSON
        self.assertEqual(vision._parse_action('我看了一下，```json\n{"action":"home"}\n```')["action"], "home")

    def test_invalid_actions(self):
        self.assertIsNone(vision._parse_action(""))
        self.assertIsNone(vision._parse_action("点一下按钮"))
        self.assertIsNone(vision._parse_action('{"action":"tap","x":"一百"}'))       # 坐标非数字
        self.assertIsNone(vision._parse_action('{"action":"teleport","x":1,"y":2}'))  # 未知动作
        self.assertIsNone(vision._parse_action('{"action":"input"}'))                 # 缺 text


class TestCfgFallback(unittest.TestCase):
    def test_vision_model_fallback(self):
        c = vision._cfg("openai", "k", None, None, "http://x/v1", "text-model", None, 30)
        self.assertEqual(c["model"], "text-model")  # 空视觉模型回落文本模型
        c2 = vision._cfg("openai", "k", None, None, "http://x/v1", "text-model", "gpt-4o", 30)
        self.assertEqual(c2["model"], "gpt-4o")

    def test_ollama_branch(self):
        c = vision._cfg("ollama", None, "http://127.0.0.1:11434/", "qwen2.5vl:3b", None, None, None, None)
        self.assertEqual(c["provider"], "ollama")
        self.assertEqual(c["url"], "http://127.0.0.1:11434")  # 尾斜杠归一
        self.assertEqual(c["model"], "qwen2.5vl:3b")


class TestActLoop(unittest.TestCase):
    def setUp(self):
        self._saved = {k: getattr(vision, k) for k in ("accessibility", "dev", "gesture")}
        self._sleep = vision.time.sleep

    def tearDown(self):
        for k, v in self._saved.items():
            setattr(vision, k, v)
        vision.time.sleep = self._sleep

    def test_tap_then_done_with_scaling(self):
        mock = MockVlmServer(['{"action":"tap","x":100,"y":200}', '{"action":"done","answer":"已打开"}'])
        self.addCleanup(mock.shutdown)
        taps = []
        _stub_device(vision, taps)
        r = vision.act("打开设置", openai_base_url=mock.base_url, openai_model="m", api_key="k", timeout_sec=5)
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["answer"], "已打开")
        self.assertEqual(r["steps"], 2)
        # 坐标换算：模型坐标(100,200) × (屏宽1080/图宽720=1.5) → (150,300)
        self.assertEqual(taps, [(150, 300)])
        # 请求带图（image_url base64）且模型名透传
        req = mock.requests[0]
        self.assertEqual(req["model"], "m")
        content = req["messages"][1]["content"]
        self.assertEqual(content[0]["type"], "text")
        self.assertIn("image_url", content[1])

    def test_unparseable_reply_not_counted_as_action(self):
        mock = MockVlmServer(["看不太清……", '{"action":"done","answer":"放弃"}'])
        self.addCleanup(mock.shutdown)
        _stub_device(vision, [])
        r = vision.act("随便", openai_base_url=mock.base_url, openai_model="m", api_key="k", timeout_sec=5)
        self.assertTrue(r["ok"])
        self.assertIn("无法解析", r["log"][0])

    def test_max_steps_exhausted(self):
        mock = MockVlmServer(['{"action":"wait","ms":10}'] * 3)
        self.addCleanup(mock.shutdown)
        _stub_device(vision, [])
        r = vision.act("永远完不成", max_steps=3, openai_base_url=mock.base_url,
                       openai_model="m", api_key="k", timeout_sec=5)
        self.assertFalse(r["ok"])
        self.assertIn("最大步数", r["error"])

    def test_no_screenshot_fails_fast(self):
        vision.accessibility = _Stub()
        vision.accessibility.screenshot = lambda max_width: None  # 无障碍未授权
        r = vision.act("任务", openai_base_url="http://127.0.0.1:1/v1", openai_model="m", timeout_sec=2)
        self.assertFalse(r["ok"])
        self.assertIn("截屏失败", r["error"])


class TestSee(unittest.TestCase):
    def test_see_returns_answer(self):
        mock = MockVlmServer(["屏幕上是一个天气卡片，25 度。"])
        self.addCleanup(mock.shutdown)
        self._saved_acc = vision.accessibility
        try:
            vision.accessibility = _Stub()
            vision.accessibility.screenshot = lambda max_width: b"\xff\xd8\xff00"
            out = vision.see("现在几度", openai_base_url=mock.base_url, openai_model="m",
                             api_key="k", timeout_sec=5)
            self.assertEqual(out, "屏幕上是一个天气卡片，25 度。")
        finally:
            vision.accessibility = self._saved_acc


class TestLocalVision(unittest.TestCase):
    """本地 OCR / 模板匹配（vision.ocr/find_text/click_text/find_image/click_image）：
    打桩 Kotlin VisionApi 桥（_bridge.set_bridge），验证 JSON 解析、坐标计算与路径解析契约。"""

    def setUp(self):
        from pyassist import _bridge
        self._b = _bridge
        self._old_bridge = _bridge._bridge
        self.calls = []
        outer = self

        class FakeVision:
            """模拟 Kotlin VisionApi：ocrScreen/ocrImage 返回固定 OCR JSON，findTemplate 记录参数。"""

            def ocrScreen(self):
                return ('{"text":"登录 微信","blocks":['
                        '{"text":"登录","left":100,"top":200,"right":300,"bottom":260},'
                        '{"text":"微信扫码","left":400,"top":200,"right":600,"bottom":260}]}')

            def ocrImage(self, path):
                outer.calls.append(("ocrImage", path))
                return '{"text":"文件图","blocks":[{"text":"取消","left":10,"top":20,"right":110,"bottom":70}]}'

            def findTemplate(self, path, threshold, left, top, right, bottom):
                outer.calls.append(("findTemplate", path, threshold, left, top, right, bottom))
                return '{"found":true,"x":555,"y":666,"score":0.93}'

        _bridge.set_bridge(types.SimpleNamespace(vision=FakeVision()))
        self._saved_gesture = vision.gesture
        self.taps = []
        vision.gesture = _Stub()
        vision.gesture.tap = lambda x, y: self.taps.append((x, y)) or True

    def tearDown(self):
        self._b.set_bridge(self._old_bridge)
        vision.gesture = self._saved_gesture

    def test_ocr_screen_parses_blocks(self):
        r = vision.ocr()
        self.assertEqual(r["text"], "登录 微信")
        self.assertEqual(len(r["blocks"]), 2)
        self.assertEqual(r["blocks"][0]["left"], 100)

    def test_ocr_image_resolves_relative_path(self):
        r = vision.ocr("shots/a.png")
        self.assertEqual(r["blocks"][0]["text"], "取消")
        # 相对路径按 HOME 解析（与 fileops 同一约定）
        self.assertEqual(self.calls[0],
                         ("ocrImage", os.path.join(os.environ["HOME"], "shots", "a.png")))

    def test_ocr_failure_returns_none(self):
        class BrokenVision:
            def ocrScreen(self):
                return None

            def ocrImage(self, path):
                return "not json"

        self._b.set_bridge(types.SimpleNamespace(vision=BrokenVision()))
        self.assertIsNone(vision.ocr())
        self.assertIsNone(vision.ocr("x.png"))

    def test_find_text_centers_and_miss(self):
        hits = vision.find_text("登录")
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0]["center_x"], 200)
        self.assertEqual(hits[0]["center_y"], 230)
        self.assertEqual(hits[0]["box"], [100, 200, 300, 260])
        self.assertEqual(vision.find_text("不存在"), [])

    def test_click_text_taps_block_center(self):
        self.assertTrue(vision.click_text("微信"))  # 子串匹配「微信扫码」块
        self.assertEqual(self.taps, [(500, 230)])
        self.assertFalse(vision.click_text("微信", index=5))   # 越界
        self.assertFalse(vision.click_text("不存在"))           # 无匹配
        self.assertEqual(len(self.taps), 1)

    def test_find_image_passes_region_and_parses(self):
        r = vision.find_image("tpl/btn.png", threshold=0.9, region=[0, 0, 500, 1000])
        self.assertTrue(r["found"])
        self.assertEqual((r["x"], r["y"]), (555, 666))
        self.assertAlmostEqual(r["score"], 0.93)
        self.assertEqual(self.calls[0], (
            "findTemplate", os.path.join(os.environ["HOME"], "tpl", "btn.png"), 0.9, 0, 0, 500, 1000))

    def test_find_image_no_region_defaults_full_screen(self):
        vision.find_image("tpl/btn.png")
        self.assertEqual(self.calls[0][3:], (0, 0, 0, 0))  # 全 0 = 整屏
        self.assertAlmostEqual(self.calls[0][2], 0.85)     # 默认阈值

    def test_find_image_bridge_failure_not_found(self):
        class BrokenVision:
            def findTemplate(self, *a):
                return None

        self._b.set_bridge(types.SimpleNamespace(vision=BrokenVision()))
        r = vision.find_image("x.png")
        self.assertEqual(r, {"found": False, "x": 0, "y": 0, "score": 0.0})

    def test_click_image_hit_and_miss(self):
        self.assertTrue(vision.click_image("tpl/btn.png"))
        self.assertEqual(self.taps, [(555, 666)])

        class MissVision:
            def findTemplate(self, *a):
                return '{"found":false,"x":0,"y":0,"score":0.4}'

        self._b.set_bridge(types.SimpleNamespace(vision=MissVision()))
        self.assertFalse(vision.click_image("tpl/btn.png"))
        self.assertEqual(len(self.taps), 1)  # 未命中不再点


if __name__ == "__main__":
    unittest.main()
