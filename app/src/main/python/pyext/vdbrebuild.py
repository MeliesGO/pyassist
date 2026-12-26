# pyext/vdbrebuild.py —— 语义索引重建（internal:vdbrebuild 通道）。
# 两种模式：
#   全局（设置页「重建语义索引」，无 extras）：main∪全部语义库 的 webapp:/shared: 条目
#     全量按当前默认后端重嵌 → 目标语义库（原地 upsert，源库副本保留可回退），
#     受影响空间绑定一并更新为新后端。
#   单空间（向量记忆页「用当前默认后端重建此空间」，extras vdb_space=<空间>）：
#     只重建该空间——源条目按当前默认后端重嵌后「移动」到目标库（源库副本删除），
#     绑定改写为新后端；当前默认不可用（回落哈希 256 维）则搬回主库并摘除绑定。
# 血泪纪律（2026-09-09 真机事故）：语义库**不是**主库的派生物——云端嵌入的写入直达语义库
# （政策库/知识库等原始数据只存在于语义库）。旧实现"清空语义库 + 只从主库重嵌"把 sem-only
# 原始数据全灭。铁律：任何路径禁止整库清空；仅当目标库与目标维度不兼容（打不开=读不出）
# 才清空**该目标库目录**（P5 起语义库按维度分目录，清空范围天然收敛到单库）。
# pk 稳定幂等，可反复执行。调用方向：Kotlin（ExecutionBus internal:）→ 本模块 main()。
import json
import time


def _merge_sources(main_entries, sem_entries):
    """双库源合并（纯函数，宿主单测直测）：sem 是一等原始数据（云端直写）优先保留；
    main 的离线保底副本只补缺（同 pk 不覆盖 sem）。仅取 webapp:/shared: 空间。"""
    out = {}
    for e in sem_entries:
        if str(e.get("space") or "").startswith(("webapp:", "shared:")):
            out[e.get("pk")] = e
    for e in main_entries:
        if str(e.get("space") or "").startswith(("webapp:", "shared:")):
            out.setdefault(e.get("pk"), e)
    return list(out.values())


def _probe_current_default(embedder):
    """当前默认后端探针（哨兵空间只触发路由、不产生绑定）。
    返回 (dims, info)；语义后端实际不可用（回落哈希）→ (None, info)。"""
    vecs, info = embedder.embed_batch2(["重建探针"], space=embedder.REBUILD_SENTINEL)
    if info["backend"] == "hash":
        return None, info
    return len(vecs[0]), info


def _rebuild_space(space):
    """单空间重建：条目按当前默认后端重嵌并移动到对应库，绑定改写（哈希方向则摘除）。
    只动本空间条目，不清任何库（禁整库清空纪律内允许的「重建该空间自身」）。"""
    from pyassist import vdb
    from pyext import embedder

    main_entries = json.loads(vdb._v().rawScan("main", space, 5000))
    sem_entries = json.loads(vdb._v().rawScan("sem", space, 5000))
    # 来源库标记（rawScan 聚合时已带 lib 字段；桥端缺字段时按扫描来源兜底）
    for e in main_entries:
        e.setdefault("lib", "zvec_vdb")
    for e in sem_entries:
        e.setdefault("lib", embedder.SEM_LEGACY_DIR)
    targets = [e for e in _merge_sources(main_entries, sem_entries) if e.get("space") == space]
    if not targets:
        embedder.unbind(space)  # 空空间无旧向量包袱，摘除绑定让下次写入跟随当前默认
        print("[rebuild] 空间 %s 无条目，已摘除绑定（下次写入按当前默认后端）" % space)
        return

    dst_dims, info = _probe_current_default(embedder)
    hashing = dst_dims is None
    if hashing:
        dst_dims = 256
        print("[rebuild] ⚠️ 当前默认语义后端不可用，本空间将回退本地哈希（256 维）搬入主库")
    dst_lib = "zvec_vdb" if hashing else embedder.lib_for_dims(embedder._load_bind()["libs"], dst_dims)
    print("[rebuild] 空间 %s：%d 条 → %s（%s · %d 维）"
          % (space, len(targets), dst_lib, embedder._backend_label(info["backend"]), dst_dims))

    texts = [(e.get("content") or "") for e in targets]
    vecs = (embedder.embed_batch(texts, space="agent") if hashing
            else embedder.embed_batch(texts, space=embedder.REBUILD_SENTINEL))
    for v in vecs:
        if len(v) != dst_dims:
            raise RuntimeError("嵌入维度 %d 与目标库 %d 不符——重建中止，源库未动" % (len(v), dst_dims))

    now = int(time.time())
    docs = []
    for e, vec in zip(targets, vecs):
        docs.append({"pk": e.get("pk"), "space": e.get("space"), "kind": e.get("kind") or "knowledge",
                     "content": e.get("content"), "meta": e.get("meta") or "",
                     "hits": int(e.get("hits") or 0), "updated_at": int(e.get("updated_at") or now),
                     "vec": vec})
    n = int(vdb._v().rawBatchUpsert(dst_lib, json.dumps(docs, ensure_ascii=False)))

    # 移动语义：源库（异于目标库的）里的本空间副本删除；同库 upsert 已覆盖无需删
    pks_by_lib = {}
    for e in targets:
        lib = e.get("lib") or "zvec_vdb"
        if lib != dst_lib:
            pks_by_lib.setdefault(lib, []).append(e.get("pk"))
    for lib, pks in pks_by_lib.items():
        try:
            # 必须限定本空间：pk=内容 md5，同内容会存在于 agent/script:* 等其它空间，不限空间会误删它们
            vdb._v().rawForget(lib, json.dumps(pks), space)
        except Exception as e:
            print("[rebuild] ⚠️ 源库 %s 旧副本删除失败（双库读会去重，不影响正确性）: %s" % (lib, e))

    if hashing:
        embedder.unbind(space)
    else:
        embedder.rebind(space, info["backend"], info.get("model"), dst_dims)
    print("[rebuild] 空间 %s 完成：%d 条已搬入 %s，绑定后端=%s ✓"
          % (space, n, dst_lib, embedder._backend_label(info["backend"])))


