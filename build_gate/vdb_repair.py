# long-run
# vdb_repair.py —— 从备份重灌 417 条进全新 d512 库（逐条 vdb.remember，含重嵌入）
import json
import time

import pyassist
from pyassist import vdb

R = {"ts": time.time(), "ok": 0, "fail": 0, "errors": []}
src = json.load(open("vdb_d512_backup.json", encoding="utf-8"))
R["source"] = len(src)
t0 = time.time()
for i, e in enumerate(src):
    try:
        r = vdb.remember(str(e.get("content") or "")[:500],
                         kind=str(e.get("kind") or "knowledge"),
                         meta=e.get("meta"),
                         space=str(e.get("space") or "shared:timemachine"),
                         pk=str(e.get("pk") or ""))
        if isinstance(r, dict) and r.get("ok"):
            R["ok"] += 1
        else:
            R["fail"] += 1
            if len(R["errors"]) < 5:
                R["errors"].append(str((r or {}).get("error"))[:80])
    except Exception as ex:
        R["fail"] += 1
        if len(R["errors"]) < 5:
            R["errors"].append(str(ex)[:80])
    if i % 100 == 99:
        R["progress"] = i + 1
        R["sec"] = round(time.time() - t0, 1)
        with open("vdb_repair_progress.json", "w", encoding="utf-8") as f:
            json.dump(R, f, ensure_ascii=False)
R["sec"] = round(time.time() - t0, 1)
with open("vdb_repair_result.json", "w", encoding="utf-8") as f:
    json.dump(R, f, ensure_ascii=False, indent=1)
print("[repair] 重灌完成：ok %d / fail %d（%.1fs）" % (R["ok"], R["fail"], R["sec"]))
