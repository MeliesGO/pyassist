# long-run
# vdb_probe.py v3 —— agent 空间写入探针：定位 zvec upsert:8 的精确边界
import json
import time

import pyassist
from pyassist import vdb

R = {"ts": time.time()}


def _save():
    with open("vdb_probe_result.json", "w", encoding="utf-8") as f:
        json.dump(R, f, ensure_ascii=False, indent=1)


def try_write(name, **kw):
    t0 = time.time()
    try:
        r = vdb.remember("探针：取件码 735021 的测试内容", kind="screen", **kw)
        R[name] = {"ok": r.get("ok") if isinstance(r, dict) else str(r)[:60],
                   "rejected": r.get("rejected_quota") if isinstance(r, dict) else None,
                   "sec": round(time.time() - t0, 1)}
    except Exception as e:
        R[name] = {"error": str(e)[:90], "sec": round(time.time() - t0, 1)}
    _save()


def try_recall(name, **kw):
    t0 = time.time()
    try:
        r = vdb.recall("取件码", **kw)
        n = len(r) if isinstance(r, list) else -1
        R[name] = {"ok": True, "hits": n, "sec": round(time.time() - t0, 1)}
    except Exception as e:
        R[name] = {"error": str(e)[:90]}
    _save()


try_write("brand_new_space", space="zz_probe_new_1", pk="p1")
try_write("agent_with_pk", space="agent", pk="probe_v3_1")
try_write("agent_no_pk", space="agent")
try_write("timemachine_again", space="shared:timemachine", pk="probe_v3_2")
try_recall("agent_recall", space="agent", topk=3)
try:
    r = vdb.scan(space="agent", limit=3)
    R["agent_scan"] = {"ok": True, "n": len(r)}
except Exception as e:
    R["agent_scan"] = {"error": str(e)[:90]}
_save()
print("[probe3] " + json.dumps(R, ensure_ascii=False)[:500])