# 重建前目标库备份上限（与 VectorDbApi.MAX_QUARANTINE_BACKUPS 同量级）：
# 超限说明反复打不开/反复重建，再 rename 只堆 .prevrebuild.N 套娃，源库也不该再动。
_MAX_PREVREBUILD = 2


def _count_prevrebuild(dst_dir):
    """统计 `<dst>.prevrebuild` / `<dst>.prevrebuild.N` 份数（宿主单测直测）。"""
    import os
    parent = os.path.dirname(dst_dir) or "."
    base = os.path.basename(dst_dir) + ".prevrebuild"
    try:
        names = os.listdir(parent)
    except OSError:
        return 0
    return sum(1 for n in names if n == base or n.startswith(base + "."))


def _prepare_dst(dst_lib, vdb):
    """目标库兼容探测（止血契约，宿主单测直测）：能打开不动；打不开先 rename 备份再重建，
    但 **lock 竞争直接中止**——跨进程锁是正常态不是库坏，裸删/rmtree 会灭掉健康库。
    已有 ≥_MAX_PREVREBUILD 份 .prevrebuild* → 中止（防备份套娃）。
    返回 True=继续写入该目标库，False=中止（源库未动）。"""
    try:
        vdb._v().rawScan(dst_lib, None, 1)
        return True
    except Exception as e:
        msg = str(e).lower()
        if "lock" in msg:
            print("[rebuild] 目标库 %s 被占用（%s）——中止，源库未动，请稍后重试" % (dst_lib, e))
            return False
        import os
        dst_dir = os.path.join(os.environ.get("HOME", "."), dst_lib)
        if os.path.isdir(dst_dir):
            n_bak = _count_prevrebuild(dst_dir)
            if n_bak >= _MAX_PREVREBUILD:
                print("[rebuild] 目标库 %s 已有 %d 份 .prevrebuild 备份，停止套娃——中止，源库未动"
                      % (dst_lib, n_bak))
                return False
        # 先失效本进程句柄缓存（close 后再动目录，防写已解除链接的文件）；
        # 主进程等跨进程持有者由缓存目录指纹（inode）比对在下次取用时自愈重开
        vdb.invalidate_cache()
        if os.path.isdir(dst_dir):
            # rename 备份代替裸 rmtree：误判（open 失败≠必然维度不兼容）时旧库可人工抢救
            bak = dst_dir + ".prevrebuild"
            n = 1
            while os.path.exists(bak):
                bak = dst_dir + ".prevrebuild." + str(n)
                n += 1
            os.rename(dst_dir, bak)
            print("[rebuild] 目标库 %s 打不开（%s），已备份到 %s 后重建"
                  % (dst_lib, e, os.path.basename(bak)))
        return True


