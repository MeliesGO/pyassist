# pyext/timemachine.py —— 个人时光机索引器（internal:timemachine 通道，Kotlin Worker 定期调起）。
# 调用方向：Kotlin Worker → ExecutionBus "internal:timemachine" → runner.run_internal → 本模块 main()。
#
# 数据流：dspace「screen」空间的原始采集行（无障碍屏幕文本，data={"pkg","text","hash"}，ts 毫秒）
#   → 游标增量读取（entries.id > 上次处理位；游标落 $HOME/timemachine_state.json 键 timemachine_cursor）
#   → 同 pkg 且与上一条间隔 ≤5 分钟的连续行合并为一个文档（ts_start/ts_end 取首尾）
#   → 合并文本按 ≤500 字符切块（切口尽量落换行/句号）
#   → vdb.remember 写入向量空间 shared:timemachine（kind="screen"，
#     pk="tm_<yyyyMMdd>_<md5前16>"（md5 取 块文本+pkg+ts_start），meta={"pkg","ts_start","ts_end"}）。
# 保留期双裁（默认 14 天）：dspace 侧 dspace.delete(before) 删超龄原始行；vdb 侧按 pk 的
#   tm_<yyyyMMdd>_ 日期前缀删超龄条目（同 memdistill obs_ 前缀按龄删除手法）。
# 检索走 agent 工具 timemachine_search（agent.py），本模块只索引不检索。
# 全程 print 摘要行；异常逐段降级不炸调度（游标停在最后完整文档，下轮续跑；pk 稳定，重跑=原地覆盖）。
import hashlib
import json
import os
import re
import time

from pyassist import vdb

from . import dspace

SPACE = "shared:timemachine"           # 向量空间（首次语义写入自动钉 embedding 后端绑定，查询同绑）
KIND = "screen"                        # vdb 条目分类
DSPACE_SPACE = "screen"                # dspace 原始采集空间
AGENT_SPACE = "agent"                  # agent 私有空间（飞轮 P3：高价值块补写一份，任务融合召回可达）
KEEP_DAYS = 14                         # 保留期（dspace/vdb 双裁共同基准）
GAP_MS = 5 * 60 * 1000                 # 合并窗口：同 pkg 连续行间隔 ≤5 分钟归一个文档
CHUNK_CHARS = 500                      # 切块上限（vdb.remember 本身也截 500，对齐）
QUOTA_MAX = 5000                       # 空间配额（evict_lru：超限淘汰最久未命中且最旧的）
_BATCH_LIMIT = 5000                    # 单次运行最多处理的原始行数（与 dspace 扫描上限对齐，剩余下轮续）
_STATE_FILE = "timemachine_state.json"  # $HOME 下的小状态文件（落盘惯例同 memdistill 备份/dstore）
_CURSOR_KEY = "timemachine_cursor"     # 游标键名：已处理到的 entries.id

# ─── 飞轮 P3：高价值块判定（纯函数，可测）───
# 含金额/日期时间/单号/取件码等事实要素的屏幕块 → 补写进 agent 私有空间
#（shared:timemachine 只有 timemachine_search 按需查；agent 空间进任务融合召回，问「看过那个地址」能召回）
_HV_MONEY_RE = re.compile(r"[¥￥]\s*\d|\d[\d,\.]*\s*元")
_HV_DATETIME_RE = re.compile(
    r"\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?|\d{1,2}[点:：]\d{2}|(?:明天|后天|下周?)[上下]?午|周[一二三四五六日天]"
)
_HV_WORDS = ("取件码", "单号", "订单号", "快递", "航班", "车次", "会议", "面试", "预约", "地址", "账号")


def high_value(text):
    """屏幕块高价值判定（纯函数）：含金额/日期时间/事实关键词 → True。"""
    t = text or ""
    return bool(_HV_MONEY_RE.search(t) or _HV_DATETIME_RE.search(t)
                or any(w in t for w in _HV_WORDS))


# ─── 纯函数（宿主单测直调，无桥依赖） ───

def _merge_docs(rows, gap_ms=GAP_MS):
    """连续行合并（纯函数）：rows=[{"id","ts","pkg","text"}] 按 id 升序；
    同 pkg 且与上一条间隔 ≤gap_ms 的行并入当前文档（text 换行拼接），否则开新文档。
    空文本行跳过不断链；ts 倒序（负间隔）视为断链。返回 [{"pkg","text","ts_start","ts_end","last_id"}]。"""
    docs = []
    cur = None
    for r in rows:
        text = (r.get("text") or "").strip()
        if not text:
            continue  # 空文本行不参与合并（游标随后续文档照常越过）
        pkg = str(r.get("pkg") or "")
        ts = int(r.get("ts") or 0)
        if cur is not None and cur["pkg"] == pkg and 0 <= ts - cur["ts_end"] <= gap_ms:
            cur["text"] += "\n" + text
            cur["ts_end"] = ts
            cur["last_id"] = int(r.get("id") or cur["last_id"])
        else:
            cur = {"pkg": pkg, "text": text, "ts_start": ts, "ts_end": ts,
                   "last_id": int(r.get("id") or 0)}
            docs.append(cur)
    return docs


