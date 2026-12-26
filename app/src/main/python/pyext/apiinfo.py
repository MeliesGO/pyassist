# pyext/apiinfo.py —— 内置 API 契约清单（单一事实源，施工方案 E3）。
# 调用方向：Python 内部模块（agent.py 注入索引/工具查询；后续 codecheck 静态校验共用）。
# introspection 自动扫描 pyassist + pyext 全部公开函数的签名与文档——新加能力自动进契约，
# 消灭手写 CHEATSHEET 的漂移问题（失败语义取 docstring 首行，写新函数时把契约写进 docstring）。
# 纯 Python 自省，桌面/设备两端可跑；import 失败的模块静默跳过（如桌面无 sherpa）。
import inspect
import importlib
import os

_MANIFEST = None

# pyext 模块静态清单（设备端兜底）：Chaquopy 16 默认把 App Python 源码编成 .pyc 打进 app.imy，
# 设备上 AssetFinder/app/ 无 .py 文件可扫，os.listdir 直接 FileNotFoundError（E6 曾因此在真机炸掉
# 代码生成链路）。宿主目录扫描与静态清单的一致性由 tools/tests 漂移守卫强制——新增/删除模块必须同步这里。
PYEXT_MODULES = (
    "a11y", "agent", "agentckpt", "apiinfo", "assistant", "brutevec", "bt", "butler", "calendar", "capability", "codecheck", "codegen",
    "comm", "companion", "critic", "dev", "dspace", "dstore", "dream", "embedder", "feedback", "fileops", "forge", "foresight", "gesture", "goals", "gps", "http", "kbimport", "lab", "local_tts", "logx",
    "mcpc", "mcpc_admin", "media", "memcheck", "memdb", "memdistill", "memhook", "mimo_llm", "mimo_tts", "mind", "mindctx", "nightops", "ollama_llm", "openai_llm",
    "perception", "persona_voice", "playbook", "popup", "proactive", "profile", "pursuit",
    "rapport", "remote", "routing", "services", "shell", "shizuku", "situation", "skillgrow", "statestore", "store", "system", "taskctx", "tinyllm", "timemachine", "trajexport",
    "ubuntu", "upy", "util", "vdbbench", "vdbrebuild", "vision", "voice", "world", "workspace",
)


def pyext_module_names():
    """pyext 模块名集合：优先宿主目录扫描（host/源码解压场景），设备端 .pyc 化扫不到时回落 PYEXT_MODULES。"""
    names = set()
    try:
        import pyext
        pkg_dir = os.path.dirname(os.path.abspath(pyext.__file__))
        names = {f[:-3] for f in os.listdir(pkg_dir) if f.endswith(".py") and not f.startswith("_")}
    except Exception:
        pass
    return names or set(PYEXT_MODULES)


def _entry(obj):
    """函数 → {sig, doc, doc_full}（doc 为首行摘要，doc_full 截 400 字）。"""
    try:
        sig = str(inspect.signature(obj))
    except (TypeError, ValueError):
        sig = "(...)"
    doc_full = (inspect.getdoc(obj) or "").strip()[:400]
    first = doc_full.split("\n")[0][:90]
    return {"sig": sig, "doc": first, "doc_full": doc_full}


def _public_funcs(module):
    """模块公开面：顶层函数 + 模块内定义类的静态方法（clipboard.get 这形态）。"""
    out = {}
    for name, obj in vars(module).items():
        if name.startswith("_"):
            continue
        if inspect.isfunction(obj) and obj.__module__ == module.__name__:
            out[name] = _entry(obj)
        elif inspect.isclass(obj) and obj.__module__ == module.__name__:
            for mname, mobj in vars(obj).items():
                if mname.startswith("_"):
                    continue
                f = mobj.__func__ if isinstance(mobj, staticmethod) else mobj
                if inspect.isfunction(f):
                    out["%s.%s" % (name, mname)] = _entry(f)
    return out


def _import(name):
    try:
        return importlib.import_module(name)
    except Exception:
        return None


def manifest():
    """{module_path: {func: {sig, doc, doc_full}}}；进程内单例，首次调用构建。"""
    global _MANIFEST
    if _MANIFEST is not None:
        return _MANIFEST
    out = {}
    pyassist = _import("pyassist")
    pyext = _import("pyext")
    if pyassist is None or pyext is None:
        return {}
    out["pyassist"] = _public_funcs(pyassist)
    for sub in ("voice", "panel", "node", "notify_ops"):
        m = _import("pyassist." + sub)
        if m is not None:
            funcs = _public_funcs(m)
            if funcs:
                out["pyassist." + sub] = funcs
    pkg_dir_names = pyext_module_names()
    for name in sorted(pkg_dir_names):
        m = _import("pyext." + name)
        if m is not None:
            funcs = _public_funcs(m)
            if funcs:
                out["pyext." + name] = funcs
    _MANIFEST = out
    return out


# 不注入 agent prompt 的模块：agent 运行基础设施（生成脚本不该调用，详情仍可 api_lookup）
_INDEX_EXCLUDE = {"pyext.agent", "pyext.assistant", "pyext.codegen", "pyext.apiinfo",
                  "pyext.memdb", "pyext.dream", "pyext.openai_llm", "pyext.mimo_llm", "pyext.ollama_llm"}
_DOC_MAX = 26  # 索引内文档摘要上限（控 token；完整 doc 走 api_lookup）


def index_text():
    """紧凑索引（一行一函数），agent prompt 注入用。
    只收脚本可用的模块（基础设施剔除）、文档截短——控制注入体积（目标 ≈3k tokens 内），
    完整签名与失败语义用 api_lookup 按需查。"""
    lines = []
    for mod in sorted(manifest()):
        if mod in _INDEX_EXCLUDE:
            continue
        for name in sorted(manifest()[mod]):
            f = manifest()[mod][name]
            doc = f["doc"][:_DOC_MAX]
            lines.append("%s.%s%s%s" % (mod, name, f["sig"], (" — " + doc) if doc else ""))
    return "\n".join(lines)


def index_brief():
    """模块级精简索引（本地小模型用，控 token）：一行一模块 + 函数数 + 模块 docstring 首行。"""
    lines = []
    for mod in sorted(manifest()):
        try:
            m = importlib.import_module(mod)
            doc = (inspect.getdoc(m) or "").strip().split("\n")[0][:60]
        except Exception:
            doc = ""
        lines.append("%s(%d个函数) %s" % (mod, len(manifest()[mod]), doc))
    return "\n".join(lines)


def lookup(module, func=None):
    """查 API 详情：func 缺省返回整模块清单。module 容错带/不带 pyassist./pyext. 前缀。"""
    mf = manifest()
    key = None
    for cand in (module, "pyassist." + module, "pyext." + module):
        if cand in mf:
            key = cand
            break
    if key is None:
        return {"ok": False,
                "error": "未知模块「%s」，可用模块：%s" % (module, ", ".join(sorted(mf)))}
    funcs = mf[key]
    if func:
        f = funcs.get(func)
        if f is None:
            return {"ok": False,
                    "error": "%s 没有「%s」，可用：%s" % (key, func, ", ".join(sorted(funcs)))}
        return {"ok": True, "module": key,
                "signature": "%s.%s%s" % (key, func, f["sig"]),
                "doc": f["doc_full"] or f["doc"]}
    lines = ["%s.%s%s — %s" % (key, n, funcs[n]["sig"], funcs[n]["doc_full"] or funcs[n]["doc"])
             for n in sorted(funcs)]
    return {"ok": True, "module": key, "count": len(lines), "api": "\n".join(lines)}
