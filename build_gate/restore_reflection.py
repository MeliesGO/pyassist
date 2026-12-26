# long-run
# restore_reflection.py —— 抢救出的反思历史归档进 memdb（私有记忆）
import json
import pyassist
from pyext import memdb
hist = json.load(open("reflection_history.json", encoding="utf-8"))
n = 0
for h in hist:
    r = memdb.db().remember("reflection_archive",
                            "反思归档 %s：%s" % (h["text"][:0], h["text"][:300]) if h["text"] else h["text"],
                            meta={"log_id": h["log_id"], "via": "salvage"})
    if isinstance(r, dict) and r.get("ok"):
        n += 1
print("[restore] 归档 %d/%d" % (n, len(hist)))
json.dump({"restored": n}, open("restore_result.json", "w", encoding="utf-8"))