def _chunk_text(text, limit=CHUNK_CHARS):
    """长文本切块（纯函数）：每块 ≤limit 字符；切口尽量落换行（换行符自身丢弃）或句号
    （。留在块尾）；窗口内切口太靠前（<limit//2，防碎块）或没有切口就硬切。空文本返回 []。"""
    rest = (text or "").strip()
    out = []
    while len(rest) > limit:
        window = rest[:limit]
        cut = window.rfind("\n")        # 换行优先：块不含换行符
        if cut < limit // 2:
            cut = window.rfind("。") + 1  # 句号次之：句号留在块尾（找不到 → 0，落入硬切）
        if cut < limit // 2:
            cut = limit                 # 无合适切口：硬切
        piece = rest[:cut].strip()
        if piece:
            out.append(piece)
        rest = rest[cut:].lstrip("\n")
    tail = rest.strip()
    if tail:
        out.append(tail)
    return out


def _pk(chunk, pkg, ts_start):
    """条目主键（纯函数）：tm_<yyyyMMdd>_<md5前16>；日期取 ts_start 本地日（保留期按此前缀裁），
    md5 取 块文本+pkg+ts_start（同块重跑同 pk——游标回退/重跑均原地覆盖，不膨胀）。"""
    day = time.strftime("%Y%m%d", time.localtime(int(ts_start) / 1000.0))
    h = hashlib.md5((chunk + pkg + str(int(ts_start))).encode("utf-8")).hexdigest()[:16]
    return "tm_%s_%s" % (day, h)


def _expired_pks(entries, now, keep_days=KEEP_DAYS):
    """超龄条目 pk（纯函数）：pk 的 tm_<yyyyMMdd>_ 日期前缀早于保留期 cutoff 的条目
    （日期序=字符串序，同 memdistill._obs_pks_expired 手法；非 tm_<日期>_ 形态不动）。
    now 秒级 epoch。"""
    cutoff = time.strftime("%Y%m%d", time.localtime(now - keep_days * 86400))
    out = []
    for e in entries:
        pk = str(e.get("pk") or "")
        m = re.match(r"^tm_(\d{8})_", pk)
        if m and m.group(1) < cutoff:
            out.append(pk)
    return out


# ─── 游标（$HOME 小文件；tmp+replace 原子写，同 dstore._save 惯例） ───

def _state_path():
    return os.path.join(os.environ.get("HOME", "."), _STATE_FILE)


def _cursor_get():
    """上次处理到的 entries.id（无状态文件/损坏 → 0 = 从头索引）。"""
    try:
        with open(_state_path(), encoding="utf-8") as f:
            return int(json.load(f).get(_CURSOR_KEY) or 0)
    except Exception:
        return 0


def _cursor_set(last_id):
    """推进游标（原子落盘；失败只记日志——下轮重索引，pk 幂等无害）。"""
    try:
        tmp = _state_path() + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({_CURSOR_KEY: int(last_id)}, f)
        os.replace(tmp, _state_path())
    except Exception as e:
        print("[timemachine] 游标落盘失败（下轮重索引，幂等无害）: %s" % e)


# ─── 副作用步骤（桥/库；异常各自就地处理） ───

def _fetch_rows(after_id, limit=_BATCH_LIMIT):
    """读「screen」空间 id > after_id 的新行（id 升序），返回 [{"id","ts","pkg","text"}]。
    dspace.query 不返回行 id，游标语义只能直读 entries 表（同包同库，表结构契约固定）。"""
    conn = dspace._db()
    try:
        out = []
        for rid, ts, data_json in conn.execute(
                "SELECT id, ts, data FROM entries WHERE space = ? AND id > ? ORDER BY id ASC LIMIT ?",
                (DSPACE_SPACE, int(after_id), int(limit))):
            try:
                data = json.loads(data_json)
            except Exception:
                continue
            if not isinstance(data, dict):
                continue
            out.append({"id": int(rid), "ts": int(ts),
                        "pkg": str(data.get("pkg") or ""), "text": str(data.get("text") or "")})
        return out
    finally:
        conn.close()


# agent 空间写熔断（run 级）：P3 真机事故——agent 空间绑定缺失/后端异常时逐块失败
# （17 次 × 每次绑定探测+嵌入重试）把 15 分钟索引拖到 300s 超时。改为每轮只探一次：
# 第一个高价值块写失败 → 本轮剩余块跳过 agent 补写（主索引不受影响），下轮再探。
_AGENT_COPY_STATE = {"ok": True, "fail": None}


