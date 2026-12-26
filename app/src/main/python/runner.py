# runner.py —— 加载并执行用户脚本，异常全文回吐
import traceback
import runpy
import sys

def _exit_outcome(e):
    """SystemExit → (ok, error)。约定（codegen 文档「raise SystemExit 是正常退出」）：
    裸 SystemExit / sys.exit() / sys.exit(0) / 带文案的 SystemExit("…")（如 util.locked 的良性跳过）= 成功；
    **非零整数退出码 = 失败**——旧实现一律 return True，sys.exit(1) 的脚本日志仍记 SUCCESS，
    连带续跑/重试/Watch 脚本动作判成败全被骗。"""
    code = getattr(e, "code", None)
    if isinstance(code, int) and not isinstance(code, bool) and code != 0:
        return False, "脚本以退出码 %d 结束（sys.exit(%d)）" % (code, code)
    return True, ""


def _prepare_task(log_id, extras):
    """建立任务上下文并准备产物目录（extras/outbox/取消令牌唯一入口，不再写进程 env）。"""
    import os
    from pyext import taskctx
    outbox = ""
    if log_id:
        outbox = os.path.abspath(os.path.join("artifacts", "outbox", str(log_id)))
        os.makedirs(outbox, exist_ok=True)
    taskctx.set(log_id or None, outbox=outbox or None, extras=extras)
    return taskctx


def run_script(script_path, extras_json, log_id=0):
    """由 Kotlin 调用。返回 (ok: bool, error: str)"""
    import json
    import os
    extras = json.loads(extras_json) if extras_json else {}
    taskctx = _prepare_task(log_id, extras)
    try:
        taskctx.check_cancel()
        # 依赖保障：执行前扫描脚本 import，缺的自动 pip install（所有执行路径统一受益）。
        # 扫描/安装失败不阻塞执行（脚本可能 try/except import 或根本不需要）。
        try:
            import pip_manager
            ok_dep, installed, failed = pip_manager.ensure_imports_for_file(script_path)
            if installed:
                print("[runner] 自动安装依赖: %s" % ", ".join(installed))
            if failed:
                hints = "；".join("%s（%s）" % (f["package"], f["hint"]) for f in failed)
                print("[runner] ⚠️ 依赖自动安装失败：%s" % hints)
        except taskctx.ScriptCancelled:
            raise
        except Exception as _e:
            print("[runner] 依赖扫描异常（继续执行）: %s" % _e)
        # 脚本同目录入 sys.path 首位（多文件脚本/容器内互相 import；首位让本地模块遮蔽同名 pip 包），
        # 执行结束即移除——:py 解释器长驻，不摘会跨脚本泄漏路径。
        script_dir = os.path.dirname(os.path.abspath(script_path))
        with taskctx.cancel_trace():
            if script_dir and script_dir not in sys.path:
                sys.path.insert(0, script_dir)
                try:
                    runpy.run_path(script_path, run_name="__main__")
                finally:
                    try:
                        sys.path.remove(script_dir)
                    except ValueError:
                        pass
                    # 同目录模块的 sys.modules 缓存一并清：长驻解释器重跑会拿到旧版 sibling
                    # （容器迭代改了 vdbx 但 import 命中缓存——真机踩过）。只清脚本目录内的。
                    stale = [name for name, mod in list(sys.modules.items())
                             if getattr(mod, "__file__", None)
                             and os.path.abspath(str(mod.__file__)).startswith(script_dir + os.sep)]
                    for name in stale:
                        sys.modules.pop(name, None)
            else:
                runpy.run_path(script_path, run_name="__main__")
            taskctx.check_cancel()
        return True, ""
    except taskctx.ScriptCancelled:
        return False, taskctx.CANCELLED_MESSAGE
    except SystemExit as e:
        return _exit_outcome(e)
    except Exception:
        return False, traceback.format_exc()
    finally:
        taskctx.clear()


def run_internal(name, extras_json, log_id=0):
    """执行内置能力模块 pyext.{name} 的 main()（App 本体功能，如语音助手 assistant）。
    与 run_script 同一套 extras/outbox 注入与 (ok, error) 回吐契约，但无脚本文件、
    不做依赖扫描、不走 runpy——直接 import 模块调用。由 Kotlin 以 "internal:{name}" 哨兵路径调起。
    A1 输出归属：log_id 同时登记为 pyext.taskctx 任务上下文（守护线程透传与 __PA__ log 字段的
    来源），finally 清除；契约向量 tools/tests/vectors/output_attribution.json。"""
    import importlib
    import json
    extras = json.loads(extras_json) if extras_json else {}
    taskctx = _prepare_task(log_id, extras)
    try:
        taskctx.check_cancel()
        with taskctx.cancel_trace():
            importlib.import_module("pyext." + name).main()
            taskctx.check_cancel()
        return True, ""
    except taskctx.ScriptCancelled:
        return False, taskctx.CANCELLED_MESSAGE
    except SystemExit as e:
        return _exit_outcome(e)
    except Exception:
        return False, traceback.format_exc()
    finally:
        taskctx.clear()