def main():
    from pyassist import _bridge
    from pyassist import vdb
    from pyext import embedder

    if not vdb.available():
        print("[rebuild] zvec 不可用（已禁用/降级/非 arm64），跳过")
        return

    space = (_bridge.extras().get("vdb_space") or "").strip()
    if space:
        _rebuild_space(space)
        return

    cloud = embedder.enabled()
    dst_dims = embedder.dims() if cloud else 256
    print("[rebuild] 方向：main∪sem → %s（语义后端 %s）" % ("sem" if cloud else "main", "开" if cloud else "关"))

    probe_info = {"backend": "hash", "model": "", "dims": 256}
    if cloud:
        # 试嵌 1 条拿真实维度与实际后端（端点/模型/鉴权问题在这里暴露，带服务端原文）
        actual, probe_info = _probe_current_default(embedder)
        if actual is None:
            print("[rebuild] 语义后端实际不可用（嵌入回落哈希）——中止，源库未动")
            return
        if actual != dst_dims:
            print("[rebuild] 配置 dims=%d 与模型实际 %d 不符，自动纠正配置" % (dst_dims, actual))
            try:
                embedder.set_dims(actual)
                embedder.reload()
            except Exception as e:
                print("[rebuild] ⚠️ 配置回写失败（本次按实际维度继续）: %s" % e)
        dst_dims = actual

    # 目标库：回退方向 = 主库；语义方向 = 按维度选语义库目录（老库维度钉住值相同则复用老库）
    dst_lib = "zvec_vdb" if not cloud else embedder.lib_for_dims(embedder._load_bind()["libs"], dst_dims)

    # 数据源 = 主库 ∪ 全部语义库（sem-only 原始数据是一等公民；rawScan("sem") 聚合各维度分库）
    main_entries = json.loads(vdb._v().rawScan("main", None, 5000))
    sem_entries = json.loads(vdb._v().rawScan("sem", None, 5000))
    targets = _merge_sources(main_entries, sem_entries)
    print("[rebuild] 源 main %d 条 + sem %d 条 → 去重后 webapp/shared 共 %d 条"
          % (len(main_entries), len(sem_entries), len(targets)))
    if not targets:
        print("[rebuild] 没有需要迁移的条目")
        return

    # 目标库维度兼容探测：能打开一律原地 upsert——绝不整库清空（2026-09-09 血泪）；
    # 打不开则备份重建，lock 竞争直接中止（见 _prepare_dst 止血契约）
    if not _prepare_dst(dst_lib, vdb):
        return

    # 批量嵌入：embedder 内部分批；任何失败直接中断（不写半成品进目标库）
    texts = [(e.get("content") or "") for e in targets]
    # embedder 路由哨兵：语义方向强制走 shared: 前缀哨兵（触发语义路由且不产生绑定），回退方向用 agent（强制本地哈希）
    route_space = embedder.REBUILD_SENTINEL if cloud else "agent"
    print("[rebuild] 嵌入 %d 条（%s）→ %s…"
          % (len(texts), "语义后端" if cloud else "本地哈希", dst_lib))
    vecs = embedder.embed_batch(texts, space=route_space)
    for v in vecs:
        if len(v) != dst_dims:
            raise RuntimeError("嵌入维度 %d 与目标库 %d 不符——重建中止，源库未动" % (len(v), dst_dims))

    now = int(time.time())
    docs = []
    for e, vec in zip(targets, vecs):
        docs.append({"pk": e.get("pk"), "space": e.get("space"), "kind": e.get("kind") or "knowledge",
                     "content": e.get("content"), "meta": e.get("meta") or "",
                     "hits": int(e.get("hits") or 0), "updated_at": int(e.get("updated_at") or now),
                     "vec": vec})
    n = int(vdb._v().rawBatchUpsert(dst_lib, json.dumps(docs, ensure_ascii=False)))
    print("[rebuild] 已写入 %s 库 %d 条（双库源已合并，原地重建未清空）" % (dst_lib, n))

    # 绑定收尾：受影响空间登记当前默认后端（回退方向摘除绑定，下次语义写入重绑）
    spaces = sorted({e.get("space") for e in targets if e.get("space")})
    for sp in spaces:
        try:
            if cloud:
                embedder.rebind(sp, probe_info["backend"], probe_info.get("model"), dst_dims)
            else:
                embedder.unbind(sp)
        except Exception as e:
            print("[rebuild] ⚠️ 空间 %s 绑定更新失败（不影响数据）: %s" % (sp, e))
    print("[rebuild] 完成 ✓（%d 个空间绑定已更新）" % len(spaces))


# ⚠️ 禁止顶层裸调 main()：apiinfo.manifest() 会 import 全部 pyext 模块生成 API 索引，
# 顶层副作用会在每次 :py 进程冷启动的首次 agent 运行里白跑一遍全量重建
# （2026-09-14 事故：云端 embedding 开启后一句"你好"卡 207s）。入口只有
# runner.run_internal → import 后显式 .main()；顶层裸调还会让设置页按钮一次点击跑两遍。
if __name__ == "__main__":
    main()
