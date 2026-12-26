# batch_checkpoint.py —— 长任务示例：分批处理 + checkpoint 断点续跑
# 场景：处理量跑不进单次超时上限时，每批结束 checkpoint 一次；被超时终止后系统自动
# 以同一脚本+同一触发源续跑下一段（extras 注入 resume=1/resume_seg=N），从断点继续。
# 协议要点：全部做完必须调 checkpoint_done()（或 checkpoint(None)），否则到 20 段上限置 FAILED。
from pyassist import checkpoint, checkpoint_done, intent_extra, notify, resume_state
import time

TOTAL = 100        # 总任务量（演示：每项 = 一条待处理记录）
BATCH = 10         # 每批处理量（按你的单次超时时长调：保证两批之间一定来得及写 checkpoint）

extras = intent_extra()
seg = int(extras.get("resume_seg", 0) or 0)
state = resume_state() or {"offset": 0, "results": 0}
if seg > 0:
    print("续跑第 %d 段，从 offset=%d 继续" % (seg + 1, state["offset"]))

while state["offset"] < TOTAL:
    # ── 一批真实工作（这里是演示：逐条 sleep；换成你的 gps 轨迹写盘/文件分块/LLM 分段生成）──
    for _ in range(BATCH):
        if state["offset"] >= TOTAL:
            break
        # process_one(state["offset"]) ...
        time.sleep(1)
        state["offset"] += 1
        state["results"] += 1
    checkpoint(state)   # 每批结束立即落断点——超时强杀最多丢一批
    print("进度 %d/%d" % (state["offset"], TOTAL))

checkpoint_done()       # 完成信号：清除断点，此后超时不再续跑
notify("批处理完成", "共处理 %d 项（%d 段跑完）" % (state["results"], seg + 1), id=3006)
