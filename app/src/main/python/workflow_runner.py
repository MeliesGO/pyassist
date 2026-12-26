"""工作流执行引擎：解析图 JSON → 拓扑排序 → 逐节点执行。

支持节点类型：
- trigger: 触发器节点（不执行脚本，产出 trigger 信号）
- action: 动作节点（执行用户脚本）
- control_if: IF 分支节点（条件求值，走 true/false 分支）
- control_foreach: ForEach 循环节点（遍历列表，执行循环体）
- data: 数据节点（JSON 解析、正则提取、变量设置）
"""
import json
import traceback
import importlib.util
import sys
import os
import re
import time

from pyext import taskctx


class WorkflowContext:
    """运行时上下文：存储变量、节点输出、执行状态。"""
    def __init__(self, variables=None):
        self.variables = dict(variables or {})
        self.node_outputs = {}  # node_instance_id → output_dict
        self.execution_log = []  # 执行日志

    def log(self, msg):
        entry = f"[{time.strftime('%H:%M:%S')}] {msg}"
        self.execution_log.append(entry)
        print(f"[workflow] {msg}")

    def get_var(self, key, default=None):
        return self.variables.get(key, default)

    def set_var(self, key, value):
        self.variables[key] = value

    def get_node_output(self, node_id, port_id=None):
        out = self.node_outputs.get(node_id, {})
        return out.get(port_id) if port_id else out


def _get_node_id(obj):
    """从 edge 的 source/target 中获取 nodeId（兼容 nid 和 nodeId 两种格式）。"""
    return obj.get("nodeId") or obj.get("nid")

def _get_port_id(obj):
    """从 edge 的 source/target 中获取 portId（兼容 pid 和 portId 两种格式）。"""
    return obj.get("portId") or obj.get("pid")

def _topological_sort(nodes, edges):
    """拓扑排序：返回按依赖顺序排列的节点 ID 列表。"""
    node_ids = {n["id"] for n in nodes}
    in_degree = {nid: 0 for nid in node_ids}
    adj = {nid: [] for nid in node_ids}

    for e in edges:
        src = _get_node_id(e["source"])
        tgt = _get_node_id(e["target"])
        if src in node_ids and tgt in node_ids:
            adj[src].append(tgt)
            in_degree[tgt] = in_degree.get(tgt, 0) + 1

    queue = [nid for nid, deg in in_degree.items() if deg == 0]
    result = []
    while queue:
        nid = queue.pop(0)
        result.append(nid)
        for neighbor in adj[nid]:
            in_degree[neighbor] -= 1
            if in_degree[neighbor] == 0:
                queue.append(neighbor)

    if len(result) != len(node_ids):
        raise ValueError("工作流图存在循环依赖")
    return result


def _resolve_transform(template, source_outputs):
    """解析连线上的 transform 模板表达式。"""
    def replacer(m):
        key = m.group(1).strip()
        val = source_outputs.get(key)
        return str(val) if val is not None else m.group(0)
    return re.sub(r"\{\{(\w+)\}\}", replacer, template)


def _evaluate_condition(condition_str, inputs, ctx):
    """求值条件表达式。支持：
    - 布尔值：直接返回
    - 比较表达式：如 "temperature < 10"
    - 变量引用：如 "$var_name"
    - 简单 Python 表达式（安全沙箱）
    """
    if isinstance(condition_str, bool):
        return condition_str

    if not isinstance(condition_str, str):
        return bool(condition_str)

    # 替换变量引用
    resolved = condition_str
    for key, val in inputs.items():
        resolved = resolved.replace(f"${key}", repr(val))

    # 安全求值：AST 白名单（不再用 eval——限制 __builtins__ 挡不住 ().__class__.__base__.__subclasses__()
    # 之类的对象链逃逸，条件来自 agent 可写的工作流 JSON，等于任意代码执行）
    try:
        return bool(_safe_eval(resolved))
    except Exception as e:
        print(f"[workflow] 条件求值失败: {condition_str} -> {e}")
        return False


# ─── 条件表达式白名单求值器 ───

import ast
import operator

