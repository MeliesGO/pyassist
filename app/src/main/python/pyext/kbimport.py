# pyext/kbimport.py —— 通用知识库导入管道（internal:kbimport 通道；主动智能 E：政策库模式推广）。
# 调用方向：Kotlin 知识库页 → ExecutionBus "internal:kbimport" → runner.run_internal → 本模块 main()。
# 支持来源：粘贴文本 / 本地文件（.txt .md .pdf .epub）/ 网页 URL；
# 切分：纯段落切分（与政策库同一纪律——短段并、长段切，不动语义）；
# 嵌入：pyext.embedder 路由（云端语义/本地哈希自动）；写库：pyassist.vdb（空间缺省 shared:kb）；
# 登记：state.db state_kv[kb_docs] 文档注册表（知识库页列表/删除的依据；旧 $HOME/kb_docs.json
# 仅首次迁移只读读取；pk 确定性 kb_<docid>_sNNNN，删除按号段 forget，不用扫库）。
# 进度逐行 print 进运行日志。
import hashlib
import json
import os
import re
import time

from pyext import statestore

DEFAULT_SPACE = "shared:kb"
DEFAULT_KIND = "doc"
REGISTRY = "kb_docs.json"
_MIN_PARA = 60    # 短于此字数的段落并入下一段
_MAX_PARA = 400   # 长于此的段落按句边界硬切
_BATCH = 10       # 嵌入批次（阿里 MaaS 单批上限 20，留余量）
_UPSERT_CHUNK = 100  # 批量写库粒度（与 memdb 迁移同款：单次 RPC 一个引擎会话、收尾一次 flush；
                     # 逐段 remember 是每段开合引擎+flush，真机实测 ≈3.5s/段，千段文档必超时被杀）

# 题号起始行：「1.」「1、」「1．」「第1题」「【1】」——题库切分的锚点
_QSTART_RES = (
    re.compile(r"^\s*(\d{1,4})\s*[.、．]\s*\S"),
    re.compile(r"^\s*第\s*(\d{1,4})\s*题"),
    re.compile(r"^\s*【\s*(\d{1,4})\s*】"),
)


def _qstart_no(line):
    """行是否题号起始：返回题号 int 或 None（宿主单测直测）。"""
    for rx in _QSTART_RES:
        m = rx.match(line or "")
        if m:
            return int(m.group(1))
    return None


def looks_like_question_bank(text, min_questions=5):
    """题库探测：按题号单调递增起点聚类，单元数 ≥ min_questions 即判题库（纯函数）。
    单调递增约束把「解析里的编号列表」天然排除（编号重置/乱序处不另起题）。"""
    return len(_question_units(text)) >= min_questions


def _question_units(text):
    """按题号起始行把全文聚成题目单元（题干+选项+答案+解析一体）。
    规则：题号单调递增才另起新题；其余行（含解析里的编号/小写字母选项）并入当前题。"""
    units = []
    cur_lines = []
    cur_no = 0
    for line in (text or "").splitlines():
        no = _qstart_no(line)
        if no is not None and no > cur_no:
            if cur_lines:
                units.append((cur_no, cur_lines))
            cur_no = no
            cur_lines = [line.strip()]
        elif cur_lines:
            if line.strip():
                cur_lines.append(line.strip())
        # 题号前的卷首/章节标题直接丢弃（不入任何题）
    if cur_lines:
        units.append((cur_no, cur_lines))
    return units


def split_questions(text, max_len=480):
    """题库切分：一题一段（含选项/答案/解析；vdb 内容上限 500，留 20 字余量）。
    返回 [{"q_no": int, "text": str}]；单题超长按句边界硬切（同段落切分纪律，q_no 只在首段）。"""
    out = []
    for q_no, lines in _question_units(text):
        body = "\n".join(lines).strip()
        first = True
        while len(body) > max_len:
            cut = max(body.rfind(m, 0, max_len) for m in ("。", "！", "？", "；", ".", "!", "?", ";"))
            if cut < max_len // 3:
                cut = max_len
            else:
                cut += 1
            out.append({"q_no": q_no if first else None, "text": body[:cut].strip()})
            body = body[cut:].strip()
            first = False
        if body:
            out.append({"q_no": q_no if first else None, "text": body})
    return [q for q in out if q["text"]]


