# test_ipc_envelope.py —— 执行域 IPC 最小契约（Phase 0 脚手架）Python 侧消费。
# 契约事实源：contracts/ipc_execution.v1.json；共享向量：tools/tests/vectors/ipc_execution.json；
# Kotlin 侧 IpcEnvelopeTest 同文件对拍。改动 schema 必须同步契约/向量/双端代码与本用例。
import json
import os
import sys
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
CONTRACT = os.path.join(ROOT, "contracts", "ipc_execution.v1.json")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "ipc_execution.json")
KOTLIN = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                      "engine", "ipc", "IpcEnvelope.kt")
PY_SRC = os.path.join(ROOT, "app", "src", "main", "python")

sys.path.insert(0, os.path.abspath(PY_SRC))


class TestIpcEnvelopeContract(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        with open(CONTRACT, encoding="utf-8") as f:
            cls.contract = json.load(f)
        with open(VECTORS, encoding="utf-8") as f:
            cls.vectors = json.load(f)
        from pyassist import ipc
        cls.ipc = ipc

    def test_module_constants_match_contract(self):
        c = self.contract
        ipc = self.ipc
        self.assertEqual(c["protocol"], ipc.PROTOCOL)
        self.assertEqual(c["version"], ipc.VERSION)
        self.assertEqual(c["domain"], ipc.DOMAIN)
        self.assertEqual(c["envelope_fields"], ipc.ENVELOPE_FIELDS)
        self.assertEqual(list(c["types"].keys()), ipc.TYPES)
        self.assertEqual(c["output_streams"], ipc.OUTPUT_STREAMS)
        self.assertEqual(c["status_values"], ipc.STATUS_VALUES)
        for msg_type, schema in c["types"].items():
            required, optional = ipc.SCHEMAS[msg_type]
            self.assertEqual(schema["payload_required"], required, msg_type)
            self.assertEqual(schema["payload_optional"], optional, msg_type)

    def test_valid_vectors_roundtrip(self):
        ipc = self.ipc
        for case in self.vectors["valid"]:
            env = case["envelope"]
            parsed = ipc.parse_envelope(json.dumps(env, ensure_ascii=False))
            self.assertEqual(env, parsed)
            self.assertEqual(case["expect_type"], parsed["type"])
            self.assertEqual(case["expect_correlation_id"], parsed["correlationId"])
            encoded = ipc.encode_envelope(parsed)
            self.assertEqual(parsed, ipc.parse_envelope(encoded.encode("utf-8")))

    def test_invalid_vectors_rejected(self):
        ipc = self.ipc
        for case in self.vectors["invalid"]:
            with self.assertRaises(ipc.IpcValidationError, msg=case["name"]):
                ipc.parse_envelope(json.dumps(case["envelope"], ensure_ascii=False))

    def test_new_envelope_defaults_and_validation(self):
        ipc = self.ipc
        payload = {
            "logId": 9, "scriptId": 3, "scriptPath": "a.py",
            "scriptName": "a.py", "extrasJson": "{}",
        }
        env = ipc.new_envelope("exec-9", ipc.TYPE_START, payload)
        self.assertEqual(ipc.VERSION, env["v"])
        self.assertTrue(env["id"])
        self.assertGreater(env["ts"], 0)
        self.assertEqual(env, ipc.parse_envelope(env))
        with self.assertRaises(ipc.IpcValidationError):
            ipc.new_envelope(" ", ipc.TYPE_START, payload)
        with self.assertRaises(ipc.IpcValidationError):
            ipc.new_envelope("exec-9", ipc.TYPE_START, {"logId": 9})
        with self.assertRaises(ipc.IpcValidationError):
            ipc.parse_envelope("{not json")

    def test_kotlin_mirror_source_tokens(self):
        with open(KOTLIN, encoding="utf-8") as f:
            src = f.read()
        for msg_type in self.contract["types"]:
            self.assertIn('"%s"' % msg_type, src)
        self.assertIn("contracts/ipc_execution.v1.json", src)
        for key in ("correlationId", "payload", "execution.start"):
            self.assertIn(key, src)


if __name__ == "__main__":
    unittest.main()