_BIN_OPS = {
    ast.Add: operator.add, ast.Sub: operator.sub, ast.Mult: operator.mul,
    ast.Div: operator.truediv, ast.FloorDiv: operator.floordiv, ast.Mod: operator.mod,
}
_UNARY_OPS = {ast.Not: operator.not_, ast.USub: operator.neg, ast.UAdd: operator.pos}
_CMP_OPS = {
    ast.Eq: operator.eq, ast.NotEq: operator.ne, ast.Lt: operator.lt, ast.LtE: operator.le,
    ast.Gt: operator.gt, ast.GtE: operator.ge,
    ast.In: lambda a, b: a in b, ast.NotIn: lambda a, b: a not in b,
    ast.Is: operator.is_, ast.IsNot: operator.is_not,
}
_NAME_CONSTS = {"True": True, "False": False, "None": None}
_SAFE_CALLS = {"bool": bool, "int": int, "float": float, "str": str, "len": len}
_MAX_SEQ_REPEAT = 10000   # 序列乘法上限（防 'a'*10**10 吃光内存）
_MAX_POW_EXP = 64         # 乘方指数上限（防 9**9**9 卡死解释器）
_MAX_NODES = 200          # 表达式节点数上限


def _safe_eval(expr):
    """只允许：字面量、比较/布尔/算术、单层白名单调用、列表/元组/字典字面量、常量下标、IfExp。
    **没有属性访问、没有 lambda/推导式/海象/星号**——对象链逃逸无从下手。非法节点抛 ValueError。"""
    tree = ast.parse(expr.strip(), mode="eval")
    if sum(1 for _ in ast.walk(tree)) > _MAX_NODES:
        raise ValueError("表达式过长")
    return _eval_node(tree.body)


def _eval_node(n):
    if isinstance(n, ast.Constant):
        if isinstance(n.value, (int, float, str, bool, type(None))):
            return n.value
        raise ValueError("不支持的常量类型")
    if isinstance(n, ast.Name):
        if n.id in _NAME_CONSTS:
            return _NAME_CONSTS[n.id]
        raise ValueError("未知名称: %s" % n.id)
    if isinstance(n, ast.BoolOp):
        vals = [_eval_node(v) for v in n.values]
        return all(vals) if isinstance(n.op, ast.And) else any(vals)
    if isinstance(n, ast.UnaryOp) and type(n.op) in _UNARY_OPS:
        return _UNARY_OPS[type(n.op)](_eval_node(n.operand))
    if isinstance(n, ast.BinOp):
        a, b = _eval_node(n.left), _eval_node(n.right)
        if isinstance(n.op, ast.Pow):
            if not (isinstance(b, int) and not isinstance(b, bool) and 0 <= b <= _MAX_POW_EXP):
                raise ValueError("乘方指数超限")
            if isinstance(a, (int, float)) and abs(a) > 1e6:
                raise ValueError("乘方底数超限")
            return a ** b
        if type(n.op) not in _BIN_OPS:
            raise ValueError("不支持的运算")
        if isinstance(n.op, ast.Mult):
            for seq, k in ((a, b), (b, a)):
                if isinstance(seq, (str, list, tuple)) and isinstance(k, int) and abs(k) > _MAX_SEQ_REPEAT:
                    raise ValueError("序列重复次数超限")
        return _BIN_OPS[type(n.op)](a, b)
    if isinstance(n, ast.Compare):
        left = _eval_node(n.left)
        for op, comp in zip(n.ops, n.comparators):
            if type(op) not in _CMP_OPS:
                raise ValueError("不支持的比较")
            right = _eval_node(comp)
            if not _CMP_OPS[type(op)](left, right):
                return False
            left = right
        return True
    if isinstance(n, ast.IfExp):
        return _eval_node(n.body) if _eval_node(n.test) else _eval_node(n.orelse)
    if isinstance(n, (ast.List, ast.Tuple)):
        items = [_eval_node(e) for e in n.elts]
        return items if isinstance(n, ast.List) else tuple(items)
    if isinstance(n, ast.Dict):
        if any(k is None for k in n.keys):
            raise ValueError("不支持 ** 展开")
        return {_eval_node(k): _eval_node(v) for k, v in zip(n.keys, n.values)}
    if isinstance(n, ast.Subscript):
        # 只允许常量/求值后为 int|str 的下标，禁切片（防构造巨大对象）
        if isinstance(n.slice, ast.Slice):
            raise ValueError("不支持切片")
        idx = _eval_node(n.slice)
        if not isinstance(idx, (int, str)):
            raise ValueError("下标类型不支持")
        return _eval_node(n.value)[idx]
    if isinstance(n, ast.Call):
        if not (isinstance(n.func, ast.Name) and n.func.id in _SAFE_CALLS) or n.keywords:
            raise ValueError("不允许的调用")
        return _SAFE_CALLS[n.func.id](*[_eval_node(a) for a in n.args])
    raise ValueError("不支持的表达式: %s" % type(n).__name__)