def split_paragraphs(text, min_len=_MIN_PARA, max_len=_MAX_PARA):
    """纯段落切分（纯函数，宿主单测直测）：
    1. 按换行切段（空行/单换行都算边界），去首尾空白；
    2. 短段（<min_len）向后合并，合并后仍短则继续并（不超过 max_len）；
    3. 长段（>max_len）按句末标点（。！？；.!?;）硬切，切口不超过 max_len。"""
    raw = [p.strip() for p in re.split(r"\n+", text or "")]
    raw = [p for p in raw if p]
    merged = []
    buf = ""
    for p in raw:
        if not buf:
            buf = p
        elif len(buf) < min_len and len(buf) + len(p) + 1 <= max_len:
            buf = buf + " " + p
        else:
            merged.append(buf)
            buf = p
    if buf:
        merged.append(buf)
    out = []
    for p in merged:
        while len(p) > max_len:
            cut = max(p.rfind(m, 0, max_len) for m in ("。", "！", "？", "；", ".", "!", "?", ";"))
            if cut < max_len // 3:
                cut = max_len  # 无句末标点：硬切
            else:
                cut += 1  # 含标点本身
            out.append(p[:cut].strip())
            p = p[cut:].strip()
        if p:
            out.append(p)
    return [p for p in out if p]


def doc_id_of(name):
    """文档 id = 名称 MD5 前 12 位（同名重导=同 id 覆盖，天然幂等）。"""
    return hashlib.md5((name or "").encode("utf-8")).hexdigest()[:12]


def pk_of(doc_id, idx):
    """段主键：kb_<docid>_s<四位序号>（zvec 主键只收字母数字下划线——冒号有真机前科）。"""
    return "kb_%s_s%04d" % (doc_id, idx)


def _strip_html(html_text):
    """HTML → 正文文本：去 script/style/标签，保留段落换行（标准库实现，够用于文章页）。"""
    t = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", " ", html_text or "")
    t = re.sub(r"(?is)<br[^>]*>", "\n", t)
    t = re.sub(r"(?is)</(p|div|li|h[1-6]|tr|section|article)>", "\n", t)
    t = re.sub(r"(?is)<[^>]+>", " ", t)
    import html as _html
    t = _html.unescape(t)
    return "\n".join(line.strip() for line in t.splitlines() if line.strip())


def _read_file(path):
    """按扩展名读取文件全文：txt/md 直读；pdf 走 pypdf（缺失自动 pip 装）；epub 走 zip+剥标签。"""
    ext = os.path.splitext(path)[1].lower()
    if ext in (".txt", ".md", ".markdown", ""):
        with open(path, encoding="utf-8", errors="ignore") as f:
            return f.read()
    if ext == ".pdf":
        try:
            import pypdf
        except ImportError:
            import sys
            import pip_manager
            pylibs = next((p for p in sys.path if os.path.basename(p.rstrip("/")) == "pylibs"), None)
            if not pylibs:
                raise RuntimeError("pylibs 目录未就绪，无法安装 pypdf")
            ok, msg = pip_manager.install("pypdf", pylibs)
            if not ok:
                raise RuntimeError("pypdf 安装失败: %s" % msg)
            import pypdf
        parts = []
        with open(path, "rb") as f:
            reader = pypdf.PdfReader(f)
            for i, page in enumerate(reader.pages):
                parts.append(page.extract_text() or "")
                if (i + 1) % 20 == 0:
                    print("[kbimport] PDF 解析 %d/%d 页" % (i + 1, len(reader.pages)), flush=True)
        text = "\n".join(parts)
        if len(text.strip()) < 50:
            raise RuntimeError(
                "该 PDF 共 %d 页但只提取到 %d 个字符——是扫描件/图片版（无文字层），"
                "暂无法导入；请换带文字层的版本（或直接截图发 AI 页让它帮你转文字）"
                % (len(reader.pages), len(text.strip())))
        return text
    if ext in (".epub",):
        import zipfile
        parts = []
        with zipfile.ZipFile(path) as z:
            for name in sorted(z.namelist()):
                if name.lower().endswith((".xhtml", ".html", ".htm")):
                    parts.append(_strip_html(z.read(name).decode("utf-8", errors="ignore")))
        return "\n".join(parts)
    raise RuntimeError("不支持的文件类型 %s（支持 txt/md/pdf/epub）" % ext)


