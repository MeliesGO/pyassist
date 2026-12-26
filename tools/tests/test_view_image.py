# test_view_image.py —— view_image 看图工具守卫：路径安全（越界拒绝）/格式白名单/存在性/
# 大小上限/正常判图（mock 视觉配置）。
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import agent, workspace  # noqa: E402


class TestViewImage(unittest.TestCase):
    def setUp(self):
        import tempfile
        self._tmp = tempfile.mkdtemp(prefix="pyassist_viewimg_")
        os.makedirs(os.path.join(self._tmp, "shared", "inbox"), exist_ok=True)
        self.root = self._tmp
        # 全程把工作区根指到临时目录（HOME 污染纪律：存取对称恢复）
        self._orig_ws_root = workspace.ws_root
        workspace.ws_root = self._ws_root

    def tearDown(self):
        import shutil
        workspace.ws_root = self._orig_ws_root
        shutil.rmtree(self._tmp, ignore_errors=True)

    def _ws_root(self):
        return self.root

    def _img(self, rel, data=b"\xff\xd8\xff\xe0fakejpg"):
        p = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "wb") as f:
            f.write(data)
        return p

    def test_path_required_and_not_found(self):
        r = agent._ti_view_image({"path": ""})
        self.assertFalse(r["ok"])
        r = agent._ti_view_image({"path": os.path.join(self.root, "nope.jpg")})
        self.assertFalse(r["ok"])
        self.assertIn("不存在", r["error"])

    def test_outside_workspace_rejected(self):
        # 绝对路径在工作区外 → 路径越界（防借看图读任意文件）
        r = agent._ti_view_image({"path": "/etc/hostname.jpg"})
        self.assertFalse(r["ok"])
        self.assertIn("越界", r["error"])

    def test_non_image_extension_rejected(self):
        p = self._img("shared/inbox/evil.sh", data=b"#!/bin/sh\n")
        r = agent._ti_view_image({"path": p})
        self.assertFalse(r["ok"])
        self.assertIn("不是图片", r["error"])

    def test_workspace_relative_path_ok(self):
        p = self._img("shared/inbox/a.png", data=b"\x89PNG fake")
        # 相对路径按工作区根解析（setUp 已把 ws_root patch 到临时目录）
        r = agent._ti_view_image({"path": "shared/inbox/a.png"})
        # 视觉模型未配置 → 调用失败；但路径校验必须已通过（错误里没有「越界/不存在」）
        self.assertFalse(r["ok"])
        self.assertNotIn("越界", r.get("error", ""))
        self.assertNotIn("不存在", r.get("error", ""))

    def test_oversize_rejected(self):
        p = self._img("shared/inbox/big.jpg", data=b"x" * (8 * 1024 * 1024 + 1))
        r = agent._ti_view_image({"path": p})
        self.assertFalse(r["ok"])
        self.assertIn("过大", r["error"])


if __name__ == "__main__":
    unittest.main()
