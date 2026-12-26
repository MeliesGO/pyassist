# test_embedder_local.py —— pyext/embedder 本地后端（upy worker bge）路由用例。
# 覆盖：backend 键路由（cloud|local|auto）、local 成功（512 维）/local 失败回落 cloud/
# auto 语义（无模型走云端、本地优先）/local 无云端回落哈希/32 条分批/enabled/dims 语义。
# 打桩：pyext.upy.call_func（不起真 worker）、pyext.store.get（控 backend 键）、
# urllib.request.urlopen（云端）；local_ready 靠 HOME 下造模型文件（文件级探测）。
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
MODEL_REL = os.path.join("ubuntu", "rootfs", "root", "models", "bge-small-zh-v1.5", "model.onnx")


def _write_cfg(c):
    statestore.put_json("embedding_config", c)
    embedder.reload()


def _make_model():
    p = os.path.join(os.environ["HOME"], MODEL_REL)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "wb") as f:
        f.write(b"onnx")


def _backend(value):
    return mock.patch("pyext.store.get", side_effect=lambda k, d=None: value if k == "embedding_backend" else d)


class _FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def _cloud_ok(dims=4):
    def _open(req, timeout=None):
        n = len(json.loads(req.data.decode())["input"])
        return _FakeResp(json.dumps({"data": [
            {"index": i, "embedding": [float(i)] * dims} for i in range(n)]}).encode())
    return _open


def _local_ok(dim=512):
    def _call(func, timeout=30, base=None, **params):
        return {"ok": True, "result": [[0.5] * dim for _ in params["texts"]]}
    return _call


class TestEmbedderLocal(unittest.TestCase):
    def _clean(self):
        home = os.environ["HOME"]
        for rel in ("embedding_config.json", "vdb_space_bind.json", MODEL_REL):
            p = os.path.join(home, rel)
            if os.path.exists(p):
                os.remove(p)
        statestore.put_json("embedding_config", {})
        statestore.put_json("vdb_space_bind", {"version": 1, "libs": {}, "spaces": {}})
        embedder.reload()

    def setUp(self):
        self._clean()

    def tearDown(self):
        self._clean()   # HOME 是进程级共享（各测试模块 mkdtemp 后者覆盖），模型文件必须随用例清掉

    # ─── backend() / local_ready() / enabled() / dims() ───

    def test_backend_default_and_invalid_falls_back_auto(self):
        with _backend("auto"):
            self.assertEqual("auto", embedder.backend())
        with _backend("weird"):
            self.assertEqual("auto", embedder.backend())
        with _backend("local"):
            self.assertEqual("local", embedder.backend())

    def test_local_ready_file_probe(self):
        self.assertFalse(embedder.local_ready())
        _make_model()
        self.assertTrue(embedder.local_ready())

    def test_enabled_and_dims_semantics(self):
        _write_cfg(CFG)
        with _backend("cloud"):
            self.assertTrue(embedder.enabled())      # 云端配置完整
            self.assertEqual(4, embedder.dims())
        with _backend("local"):
            self.assertFalse(embedder.enabled())     # 模型未装 → local 不算就绪
            _make_model()
            self.assertTrue(embedder.enabled())
            self.assertEqual(512, embedder.dims())
        with _backend("auto"):
            self.assertTrue(embedder.enabled())      # 模型在（上个分支造的）→ 本地优先
            self.assertEqual(512, embedder.dims())

    def test_enabled_auto_cloud_only(self):
        _write_cfg(CFG)
        with _backend("auto"):
            self.assertTrue(embedder.enabled())      # 无模型但云端配置完整
            self.assertEqual(4, embedder.dims())

    # ─── embed_batch 路由 ───

    def test_local_success_512_dims(self):
        _make_model()
        with _backend("local"), mock.patch("pyext.upy.call_func", side_effect=_local_ok()) as m:
            out = embedder.embed("你好", space="shared:x")
        self.assertEqual(512, len(out))
        self.assertEqual(1, m.call_count)
        _, kwargs = m.call_args
        self.assertEqual("embed", m.call_args[0][0])
        self.assertEqual(["你好"], kwargs["texts"])

    def test_local_batch_chunks_32(self):
        _make_model()
        sizes = []

        def rec(func, timeout=30, base=None, **params):
            sizes.append(len(params["texts"]))
            return {"ok": True, "result": [[0.1] * 512 for _ in params["texts"]]}

        with _backend("local"), mock.patch("pyext.upy.call_func", side_effect=rec):
            out = embedder.embed_batch(["t%d" % i for i in range(70)], space="webapp:x")
        self.assertEqual([32, 32, 6], sizes)         # 32 条/次（worker 上限 64 留余量）
        self.assertEqual(70, len(out))

    def test_local_failure_falls_back_cloud(self):
        _make_model()
        _write_cfg(CFG)
        with _backend("auto"), \
                mock.patch("pyext.upy.call_func", return_value={"ok": False, "error": "模型未下载"}), \
                mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            out = embedder.embed("政策文本", space="shared:exam")
        self.assertEqual(4, len(out))                # 本地失败 → 云端 4 维

    def test_local_failure_no_cloud_falls_back_hash(self):
        _make_model()
        with _backend("local"), \
                mock.patch("pyext.upy.call_func", return_value=None):   # worker 无响应
            out = embedder.embed("断网文本", space="webapp:x")
        self.assertEqual(list(hash_embed("断网文本")), out)

    def test_auto_without_model_goes_cloud(self):
        _write_cfg(CFG)
        with _backend("auto"), \
                mock.patch("pyext.upy.call_func", side_effect=AssertionError("无模型不应触本地")), \
                mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            out = embedder.embed("x", space="webapp:x")
        self.assertEqual(4, len(out))

    def test_cloud_backend_never_local(self):
        _make_model()
        _write_cfg(CFG)
        with _backend("cloud"), \
                mock.patch("pyext.upy.call_func", side_effect=AssertionError("cloud 后端不应触本地")), \
                mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            out = embedder.embed("x", space="webapp:x")
        self.assertEqual(4, len(out))

    def test_agent_space_never_local_nor_cloud(self):
        _make_model()
        with _backend("local"), \
                mock.patch("pyext.upy.call_func", side_effect=AssertionError("agent 空间不应触本地")):
            out = embedder.embed("用户偏好咖啡", space="agent")
        self.assertEqual(list(hash_embed("用户偏好咖啡")), out)

    def test_local_bad_response_shape_falls_back(self):
        _make_model()
        _write_cfg(CFG)
        with _backend("local"), \
                mock.patch("pyext.upy.call_func", return_value={"ok": True, "result": [[0.1]]}), \
                mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            # 请求 2 条只回 1 条 → 条数不符 → 回落云端
            out = embedder.embed_batch(["甲", "乙"], space="webapp:x")
        self.assertEqual(2, len(out))
        self.assertEqual(4, len(out[0]))


if __name__ == "__main__":
    unittest.main()