def _fetch_url(url):
    """网页正文抓取：requests + UA 伪装 + 剥标签（无 readability 依赖，文章类页面够用）。"""
    import requests
    resp = requests.get(url, timeout=20, headers={
        "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    })
    resp.raise_for_status()
    resp.encoding = resp.apparent_encoding or resp.encoding
    return _strip_html(resp.text)


def _registry_path():
    return os.path.join(os.environ.get("HOME", "."), REGISTRY)


def registry():
    """读文档注册表（JSON 数组；损坏/缺失返回 []）。"""
    data = statestore.get_json("kb_docs", _registry_path(), [])
    return [d for d in data if isinstance(d, dict)] if isinstance(data, list) else []


def _save_registry(docs):
    statestore.put_json("kb_docs", docs)


def register_doc(doc_id, name, source, space, kind, segments, chars):
    """登记/覆盖一条文档记录（同 doc_id 更新段数与时间）。返回注册表全量。"""
    record = {"doc_id": doc_id, "name": name, "source": source, "space": space,
              "kind": kind, "segments": segments, "chars": chars,
              "imported_at": int(time.time())}

    def apply(cur):
        docs = [d for d in (cur if isinstance(cur, list) else [])
                if isinstance(d, dict) and d.get("doc_id") != doc_id]
        docs.append(record)
        docs.sort(key=lambda d: -d.get("imported_at", 0))
        return docs

    return statestore.mutate_json("kb_docs", apply, legacy_path=_registry_path(), default=[])


def unregister_doc(doc_id):
    """删除一条文档记录（知识库页删除文档后同步注册表）。"""
    def apply(cur):
        return [d for d in (cur if isinstance(cur, list) else [])
                if isinstance(d, dict) and d.get("doc_id") != doc_id]

    return statestore.mutate_json("kb_docs", apply, legacy_path=_registry_path(), default=[])


def import_document(name, text, space=DEFAULT_SPACE, kind=DEFAULT_KIND, source="text", mode="auto"):
    """切分 → 批量嵌入 → 批量写 vdb（batch_upsert，100 段/批一个引擎会话）→ 登记。
    返回 {"ok", "doc_id", "segments", "space", "mode"}。
    注意：批量导入走迁移原语，逐条配额闸门不适用（导入一篇文档不应挤掉库里的其他文档）；
    pk 确定性（kb_<docid>_sNNNN），中断后重导同名文档 = 同 pk 覆盖续写，天然幂等。
    mode=auto|paragraph|question：auto 自动探测题库（题号单调递增单元 ≥5 走一题一段，
    段落模式切不动的结构化题干；question 强制题库切，paragraph 强制段落切）。"""
    from pyassist import vdb
    if not vdb.available():
        return {"ok": False, "error": "向量引擎不可用（非 arm64 或被禁用）"}
    if mode == "auto":
        mode = "question" if looks_like_question_bank(text) else "paragraph"
    if mode == "question":
        units = split_questions(text)
        paras = [u["text"] for u in units]
        qnos = [u["q_no"] for u in units]
    else:
        paras = split_paragraphs(text)
        qnos = [None] * len(paras)
    if not paras:
        return {"ok": False, "error": "正文为空或切分后无有效段落"}
    doc_id = doc_id_of(name)
    did = 0
    pending = []
    from pyext import embedder
    for i in range(0, len(paras), _BATCH):
        chunk = paras[i:i + _BATCH]
        vecs = embedder.embed_batch(chunk, space=space)
        for j, (para, vec) in enumerate(zip(chunk, vecs)):
            idx = i + j
            meta = {"doc_id": doc_id, "doc_name": name, "seg_idx": idx,
                    "source": source, "imported_at": int(time.time())}
            if qnos[idx] is not None:
                meta["q_no"] = qnos[idx]
            pending.append({"pk": pk_of(doc_id, idx), "space": space, "kind": kind,
                            "content": para[:500], "meta": json.dumps(meta, ensure_ascii=False),
                            "hits": 0, "updated_at": int(time.time()),
                            "vec": [float(x) for x in vec]})
        if len(pending) >= _UPSERT_CHUNK:
            did += vdb.batch_upsert(pending)
            pending = []
            print("[kbimport] 已写入 %d/%d 段" % (did, len(paras)), flush=True)
    if pending:
        did += vdb.batch_upsert(pending)
        print("[kbimport] 已写入 %d/%d 段" % (did, len(paras)), flush=True)
    register_doc(doc_id, name, source, space, kind, did, len(text))
    print("[kbimport] 完成：%s → %d 段（space=%s，mode=%s）" % (name, did, space, mode), flush=True)
    return {"ok": True, "doc_id": doc_id, "segments": did, "space": space, "mode": mode}


def main():
    """internal:kbimport 入口。extras（均字符串）：
    action=import_text|import_file|import_url；doc_name=文档名；
    text=正文（import_text）；path=文件路径（import_file）；url=网址（import_url）；
    space=目标空间（缺省 shared:kb）；kind=分类（缺省 doc）；
    mode=auto|paragraph|question（缺省 auto：自动探测题库一题一段）。"""
    from pyassist import intent_extra
    extras = intent_extra() or {}
    action = (extras.get("action") or "").strip()
    name = (extras.get("doc_name") or "").strip()
    space = (extras.get("space") or "").strip() or DEFAULT_SPACE
    kind = (extras.get("kind") or "").strip() or DEFAULT_KIND
    try:
        if action == "import_text":
            text = extras.get("text") or ""
            source = "text"
        elif action == "import_file":
            path = (extras.get("path") or "").strip()
            if not path or not os.path.isfile(path):
                raise RuntimeError("文件不存在: %s" % path)
            text = _read_file(path)
            if not name:
                name = os.path.splitext(os.path.basename(path))[0]
            source = "file:" + os.path.basename(path)
        elif action == "import_url":
            url = (extras.get("url") or "").strip()
            if not url.startswith(("http://", "https://")):
                raise RuntimeError("url 须以 http(s):// 开头")
            text = _fetch_url(url)
            source = "url:" + url[:80]
        else:
            raise RuntimeError("未知 action: %s（支持 import_text/import_file/import_url）" % action)
        if not name:
            raise RuntimeError("doc_name 不能为空")
        mode = (extras.get("mode") or "").strip() or "auto"
        if mode not in ("auto", "paragraph", "question"):
            raise RuntimeError("mode 须为 auto/paragraph/question，收到: %s" % mode)
        r = import_document(name, text, space=space, kind=kind, source=source, mode=mode)
        if not r.get("ok"):
            raise RuntimeError(r.get("error") or "导入失败")
    except SystemExit:
        raise
    except Exception as e:
        # internal 通道契约：异常回吐 (ok=False, traceback)——这里先给可读原因再抛
        print("[kbimport] 失败: %s" % e, flush=True)
        raise


if __name__ == "__main__":
    main()
