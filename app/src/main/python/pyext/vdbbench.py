# pyext/vdbbench.py —— 召回质量基准（internal:vdbbench 通道；管理界面「召回基准」按钮触发）。
# 同语料同查询跑 zvec（ZvecMemoryDB 生产融合逻辑）与 SQLite（MemoryDB 旧引擎）A/B 对比，
# 报告 hit@1/hit@3 命中率；SQLite 侧用独立临时库，不碰真实 agent_memory.db。
# 调用方向：Kotlin（ExecutionBus internal:）→ 本模块 main()；输出全部 print 进行日志/界面收集。
import os
import tempfile

# (kind, content, meta)——覆盖知识/经验/偏好三类与中文同义/近义表达
CORPUS = [
    ("knowledge", "明天早上八点提醒我带伞出门", {}),
    ("knowledge", "每周一早上给老板发周报邮件", {}),
    ("knowledge", "手机充电到百分之八十时提醒我拔充电器", {}),
    ("preference", "用户喜欢美式咖啡不加糖", {}),
    ("preference", "用户晚上十一点后希望手机自动静音", {}),
    ("experience", "创建定时脚本前必须先确认触发器类型", {"completed": True}),
    ("experience", "调用天气接口要加 timeout 否则会卡死", {"completed": True}),
    ("experience", "上次生成面板忘了声明依赖导致白屏", {"completed": False}),
    ("knowledge", "出门前先查天气预报避免淋雨", {}),
    ("knowledge", "睡觉前把手机放到客厅充电", {}),
    ("experience", "安装第三方包要用 pip install 带版本号", {"completed": True}),
    ("preference", "用户喝中药期间不能喝咖啡", {}),
]

# (查询, 期望命中的 content)
QUERIES = [
    ("带伞", "明天早上八点提醒我带伞出门"),
    ("淋雨", "出门前先查天气预报避免淋雨"),
    ("咖啡", "用户喜欢美式咖啡不加糖"),
    ("定时脚本触发器", "创建定时脚本前必须先确认触发器类型"),
    ("充电", "手机充电到百分之八十时提醒我拔充电器"),
    ("静音", "用户晚上十一点后希望手机自动静音"),
    ("周报", "每周一早上给老板发周报邮件"),
    ("pip 版本", "安装第三方包要用 pip install 带版本号"),
]

_BENCH_SPACE = "script:bench"  # 钉死主库（shared: 前缀在云端模式下会路由到语义库，基准不应漂移）
_BENCH_SEM_SPACE = "shared:benchsem"  # 云端对照组（仅云端 embedding 开启时启用）


def _hit(results, expect):
    return any(expect in (r.get("content") or "") for r in results)


def main():
    from pyassist import vdb
    from pyext import memdb

    if not vdb.available():
        print("[bench] zvec 不可用（已禁用/降级/非 arm64），跳过基准")
        return

    # zvec 侧：语料直写基准空间（绕开 ZvecMemoryDB 的双写保温，不污染真实降级库；
    # pk 是内容 md5，重复运行天然覆盖不膨胀）
    zdb = memdb.ZvecMemoryDB()
    zdb._SPACE = _BENCH_SPACE
    pks = []
    for kind, content, meta in CORPUS:
        r = vdb.remember(content, kind=kind, meta=meta, space=_BENCH_SPACE)
        if r.get("pk"):
            pks.append(r["pk"])

    # SQLite 侧：同语料独立临时库
    tmp = tempfile.mkdtemp(prefix="vdbbench-")
    sdb = memdb.MemoryDB(os.path.join(tmp, "bench.db"))
    for kind, content, meta in CORPUS:
        sdb.remember(kind, content, meta)

    z_hit1 = z_hit3 = s_hit1 = s_hit3 = 0
    print("[bench] 语料 %d 条，查询 %d 条：" % (len(CORPUS), len(QUERIES)))
    for q, expect in QUERIES:
        zr = zdb.recall(q, top_k=3)
        sr = sdb.recall(q, top_k=3)
        z1 = _hit(zr[:1], expect)
        z3 = _hit(zr, expect)
        s1 = _hit(sr[:1], expect)
        s3 = _hit(sr, expect)
        z_hit1 += z1
        z_hit3 += z3
        s_hit1 += s1
        s_hit3 += s3
        print("[bench] %-12s zvec top1=%s top3=%s | sqlite top1=%s top3=%s" % (
            q, "✓" if z1 else "✗", "✓" if z3 else "✗", "✓" if s1 else "✗", "✓" if s3 else "✗"))

    n = len(QUERIES)
    print("[bench] ── 汇总 ──")
    print("[bench] zvec   hit@1 %d/%d  hit@3 %d/%d" % (z_hit1, n, z_hit3, n))
    print("[bench] sqlite hit@1 %d/%d  hit@3 %d/%d" % (s_hit1, n, s_hit3, n))
    verdict = "zvec 不劣于旧引擎 ✓" if (z_hit1, z_hit3) >= (s_hit1, s_hit3) \
        else "zvec 存在召回回退，需检查融合权重/阈值 ⚠️"
    print("[bench] 结论：%s" % verdict)

    # 清理基准空间（幂等 pk）
    if pks:
        vdb.forget(pks, space=_BENCH_SPACE)

    # ─── P4 对照组：云端语义嵌入（仅设置页开启云端 embedding 时启用） ───
    from pyext import embedder
    if embedder.enabled():
        print("[bench] ── 云端语义对照组（空间 %s → 语义库） ──" % _BENCH_SEM_SPACE)
        sem_pks = []
        for kind, content, meta in CORPUS:
            r = vdb.remember(content, kind=kind, meta=meta, space=_BENCH_SEM_SPACE)
            if r.get("pk"):
                sem_pks.append(r["pk"])
        c_hit1 = c_hit3 = 0
        for q, expect in QUERIES:
            cr = vdb.recall_fused(q, space=_BENCH_SEM_SPACE, topk=3, min_score=0.0)
            c1 = _hit(cr[:1], expect)
            c3 = _hit(cr, expect)
            c_hit1 += c1
            c_hit3 += c3
            print("[bench] %-12s 云端 top1=%s top3=%s" % (q, "✓" if c1 else "✗", "✓" if c3 else "✗"))
        print("[bench] 云端   hit@1 %d/%d  hit@3 %d/%d（对照 zvec 哈希 hit@1 %d/%d）" % (
            c_hit1, n, c_hit3, n, z_hit1, n))
        if sem_pks:
            vdb.forget(sem_pks, space=_BENCH_SEM_SPACE)