def _index_rows():
    """索引主段：游标增量行 → 合并文档 → 切块写 vdb。逐文档推进游标（文档全部块写完才越过，
    中途异常下轮从最后完整文档续跑）。返回写入块数。异常上抛（调用方记日志，游标停住）。"""
    _AGENT_COPY_STATE["ok"] = True
    _AGENT_COPY_STATE["fail"] = None
    rows = _fetch_rows(_cursor_get())
    if not rows:
        return 0
    docs = _merge_docs(rows)
    if not docs:
        _cursor_set(rows[-1]["id"])  # 全空/无可索引文本的批次：越过防饿死后续新行
        return 0
    written = 0
    for doc in docs:
        meta = {"pkg": doc["pkg"], "ts_start": doc["ts_start"], "ts_end": doc["ts_end"]}
        for chunk in _chunk_text(doc["text"]):
            vdb.remember(chunk, kind=KIND, meta=meta, space=SPACE,
                         pk=_pk(chunk, doc["pkg"], doc["ts_start"]))
            written += 1
            # 飞轮 P3 感知→记忆：高价值块（金额/日期时间/单号等事实要素）补写私有记忆——
            # 走 memdb（D4 召回通道每条指令注入；真机验证可用）。曾用 vdb.remember(space=agent)：
            # 真机实证 VectorDbApi 的 agent 空间 upsert 全败（zvec INTERNAL_ERROR 8，待向量记忆页
            # 重建修复），且逐块失败把索引拖到超时——故本写法弃用，并保留 run 级熔断兜底。
            if high_value(chunk) and _AGENT_COPY_STATE["ok"]:
                try:
                    from pyext import memdb
                    r = memdb.db().remember("screen_hv", chunk[:500],
                                            meta={"pkg": doc["pkg"], "via": "timemachine"})
                    if not (isinstance(r, dict) and r.get("ok")):
                        raise RuntimeError(str((r or {}).get("error") or "remember 失败"))
                except Exception as e:
                    _AGENT_COPY_STATE["ok"] = False
                    _AGENT_COPY_STATE["fail"] = str(e)[:120]
                    print("[timemachine] 高价值块入私有记忆本轮熔断（下轮再探）: %s" % _AGENT_COPY_STATE["fail"])
        _cursor_set(doc["last_id"])
    return written


def _trim(now=None):
    """保留期双裁（各自 best-effort）：dspace 删超龄原始行 + vdb 按 tm_ 日期前缀删超龄条目。
    返回 (dspace删数, vdb删数)。"""
    now = now or time.time()
    d_del = v_del = 0
    try:
        d_del = dspace.delete(DSPACE_SPACE, before="-%dd" % KEEP_DAYS)
    except Exception as e:
        print("[timemachine] dspace 超龄清理失败（忽略）: %s" % e)
    try:
        # 配额 5000=引擎扫描天花板，一次拿全；超龄方向单调，极端漏网下轮补裁
        entries = vdb.scan(space=SPACE, kind=KIND, limit=5000)
        pks = _expired_pks(entries, now)
        if pks:
            v_del = vdb.forget(pks, space=SPACE)
    except Exception as e:
        print("[timemachine] vdb 超龄清理失败（忽略）: %s" % e)
    return d_del, v_del


# ─── 主流程 ───

def main():
    """internal:timemachine 入口（runner.run_internal 调用）：配额 → 索引 → 双裁 → 摘要。
    逐段 try 降级：vdb 不可用只跳过索引段，dspace 双裁仍照常（原始行不因此无限膨胀）。"""
    indexed = 0
    if not vdb.available():
        print("[timemachine] vdb 不可用（非 arm64/被禁用），跳过索引段")
    else:
        try:
            try:
                vdb.set_quota(SPACE, QUOTA_MAX, "evict_lru")  # 幂等：每次运行重配无害（配额丢失自愈）
            except Exception as e:
                print("[timemachine] 配额配置失败（忽略，继续索引）: %s" % e)
            indexed = _index_rows()
        except Exception as e:
            print("[timemachine] 索引段异常（游标停在最后完整文档，下轮续跑）: %s" % e)
    d_del, v_del = _trim()
    print("[timemachine] 索引 %d 块 / 裁 %d 条（dspace %d + vdb %d）"
          % (indexed, d_del + v_del, d_del, v_del))


# ⚠️ 禁止顶层裸调 main()：apiinfo.manifest() 会 import 全部 pyext 模块生成 API 索引，
# 顶层副作用会在 :py 进程冷启动白跑一遍索引（2026-09-14 vdbrebuild 事故先例）。
if __name__ == "__main__":
    main()
