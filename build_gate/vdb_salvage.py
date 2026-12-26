# long-run
# vdb_salvage.py —— 只读抢救：rawScan 损坏的 d512 库，全部条目落盘备份（不写库）
import json
import time

import pyassist
from pyassist import vdb

R = {"ts": time.time()}
_save = lambda: json.dump.dump if False else None


def dump():
    with open("vdb_salvage_result.json", "w", encoding="utf-8") as f:
        json.dump(R, f, ensure_ascii=False, indent=1)


LIB = "zvec_vdb_sem_d512"
try:
    t0 = time.time()
    raw = vdb._v().rawScan(LIB, None, 5000)
    entries = json.loads(raw) if raw else []
    R["scan_ok"] = True
    R["total"] = len(entries)
    R["spaces"] = {}
    for e in entries:
        sp = e.get("space") or "?"
        R["spaces"][sp] = R["spaces"].get(sp, 0) + 1
    # 备份全部条目（pk/space/kind/content/meta）
    with open("vdb_d512_backup.json", "w", encoding="utf-8") as f:
        json.dump(entries, f, ensure_ascii=False)
    R["sec"] = round(time.time() - t0, 1)
except Exception as e:
    R["scan_ok"] = False
    R["error"] = str(e)[:200]
dump()
print("[salvage] " + json.dumps({k: R[k] for k in ("scan_ok", "total", "error") if k in R}, ensure_ascii=False))