def _load_node_func(node_id, nodes_dir):
    """加载节点脚本的 run 函数。"""
    script_path = os.path.join(nodes_dir, f"{node_id}.py")
    if not os.path.exists(script_path):
        raise FileNotFoundError(f"节点脚本不存在: {script_path}")

    spec = importlib.util.spec_from_file_location(f"node_{node_id}", script_path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    if not hasattr(mod, "run"):
        raise AttributeError(f"节点脚本 {script_path} 缺少 run(inputs, config, ctx) 函数")
    return mod.run


def _execute_node(node_def, node_instance_id, inputs, config, ctx, nodes_dir):
    """执行单个节点，返回输出字典。"""
    taskctx.check_cancel()
    _file_log(f"_execute_node: {node_instance_id}, nodeId={node_def.get('nodeId')}")
    # 如果 node_def 包含 scriptPath，优先用它
    script_path = node_def.get("scriptPath")
    if script_path and os.path.exists(script_path):
        _file_log(f"  使用 scriptPath: {script_path}")
        spec = importlib.util.spec_from_file_location(f"node_{node_instance_id}", script_path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        func = mod.run
    else:
        # 按 nodeId 查找脚本
        node_id = node_def.get("nodeId", node_instance_id)
        _file_log(f"  按 nodeId={node_id} 查找脚本, nodes_dir={nodes_dir}")
        func = _load_node_func(node_id, nodes_dir)

    # 记录输入值和配置值（截断长值）
    input_summary = {k: str(v)[:80] for k, v in inputs.items()}
    config_summary = {k: str(v)[:80] for k, v in config.items()}
    _file_log(f"  调用 func(inputs={input_summary}, config={config_summary})")
    result = func(inputs=inputs, config=config, ctx=ctx)
    taskctx.check_cancel()
    # 记录输出值（截断长值）
    if isinstance(result, dict):
        output_summary = {k: str(v)[:80] for k, v in result.items()}
        _file_log(f"  func 返回: {output_summary}")
    else:
        _file_log(f"  func 返回: type={type(result).__name__}, value={str(result)[:80]}")
    if not isinstance(result, dict):
        result = {"result": result}
    return result


def _find_downstream_nodes(node_id, edges, nodes_by_id):
    """查找指定节点的下游节点列表。"""
    downstream = []
    for edge in edges:
        if _get_node_id(edge["source"]) == node_id:
            target_id = _get_node_id(edge["target"])
            if target_id in nodes_by_id:
                downstream.append(target_id)
    return downstream


def _find_branch_nodes(if_node_id, edges, nodes_by_id):
    """查找 IF 节点的 true/false 分支节点（按源端口 true/false 判定；
    condition/branch 是数据端口，从它们连出的边不算分支成员，按拓扑序正常执行）。"""
    true_branch = []
    false_branch = []
    for edge in edges:
        if _get_node_id(edge["source"]) == if_node_id:
            target_id = _get_node_id(edge["target"])
            if target_id not in nodes_by_id:
                continue
            port_id = _get_port_id(edge["source"])
            if port_id == "true" or port_id == "trigger_true":
                true_branch.append(target_id)
            elif port_id == "false" or port_id == "trigger_false":
                false_branch.append(target_id)
            # 数据端口（condition/branch）连出的边不属于任何分支
    return true_branch, false_branch


def _execute_branch(branch_nodes, nodes_by_id, edges, ctx, nodes_dir, node_outputs):
    """执行分支内的节点列表。"""
    for node_id in branch_nodes:
        taskctx.check_cancel()
        node_def = nodes_by_id[node_id]
        node_type = node_def.get("type", "action")

        # 收集输入
        inputs = _collect_inputs(node_id, edges, ctx)
        config = node_def.get("config", {})

        try:
            ctx.log(f"执行节点 {node_id} ({node_def.get('id', '?')})")
            result = _execute_node(node_def, node_id, inputs, config, ctx, nodes_dir)
            node_outputs[node_id] = result
            ctx.node_outputs[node_id] = result
        except Exception as e:
            ctx.log(f"节点 {node_id} 执行失败: {e}")
            raise


def _collect_inputs(node_id, edges, ctx):
    """收集节点的输入数据。如果节点没有 edge 连接，将工作流变量作为输入传递。"""
    inputs = {}
    has_edges = any(_get_node_id(e["target"]) == node_id for e in edges)
    # 如果节点没有 edge 连接，将工作流变量和 trigger extras 作为输入
    if not has_edges:
        inputs.update(ctx.variables)
        # 将 _trigger_extras 展开
        extras = ctx.get_var("_trigger_extras")
        if isinstance(extras, str):
            try:
                extras = json.loads(extras)
            except Exception:
                extras = {}
        if isinstance(extras, dict):
            inputs.update(extras)
        return inputs

    for edge in edges:
        if _get_node_id(edge["target"]) != node_id:
            continue
        target_port = _get_port_id(edge["target"])
        source_node = _get_node_id(edge["source"])
        source_port = _get_port_id(edge["source"])
        source_data = ctx.node_outputs.get(source_node, {})

        # 取源端口的值
        if source_port in source_data:
            value = source_data[source_port]
        elif "result" in source_data:
            value = source_data["result"]
        else:
            value = source_data

        # 应用 transform
        transform = edge.get("transform")
        if transform:
            if isinstance(source_data, dict):
                value = _resolve_transform(transform, source_data)
            else:
                value = _resolve_transform(transform, {source_port: value})

        inputs[target_port] = value
    return inputs


def _file_log(msg):
    """写文件日志（print 在 :py 进程可能不被 logcat 捕获）。"""
    try:
        import os
        log_path = "/data/user/0/com.pyassist/files/workflow_debug.log"
        with open(log_path, "a", encoding="utf-8") as f:
            import time
            f.write(f"[{time.strftime('%H:%M:%S')}] {msg}\n")
    except Exception:
        pass


def execute_workflow(graph_json_str, nodes_dir, variables=None):
    """执行工作流。由 Kotlin 调用。

    Args:
        graph_json_str: 工作流图 JSON 字符串
        nodes_dir: 节点脚本目录路径
        variables: 初始变量字典（可选）

    Returns:
        JSON 字符串: {"ok": bool, "node_outputs": {...}, "error": str, "execution_log": [...]}
    """
    _file_log(f"execute_workflow 开始: {len(graph_json_str)} 字符, nodes_dir={nodes_dir}")
    graph = json.loads(graph_json_str)
    ctx = WorkflowContext(variables or graph.get("variables", {}).get("global", {}))

    nodes_by_id = {n["id"]: n for n in graph.get("nodes", [])}
    edges = graph.get("edges", [])
    _file_log(f"图解析完成: {len(nodes_by_id)} 个节点, {len(edges)} 条边")

    # 拓扑排序
    try:
        execution_order = _topological_sort(graph.get("nodes", []), edges)
    except ValueError as e:
        _file_log(f"拓扑排序失败: {e}")
        return json.dumps({"ok": False, "node_outputs": {}, "error": str(e), "execution_log": []}, ensure_ascii=False)

    _file_log(f"执行顺序: {execution_order}")
    node_outputs = {}

    for node_instance_id in execution_order:
        taskctx.check_cancel()
        # 已在 control_if 分支/_execute_branch 或 foreach 循环体里执行过（或被标记 skipped）的节点不再跑
        if node_instance_id in node_outputs:
            continue
        node_def = nodes_by_id[node_instance_id]
        node_type = node_def.get("type", "action")
        node_id = node_def.get("nodeId", "?")

        ctx.log(f"处理节点 {node_instance_id} (类型: {node_type})")
        _file_log(f"开始处理节点 {node_instance_id} (nodeId={node_id}, type={node_type})")

        # 触发器节点：产出 trigger 信号 + 触发上下文（extras 平铺 + 完整 extras 字典），
        # 下游节点可直接连线取 title/text/package 等字段，无需再挂「获取触发上下文」
        if node_type == "trigger":
            out = {"trigger": True, "timestamp": time.time()}
            extras = ctx.get_var("_trigger_extras")
            if isinstance(extras, str):
                try:
                    extras = json.loads(extras)
                except Exception:
                    extras = {}
            if isinstance(extras, dict) and extras:
                out.update(extras)
                out["extras"] = extras
            node_outputs[node_instance_id] = out
            ctx.node_outputs[node_instance_id] = out
            continue

        # IF 分支节点
        if node_type == "control_if":
            inputs = _collect_inputs(node_instance_id, edges, ctx)
            config = node_def.get("config", {})
            condition = config.get("condition", inputs.get("value", False))

            result = _evaluate_condition(condition, inputs, ctx)
            ctx.log(f"IF 条件求值: {condition} -> {result}")

            node_outputs[node_instance_id] = {"condition": result, "branch": "true" if result else "false"}
            ctx.node_outputs[node_instance_id] = node_outputs[node_instance_id]

            # 查找并执行分支
            true_branch, false_branch = _find_branch_nodes(node_instance_id, edges, nodes_by_id)
            active_branch = true_branch if result else false_branch
            inactive_branch = false_branch if result else true_branch

            ctx.log(f"执行 {'true' if result else 'false'} 分支 ({len(active_branch)} 个节点)")
            _execute_branch(active_branch, nodes_by_id, edges, ctx, nodes_dir, node_outputs)

            # 跳过非活跃分支：直接下游 + 传递闭包。合并点保护：除 IF 节点本身外
            # 还有活跃（已执行且未 skipped）上游的节点不跳过——那是分支汇合点，应正常执行；
            # 上游未全部定论的节点保守不标记（宁可按拓扑序执行，不错杀）
            queue = list(inactive_branch)
            while queue:
                cur = queue.pop(0)
                if cur in node_outputs:
                    continue
                other_ups = [
                    _get_node_id(e["source"]) for e in edges
                    if _get_node_id(e["target"]) == cur and _get_node_id(e["source"]) != node_instance_id
                ]
                if any(u not in node_outputs for u in other_ups):
                    continue
                if any(not node_outputs[u].get("skipped") for u in other_ups):
                    continue
                node_outputs[cur] = {"skipped": True}
                ctx.node_outputs[cur] = {"skipped": True}
                queue.extend(_find_downstream_nodes(cur, edges, nodes_by_id))

            continue

        # ForEach 循环节点
        if node_type == "control_foreach":
            inputs = _collect_inputs(node_instance_id, edges, ctx)
            config = node_def.get("config", {})
            items = inputs.get("items", config.get("items", []))

            if not isinstance(items, list):
                items = [items]

            ctx.log(f"ForEach 开始循环 ({len(items)} 项)")

            # 查找循环体节点：按 body 端口（新图）；无 body 连线时退回「全部下游」兼容旧图
            body_edges = [e for e in edges
                          if _get_node_id(e["source"]) == node_instance_id
                          and _get_port_id(e["source"]) == "body"]
            if body_edges:
                loop_body = [_get_node_id(e["target"]) for e in body_edges
                             if _get_node_id(e["target"]) in nodes_by_id]
            else:
                loop_body = _find_downstream_nodes(node_instance_id, edges, nodes_by_id)

            # 执行循环
            loop_results = []
            for i, item in enumerate(items):
                taskctx.check_cancel()
                ctx.log(f"ForEach 迭代 {i+1}/{len(items)}")
                # 注入循环变量
                ctx.set_var("item", item)
                ctx.set_var("index", i)
                ctx.set_var("total", len(items))

                # 执行循环体
                for body_node_id in loop_body:
                    taskctx.check_cancel()
                    body_node_def = nodes_by_id[body_node_id]
                    body_inputs = _collect_inputs(body_node_id, edges, ctx)
                    body_inputs["item"] = item
                    body_inputs["index"] = i
                    body_inputs["total"] = len(items)
                    body_config = body_node_def.get("config", {})

                    try:
                        result = _execute_node(body_node_def, body_node_id, body_inputs, body_config, ctx, nodes_dir)
                        node_outputs[body_node_id] = result
                        ctx.node_outputs[body_node_id] = result
                        loop_results.append(result)
                    except Exception as e:
                        ctx.log(f"ForEach 循环体节点 {body_node_id} 执行失败: {e}")
                        raise

            node_outputs[node_instance_id] = {"items_count": len(items), "results": loop_results}
            ctx.node_outputs[node_instance_id] = node_outputs[node_instance_id]
            continue

        # 数据节点：变量设置
        if node_type == "data":
            inputs = _collect_inputs(node_instance_id, edges, ctx)
            config = node_def.get("config", {})
            action = config.get("action", "")
            node_id = node_def.get("nodeId", "?")

            # 检查是否有自定义脚本（如微信消息解析、文本构建等）
            script_path = node_def.get("scriptPath")
            has_script = (script_path and os.path.exists(script_path)) or os.path.exists(
                os.path.join(nodes_dir, f"{node_id}.py"))

            if has_script:
                # 有自定义脚本，按动作节点执行
                _file_log(f"数据节点 {node_instance_id} (nodeId={node_id}) 有自定义脚本，按动作节点执行")
                try:
                    result = _execute_node(node_def, node_instance_id, inputs, config, ctx, nodes_dir)
                    node_outputs[node_instance_id] = result
                    ctx.node_outputs[node_instance_id] = result
                except Exception as e:
                    error_msg = f"节点 {node_instance_id} (nodeId={node_id}) 执行失败:\n{traceback.format_exc()}"
                    _file_log(f"数据节点 {node_instance_id} 执行异常: {e}")
                    return json.dumps({"ok": False, "node_outputs": node_outputs, "error": error_msg, "execution_log": ctx.execution_log}, ensure_ascii=False)
            else:
                # 内置数据操作（set/get/json_parse/regex_extract）
                if action == "set":
                    var_name = config.get("var_name", "var")
                    value = inputs.get("value", config.get("value"))
                    ctx.set_var(var_name, value)
                    node_outputs[node_instance_id] = {"var_name": var_name, "value": value}
                elif action == "get":
                    var_name = config.get("var_name", "var")
                    value = ctx.get_var(var_name)
                    node_outputs[node_instance_id] = {"var_name": var_name, "value": value}
                elif action == "json_parse":
                    text = inputs.get("text", "{}")
                    try:
                        parsed = json.loads(text) if isinstance(text, str) else text
                        node_outputs[node_instance_id] = {"parsed": parsed}
                    except json.JSONDecodeError as e:
                        node_outputs[node_instance_id] = {"error": str(e)}
                elif action == "regex_extract":
                    text = inputs.get("text", "")
                    pattern = config.get("pattern", "")
                    try:
                        match = re.search(pattern, text)
                        if match:
                            node_outputs[node_instance_id] = {"match": match.group(0), "groups": list(match.groups())}
                        else:
                            node_outputs[node_instance_id] = {"match": None, "groups": []}
                    except re.error as e:
                        node_outputs[node_instance_id] = {"error": str(e)}
                else:
                    node_outputs[node_instance_id] = {"result": inputs}

            ctx.node_outputs[node_instance_id] = node_outputs[node_instance_id]
            continue

        # 动作节点：执行用户脚本
        inputs = _collect_inputs(node_instance_id, edges, ctx)
        config = node_def.get("config", {})
        node_id = node_def.get("nodeId", "?")

        _file_log(f"节点 {node_instance_id} 收集输入: {list(inputs.keys())}, config={list(config.keys())}")

        try:
            ctx.log(f"执行节点 {node_instance_id} (nodeId={node_id}, inputs={list(inputs.keys())})")
            _file_log(f"节点 {node_instance_id} 开始执行 _execute_node")
            result = _execute_node(node_def, node_instance_id, inputs, config, ctx, nodes_dir)
            node_outputs[node_instance_id] = result
            ctx.node_outputs[node_instance_id] = result
            _file_log(f"节点 {node_instance_id} 执行完成: {list(result.keys()) if isinstance(result, dict) else type(result).__name__}")
            ctx.log(f"节点 {node_instance_id} 执行完成: {list(result.keys()) if isinstance(result, dict) else type(result).__name__}")
        except Exception as e:
            error_msg = f"节点 {node_instance_id} (nodeId={node_id}) 执行失败:\n{traceback.format_exc()}"
            _file_log(f"节点 {node_instance_id} 执行异常: {e}")
            ctx.log(error_msg)
            return json.dumps({
                "ok": False,
                "node_outputs": node_outputs,
                "error": error_msg,
                "execution_log": ctx.execution_log
            }, ensure_ascii=False)

    _file_log("工作流执行完成")
    ctx.log("工作流执行完成")
    return json.dumps({
        "ok": True,
        "node_outputs": node_outputs,
        "error": "",
        "execution_log": ctx.execution_log
    }, ensure_ascii=False)
