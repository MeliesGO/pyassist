# test_embedder.py —— pyext/embedder 嵌入路由用例（P4）。
# 覆盖：空间路由（webapp:/shared: 走云端、agent/script: 永远哈希）、未配置回退、
# 云端失败回退哈希、批量响应对齐（data 乱序按 index 重排）、维度一致性。
import io
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import embedder, statestore  # noqa: E402
from pyext.memdb import _embed as hash_embed  # noqa: E402

CFG = {"enabled": True, "url": "http://x.test/v1", "key": "k", "model": "emb-test", "dims": 4}


def _write_cfg(c):
    statestore.put_json("embedding_config", c)
    embedder.reload()


def _fake_response(vecs):
    """构造 /embeddings 乱序响应（data 按 index 逆序，验证对齐）。"""
    data = [{"index": i, "embedding": v} for i, v in enumerate(vecs)][::-1]
    return io.BytesIO(json.dumps({"data": data}).encode("utf-8"))


class _FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def _urlopen_returning(vecs):
    def _open(req, timeout=None):
        return _FakeResp(json.dumps({"data": [
            {"index": i, "embedding": v} for i, v in enumerate(vecs)][::-1]}).encode("utf-8"))
    return _open


class TestEmbedder(unittest.TestCase):
    def setUp(self):
        for f in ("embedding_config.json", "vdb_space_bind.json"):
            p = os.path.join(os.environ["HOME"], f)
            if os.path.exists(p):
                os.remove(p)
        statestore.put_json("embedding_config", {})
        statestore.put_json("vdb_space_bind", {"version": 1, "libs": {}, "spaces": {}})
        embedder.reload()

    def test_disabled_without_config(self):
        self.assertFalse(embedder.enabled())
        out = embedder.embed("测试文本", space="webapp:x")
        self.assertEqual(256, len(out))  # 未配置 → 哈希 256 维

    def test_routing_semantic_space_uses_cloud(self):
        _write_cfg(CFG)
        with mock.patch("urllib.request.urlopen", side_effect=_urlopen_returning([[0.1, 0.2, 0.3, 0.4]])):
            out = embedder.embed("政策文本", space="shared:exam")
        self.assertEqual([0.1, 0.2, 0.3, 0.4], out)

    def test_agent_space_never_cloud(self):
        _write_cfg(CFG)
        with mock.patch("urllib.request.urlopen", side_effect=AssertionError("agent 空间不应发云端请求")):
            out = embedder.embed("用户偏好咖啡", space="agent")
        self.assertEqual(256, len(out))
        self.assertEqual(list(hash_embed("用户偏好咖啡")), out)

    def test_cloud_failure_falls_back_hash(self):
        _write_cfg(CFG)
        with mock.patch("urllib.request.urlopen", side_effect=OSError("offline")):
            out = embedder.embed("断网文本", space="webapp:x")
        self.assertEqual(list(hash_embed("断网文本")), out)

    def test_batch_alignment_by_index(self):
        _write_cfg(CFG)
        vecs = [[1.0, 0, 0, 0], [0, 1.0, 0, 0], [0, 0, 1.0, 0]]
        with mock.patch("urllib.request.urlopen", side_effect=_urlopen_returning(vecs)):
            out = embedder.embed_batch(["甲", "乙", "丙"], space="webapp:x")
        self.assertEqual(vecs, out)  # 乱序响应按 index 重排对齐输入

    def test_batch_hash_preserves_order(self):
        out = embedder.embed_batch(["甲", "乙"], space="script:3")
        self.assertEqual(list(hash_embed("甲")), out[0])
        self.assertEqual(list(hash_embed("乙")), out[1])

    def test_batch_chunks_25_per_call(self):
        """30 条分 3 次调用（10+10+10，端点批量上限最保守口径），结果按序对齐。"""
        _write_cfg(CFG)
        calls = []

        def fake_open(req, timeout=None):
            body = json.loads(req.data.decode("utf-8"))
            calls.append(len(body["input"]))
            n = len(body["input"])
            return _FakeResp(json.dumps({"data": [
                {"index": i, "embedding": [float(i), 0.0, 0.0, 0.0]} for i in range(n)]
            }).encode("utf-8"))

        with mock.patch("urllib.request.urlopen", side_effect=fake_open):
            out = embedder.embed_batch(["t%d" % i for i in range(30)], space="shared:x")
        self.assertEqual([10, 10, 10], calls)
        self.assertEqual(30, len(out))
        self.assertEqual([0.0, 0.0, 0.0, 0.0], out[0])  # 第二批 index 从 0 重计，对齐正确

    def test_full_endpoint_url_not_doubled(self):
        """url 填到 /embeddings 结尾时不重复拼接。"""
        _write_cfg(dict(CFG, url="http://x.test/v1/embeddings"))
        seen = []

        def fake_open(req, timeout=None):
            seen.append(req.full_url)
            return _FakeResp(json.dumps({"data": [{"index": 0, "embedding": [1.0, 0, 0, 0]}]}).encode())

        with mock.patch("urllib.request.urlopen", side_effect=fake_open):
            embedder.embed("x", space="webapp:x")
        self.assertEqual(["http://x.test/v1/embeddings"], seen)


if __name__ == "__main__":
    unittest.main()
