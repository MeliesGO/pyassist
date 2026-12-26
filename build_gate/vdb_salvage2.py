# long-run
# vdb_salvage2.py —— 只读抢救主库 zvec_vdb（256 维，agent/脚本空间所在）
import json
import time

import pyassist
from pyassist import vdb

R = {"ts": time.time()}
LIB = "zvec_vdb"
try:
    raw = vdb._v().rawScan(LIB, None, 50000)
    entries = json.loads(raw) if raw else []
    R["total"] = len(entries)
    R["spaces"] = {}
    for e in entries:
        sp = e.get("space") or "?"
        R["spaces"][sp] = R["spaces"].get(sp, 0) + 1
    with open("vdb_main_backup.json", "w", encoding="utf-8") as f:
        json.dump(entries, f, ensure_ascii=False)
    R["backup"] = "vdb_main_backup.json"
except Exception as e:
    R["error"] = str(e)[:200]
with open("vdb_salvage2_result.json", "w", encoding="utf-8") as f:
    json.dump(R, f, ensure_ascii=False, indent=1)
print("[salvage2] " + json.dumps({k: R[k] for k in ("total", "error") if k in R}, ensure_ascii=False))
