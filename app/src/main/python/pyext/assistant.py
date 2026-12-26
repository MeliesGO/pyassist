# pyext/assistant.py —— 语音助手指令分发（App 本体能力，非用户脚本）。
# 由 VoiceCommandDispatcher 经 ExecutionBus（scriptPath="internal:assistant"）→
# PythonExecutor → runner.run_internal 直接执行本模块 main()；extras 经线程本地注入。
# 调用方向：Kotlin → Python（run_internal），模块内部再经 pyassist bridge 回调 Kotlin。
#
# 输入（extras，均为字符串）：
#   voice_command  识别出的指令文本
#   voice_scripts  可选脚本清单 JSON：[{"id":1,"name":"签到","description":"..."}]
#   voice_workflows 可选工作流清单 JSON：同上结构
#   voice_history  最近对话 JSON：[{"user":"...","assistant":"..."}]（多轮上下文）
#   voice_config   配置 JSON：{"api_key":"","voice":"冰糖","style":"...","running":"在跑脚本名",
#                   "llm_provider":"openai|ollama"（旧值 mimo 归一为 openai）,"ollama_url":"http://127.0.0.1:11434","ollama_model":"qwen2.5-coder:3b",
#                   "openai_base_url":"...","openai_model":"...","openai_api_key":"..."}
#
# 输出契约（与主进程 VoiceCommandDispatcher 约定）：
#   需要主进程动作时，标准输出打印一行：
#     [VOICE_ACTION]{"action":"run_script","script_id":3,"script_name":"签到","parameters":{...}}
#     [VOICE_ACTION]{"action":"run_workflow","workflow_id":2,"parameters":{...}}
#     [VOICE_ACTION]{"action":"create_script","name":"喝水提醒","description":"...","code":"...","trigger":{"type":"cron","cron":"*/30 * * * *"}}
#     [VOICE_ACTION]{"action":"install_package","package":"requests"}
#     [VOICE_ACTION]{"action":"create_node","name":"天气查询","description":"...","category":"网络","code":"...","manifest":{...}}
#     [VOICE_ACTION]{"action":"stop"}
#   播报文本同步打印一行：[VOICE_SAY]<回复文本>（主进程悬浮条展示用）。
import json
import time

from pyassist import intent_extra
from pyext import agentckpt, mimo_tts, openai_llm, taskctx


def _llm_provider(config):
    """引擎归一化：ollama=本地 Ollama；其余（含旧值 mimo、空值）一律 openai（OpenAI 兼容云端，缺省内置 MiMo 端点）。"""
    return "ollama" if (config.get("llm_provider") or "") == "ollama" else "openai"


def _llm_timeout(config):
    """voice_config 里的 llm_timeout_sec（设置页「请求超时」，秒）；非法/缺省返回 None（各模块用内置默认）。"""
    try:
        t = int(config.get("llm_timeout_sec") or 0)
        return t if t > 0 else None
    except (TypeError, ValueError):
        return None


def _llm_kwargs(config):
    """LLM 调用公共透传参数：引擎 + 各后端地址/模型/Key + 请求超时。agent.run / codegen.generate_* 通用。"""
    return dict(provider=_llm_provider(config),
                api_key=config.get("openai_api_key") or None,
                ollama_url=config.get("ollama_url") or None,
                ollama_model=config.get("ollama_model") or None,
                openai_base_url=config.get("openai_base_url") or None,
                openai_model=config.get("openai_model") or None,
                # 判图引擎独立选择（follow=跟随主引擎；ollama/openai 强制；2026-10-04 本地判图慢→云端）
                vision_provider=(config.get("vision_provider") or "follow").strip(),
                timeout_sec=_llm_timeout(config))

ACTION_PREFIX = "[VOICE_ACTION]"
SAY_PREFIX = "[VOICE_SAY]"  # 旧协议前缀（Kotlin 兼容保留，新代码走 _emit）


def _emit(type_, **data):
    """P3 结构化事件：JSON 替代文本行前缀。Kotlin 按 __PA__ 前缀解析。
    JSON 自带转义（换行/引号），消灭 _enc/decodeEscapes 的转义/反转义链。
    A1：任务上下文中附 log 归属字段（并发 internal: 分流；Kotlin 消费端按 log 过滤，
    无上下文的旧形状不变）。"""
    data["type"] = type_
    lid = taskctx.get()
    if lid:
        data["log"] = lid
    print("__PA__" + json.dumps(data, ensure_ascii=False), flush=True)


def _emit_say(text):
    _emit("say", content=text)


def _emit_stream(text):
    _emit("stream", content=text)


def _emit_stage(name):
    _emit("stage", name=name)
# 流式回复行（Step 22）：LLM 边生成边发，主进程悬浮卡片实时上屏
STREAM_PREFIX = "[VOICE_STREAM]"
# 阶段行（Step 22）：think=解析中 / codegen=生成脚本中 / speak=播报中，悬浮卡片阶段进度用
STAGE_PREFIX = "[VOICE_STAGE]"


def _enc(text):
    """行协议内容编码：先转义反斜杠，再把换行转义为 \\n（Kotlin 侧对称解码）。
    保留 Markdown 多行结构（不再压平），同时不破行协议（防注入契约不变）。"""
    return (text or "").replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "").strip()


def _emit_action(action, **kw):
    payload = {"action": action}
    payload.update(kw)
    _emit("action", **payload)


_last_stream_ts = [0.0]


def _stream_cb(text):
    """LLM 流式回调：回复文本当前前缀发主进程。
    Phase 2 节流：LLM 每 token 回调一次全量前缀 → stdout IPC O(n²)；
    节流到 ≤100ms 一次（用户不可感知），[VOICE_SAY] 最终全文兜底保完整性。
    P3 后走 __PA__ JSON 通道（自带转义），原文直发，不再 _enc。"""
    now = time.time()
    if now - _last_stream_ts[0] < 0.1:
        return
    _last_stream_ts[0] = now
    if text:
        _emit_stream(text)


def _stage(name):
    """上报当前阶段（think/codegen/speak），悬浮卡片进度条展示用。"""
    _emit_stage(name)


def main():
    extras = intent_extra() or {}
    command = (extras.get("voice_command") or "").strip()
    if not command:
        print("[voice_assistant] 无指令，退出")
        return

    def _loads(key, default):
        try:
            return json.loads(extras.get(key) or "") or default
        except Exception:
            return default

    scripts = _loads("voice_scripts", [])
    workflows = _loads("voice_workflows", [])
    history = _loads("voice_history", [])
    config = _loads("voice_config", {})
    memory = _loads("voice_memory", [])  # P1：长期记忆条目（dispatcher 从 prefs 注入）
    # D4：向量记忆库召回——把与指令相关的历史经验/知识并入上下文（意图解析与 agent 共享）。
    # 注入条目带 [kind] 标记，agent.run 检测到即跳过自身的重复召回。
    # token 瘦身 P1：top_k=2 且只留强相关（score ≥ agent._RECALL_INJECT_MIN），每条截 _RECALL_INJECT_CHARS 字符；
    # 阈值常量 import 自 agent.py（同一组值，勿双份拷贝漂移）；没有强相关则 memory 保持原样。
    try:
        from pyext import agent as _agent
        from pyext import memdb
        recalled = ["[%s] %s" % (r["kind"], str(r["content"] or "")[:_agent._RECALL_INJECT_CHARS])
                    for r in memdb.db().recall(command, top_k=2)
                    if float(r.get("score") or 0) >= _agent._RECALL_INJECT_MIN]
        if recalled:
            memory = (memory or []) + recalled
            print("[voice_assistant] 记忆库召回 %d 条（强相关）" % len(recalled))
    except Exception as e:
        print("[voice_assistant] 记忆召回失败（忽略）: %s" % e)
    api_key = config.get("api_key") or None
    voice = config.get("voice") or "冰糖"
    style = config.get("style") or "自然、亲切的助手语气"
    running = config.get("running") or ""

    # P1 屏幕感知：指令里提到屏幕/页面/这里/当前内容时才读（无障碍读取有延迟，不常用不读）
    screen = ""
    if any(k in command for k in ("屏幕", "页面", "这个界面", "当前内容", "这里", "这个 app", "这个app")):
        _stage("读取屏幕内容")  # P2-3：读屏动作上屏告知（信任透明）
        try:
            from pyassist import accessibility
            lines = accessibility.screen_text() or []
            screen = " / ".join(str(x) for x in lines[:25])[:400]
        except Exception:
            pass

    print("[voice_assistant] 指令：%s（候选脚本 %d / 工作流 %d）" % (command, len(scripts), len(workflows)))

    # Skill 快捷通道（dispatcher 触发词命中后 force_agent=1）：跳过意图解析，直接 agent + 模板执行
    if extras.get("force_agent") == "1":
        skill_name = extras.get("skill_name") or ""
        skill_template = extras.get("skill_template") or ""
        skill_tools = _loads("skill_tools", [])
        _stage("使用技能：%s" % skill_name)
        task = (skill_template + "\n\n用户指令：" + command) if skill_template else command
        print("[voice_assistant] 技能强制 agent：%s" % skill_name)
        # F2：技能任务同样支持后台化（silent 的技能场景如自动修复在 _run_agent_maybe_bg 内保持同步）
        done, final = _run_agent_maybe_bg(task, config, history, memory,
                                          allowed_tools=set(skill_tools) if skill_tools else None,
                                          source=skill_name or None)
        if not done:
            note = "任务量较大，我转到后台继续处理，完成后会给你发通知"
            _emit_say(note)
            _speak(note, config, api_key, voice, style)
            return
        final = (final or "完成了").strip()
        _emit_say(final)
        _speak(final, config, api_key, voice, style)
        return

    # ─── P0 消灭双重 LLM：matchLocalIntent（Kotlin 层）未命中的 → 直接 agent.run ───
    # agent 的 function calling 天然覆盖所有 intent 分支（run_script/create_script/remember/forget/
    # multi/create_automation 等），一次 LLM 完成分类+执行；不再经过 parse_intent 中间商
    # （消灭误路由 + 延迟减半 + token 减半）。matchLocalIntent 已精确匹配 stop/时间/电量/日期。
    _stage("思考执行中")
    _handle_agent(command, {"parameters": {"task": command}},
                  config, api_key, voice, style, history, memory)
    return

    # ── 以下为旧 parse_intent 路由（已被上方 agent 直连替代，保留供回退参考）──
    if False:
        pass  # noqa — 下方为死代码（原 intent 路由，已被 agent 直连替代）

    # 先出动作行（主进程异步启动目标），再播报，两条链路并行不等
    if intent == "run_script":
        params = result.get("parameters") or {}
        if result.get("kind") == "workflow":
            _stage("查找工作流")
            wid = _as_int(result.get("workflow_id"))
            valid = {w.get("id") for w in workflows}
            if wid is not None and wid in valid:
                wname = result.get("script_name") or ""
                # P0 确认门：LLM 匹配的工作流名与指令原文不重合（疑似 ASR/模型误匹配）→ 先问一句
                if wname and not _name_in_command(wname, command):
                    _emit_action("confirm_run", kind="workflow", workflow_id=wid,
                                 workflow_name=wname, parameters=params)
                    response = "你是要运行工作流《%s》吗？说「确认」就执行" % wname
                else:
                    _stage("正在执行工作流")
                    _emit_action("run_workflow", workflow_id=wid,
                                 workflow_name=wname, parameters=params)
            else:
                response = "没有找到对应的工作流，请先创建它"
        else:
            _stage("查找脚本")
            sid = _as_int(result.get("script_id"))
            valid = {s.get("id") for s in scripts}
            if sid is not None and sid in valid:
                sname = result.get("script_name") or ""
                # P0 确认门：同上（防误识别直接跑错脚本）
                if sname and not _name_in_command(sname, command):
                    _emit_action("confirm_run", kind="script", script_id=sid,
                                 script_name=sname, parameters=params)
                    response = "你是要运行脚本《%s》吗？说「确认」就执行" % sname
                else:
                    _stage("正在执行脚本")
                    _emit_action("run_script", script_id=sid,
                                 script_name=sname, parameters=params)
            else:
                response = "没有找到对应的脚本，请先创建它"
    elif intent == "stop":
        _stage("正在停止")
        _emit_action("stop")

    # 回复文本同步给主进程悬浮条（单行，换行替换为空格防破坏行协议）
    _emit_say(response)
    ok = _speak(response, config, api_key, voice, style)
    print("[voice_assistant] 播报%s" % ("完成" if ok else "失败（TTS 合成/播放出错）"))


def _should_upgrade_to_agent(command, result):
    """P2 unknown 升级判定：非错误回退、去掉零碎后长度 ≥6 的指令视为实质任务。
    闲聊短句（"你好"）、ASR 碎片、接口失败回退（error 标记）不升级。"""
    r = result or {}
    if r.get("intent") != "unknown" or r.get("error"):
        return False
    if (r.get("response_text") or "").startswith(("大模型", "没听清")):
        return False
    return len((command or "").strip()) >= 6


def _speak(text, config, api_key, voice, style):
    """按配置的播报引擎发声（local=sherpa 本地合成，失败/未就绪自动回退云端 MiMo）。
    静默模式（AI 聊天页，config.silent=true）跳过发声只出文字。
    P3：静音/勿扰联动——config.mute_on_silent=true 且手机静音/震动时跳过播报（文字照常）。"""
    if config.get("silent"):
        print("[voice_assistant] 静默模式，跳过播报")
        return True
    if config.get("mute_on_silent"):
        try:
            from pyassist import _bridge
            rm = _bridge.get_bridge().device.ringerMode()
            if rm in (0, 1):  # AudioManager.RINGER_MODE_SILENT / VIBRATE
                print("[voice_assistant] 手机静音/震动（ringerMode=%s），跳过播报" % rm)
                return True
        except Exception:
            pass
    _stage("speak")
    if (config.get("tts_engine") or "mimo") == "local":
        from pyext import local_tts
        ok = local_tts.speak(text)
        if not ok:
            print("[voice_assistant] 本地播报失败，回退云端 MiMo")
            ok = mimo_tts.speak(text, api_key=api_key, voice=voice, style=style)
        return ok
    return mimo_tts.speak(text, api_key=api_key, voice=voice, style=style)


def _gather_context():
    """收集当前环境上下文，供代码生成参考。"""
    context = {}

    # 已有脚本列表（从 extras 获取）
    try:
        extras = intent_extra() or {}
        scripts = json.loads(extras.get("voice_scripts") or "[]")
        context["scripts"] = [{"id": s["id"], "name": s["name"], "description": s.get("description", "")} for s in scripts]
    except Exception:
        pass

    # 已有工作流列表
    try:
        workflows = json.loads(extras.get("voice_workflows") or "[]")
        context["workflows"] = [{"id": w["id"], "name": w["name"]} for w in workflows]
    except Exception:
        pass

    # 已安装包（直接复用 pip_manager 扫 pylibs 的 dist-info；bridge 上没有对应方法，
    # 之前调 get_bridge().listRuntimePackages() 永远 AttributeError 被静默吞掉）
    try:
        import os as _os
        import sys as _sys
        import pip_manager
        pylibs = next((p for p in _sys.path if _os.path.basename(p.rstrip("/")) == "pylibs"), None)
        if pylibs:
            context["packages"] = json.loads(pip_manager.list_runtime(pylibs))
    except Exception:
        pass

    # 设备状态
    try:
        from pyassist import device
        battery = device.battery()
        context["device"] = {
            "battery": battery.get("level", -1),
            "charging": battery.get("charging", False)
        }
    except Exception:
        pass

    return context if context else None


def _handle_create(command, result, config, api_key, voice, style):
    """语音编程（Step 19）：ack 即时播报 → codegen 生成 → 动作行交给主进程建脚本 → 结果播报。"""
    params = result.get("parameters") or {}
    requirement = (params.get("requirement") or "").strip() or command
    ack = _enc(result.get("response_text") or "好的，我来写这个脚本，稍等")
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    # 收集上下文信息
    context = _gather_context()

    from pyext import codegen
    # 代码生成跟随所选引擎（openai=云端自定义平台/内置 MiMo 端点；ollama=本地，小模型编程能力弱）
    _stage("正在生成脚本代码")
    print("[voice_assistant] 生成脚本中（%s）：%s" % (_llm_provider(config), requirement[:60]))
    r = codegen.generate_script(requirement, context=context, **_llm_kwargs(config))
    if r.get("error"):
        response = "创建失败：" + r["error"]
    else:
        _emit_action("create_script", name=r["name"], description=r.get("description") or "",
                     code=r["code"], trigger=r.get("trigger") or {"type": "none"})
        response = "脚本《%s》已创建" % r["name"]
        if (r.get("trigger") or {}).get("type") == "cron":
            response += "，定时规则已一并设置"
        else:
            response += "，可以在脚本列表里手动运行"
    _emit_say(response)
    ok = _speak(response, config, api_key, voice, style)
    print("[voice_assistant] 语音编程播报%s" % ("完成" if ok else "失败"))


def _handle_install_package(command, result, config, api_key, voice, style):
    """语音安装包：提取包名，发动作行给主进程执行 pip install。"""
    params = result.get("parameters") or {}
    package = (params.get("package") or "").strip()
    if not package:
        # 尝试从指令中提取包名（兜底）
        import re
        m = re.search(r'(?:安装|装一下|帮我装)\s+(\S+)', command)
        package = m.group(1) if m else ""
    if not package:
        response = "没听清要安装哪个包，请再说一次"
        _emit_say(response)
        _speak(response, config, api_key, voice, style)
        return

    ack = _enc(result.get("response_text") or "好的，正在安装 %s，请稍等" % package)
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    # 上报安装阶段
    _stage("正在查找依赖包")
    print("[voice_assistant] 开始安装包：%s" % package)
    _stage("正在安装 %s" % package)

    # 发动作行给主进程执行 pip install（异步，结果由主进程播报）
    _emit_action("install_package", package=package)
    print("[voice_assistant] 安装包动作已发送：%s" % package)


def _handle_create_node(command, result, config, api_key, voice, style):
    """语音创建节点：ack 即时播报 → codegen 生成节点 → 动作行交给主进程注册节点。"""
    params = result.get("parameters") or {}
    requirement = (params.get("requirement") or "").strip() or command
    category = (params.get("category") or "通用").strip()
    ack = _enc(result.get("response_text") or "好的，我来写这个节点，稍等")
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    from pyext import codegen
    _stage("正在生成节点代码")
    print("[voice_assistant] 生成节点中（%s）：%s" % (_llm_provider(config), requirement[:60]))
    r = codegen.generate_node(requirement, category=category, **_llm_kwargs(config))
    if r.get("error"):
        response = "创建节点失败：" + r["error"]
    else:
        _emit_action("create_node",
                     name=r["name"],
                     description=r.get("description") or "",
                     category=r.get("category") or "通用",
                     node_type=r.get("node_type") or "action",
                     code=r["code"],
                     manifest=r.get("manifest") or {})
        response = "节点《%s》已创建，可以在工作流编辑器里使用了" % r["name"]
    _emit_say(response)
    ok = _speak(response, config, api_key, voice, style)
    print("[voice_assistant] 节点创建播报%s" % ("完成" if ok else "失败"))


def _handle_create_panel(command, result, config, api_key, voice, style, scripts):
    """AI 写面板：ack 即时播报 → codegen 生成面板定义+新脚本 → 动作行交给主进程落库。"""
    params = result.get("parameters") or {}
    requirement = (params.get("requirement") or "").strip() or command
    ack = _enc(result.get("response_text") or "好的，我来搭这个面板，稍等")
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    from pyext import codegen
    # 代码生成固定走云端 MiMo（同 create_script 的理由：本地小模型结构不稳）
    _stage("正在生成面板")
    print("[voice_assistant] 生成面板中（%s）：%s" % (_llm_provider(config), requirement[:60]))
    r = codegen.generate_panel(requirement, scripts=scripts, **_llm_kwargs(config))
    if r.get("error"):
        response = "创建面板失败：" + r["error"]
    else:
        _emit_action("create_panel",
                     name=r["name"], icon=r.get("icon") or "home", columns=r.get("columns") or 2,
                     sections=r["sections"], scripts=r.get("scripts") or [])
        n_cards = sum(len((s or {}).get("cards") or []) for s in r["sections"])
        n_scripts = len(r.get("scripts") or [])
        response = "面板《%s》已创建，共 %d 张卡片" % (r["name"], n_cards)
        if n_scripts:
            response += "，新建了 %d 个配套脚本" % n_scripts
        response += "，在脚本列表页查看"
    _emit_say(response)
    ok = _speak(response, config, api_key, voice, style)
    print("[voice_assistant] 面板创建播报%s" % ("完成" if ok else "失败"))


def _handle_create_automation(command, result, config, api_key, voice, style, scripts, workflows):
    """AI 代理模式：根据自然语言创建自动化工作流。

    流程：分析需求 → 生成脚本 → 创建触发器 → 绑定脚本
    """
    params = result.get("parameters") or {}
    requirement = (params.get("requirement") or "").strip() or command
    ack = _enc(result.get("response_text") or "好的，我来设置这个自动化，稍等")
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    # 收集上下文
    context = _gather_context()

    _stage("正在生成自动化脚本")
    print("[voice_assistant] 创建自动化中：%s" % requirement[:60])

    # 判断是脚本型还是工作流型自动化
    # 简单场景：生成脚本 + 触发器
    # 复杂场景：生成工作流（多节点编排）
    
    # 分析需求，决定触发器类型
    trigger_type, trigger_config = _analyze_trigger(requirement)

    if trigger_type == "unknown":
        # 无法确定触发器类型，降级为脚本
        from pyext import codegen
        r = codegen.generate_script(requirement, context=context, **_llm_kwargs(config))
        if r.get("error"):
            response = "创建失败：" + r["error"]
        else:
            _emit_action("create_script", name=r["name"], description=r.get("description") or "",
                         code=r["code"], trigger=r.get("trigger") or {"type": "none"})
            response = "自动化脚本《%s》已创建" % r["name"]
            if (r.get("trigger") or {}).get("type") == "cron":
                response += "，定时规则已一并设置"
    else:
        # 有明确触发器类型，生成脚本 + 触发器
        from pyext import codegen
        
        # 在需求中补充触发器信息
        enhanced_requirement = requirement
        if trigger_type == "cron":
            enhanced_requirement += f"\n\n触发方式：定时触发，cron 表达式为 {trigger_config.get('cron', '')}"
        elif trigger_type == "event":
            enhanced_requirement += f"\n\n触发方式：系统事件触发，事件类型为 {trigger_config.get('event', '')}"
            if trigger_config.get("event") == "network_change":
                # network_change 在任意网络变化（含连上）时触发，脚本需自行判断已断网
                enhanced_requirement += "（注意：该事件在任意网络变化时触发，脚本内请先判断当前是否已断网，不是断网直接 SystemExit）"
        elif trigger_type == "notification":
            enhanced_requirement += f"\n\n触发方式：通知监听触发"
        
        r = codegen.generate_script(enhanced_requirement, context=context, **_llm_kwargs(config))
        if r.get("error"):
            response = "创建失败：" + r["error"]
        else:
            # 使用分析出的触发器配置
            trigger = {"type": trigger_type}
            trigger.update(trigger_config)
            _emit_action("create_script", name=r["name"], description=r.get("description") or "",
                         code=r["code"], trigger=trigger)
            response = "自动化《%s》已创建" % r["name"]
            if trigger_type == "cron":
                response += f"，将在 {trigger_config.get('cron', '')} 时自动执行"
            elif trigger_type == "event":
                response += f"，将在 {trigger_config.get('event', '')} 时自动执行"
            elif trigger_type == "notification":
                response += "，将在收到通知时自动执行"

    _emit_say(response)
    ok = _speak(response, config, api_key, voice, style)
    print("[voice_assistant] 自动化创建播报%s" % ("完成" if ok else "失败"))


def _analyze_trigger(requirement):
    """分析需求，推断触发器类型和配置。

    Returns:
        (trigger_type, config_dict) 或 ("unknown", {})
    """
    import re
    req = requirement.lower()

    def _hour(h, pm=False):
        """下午/晚上时段 +12（1点→13、9点→21）；晚上12点=午夜 0 点。"""
        h = int(h)
        if not pm:
            return h
        if h == 12:
            return 0
        return h + 12 if h < 12 else h

    def _hour_noon(h):
        """中午时段：12点=正午 12 点，中午1点=13 点。"""
        h = int(h)
        return 12 if h == 12 else (h + 12 if h < 12 else h)

    # 定时触发：每N分钟/每N小时/每天N点。具体时段模式必须排在「每天(\d+)点」通用模式之前
    cron_patterns = [
        (r'每(\d+)分钟', lambda m: '*/%d * * * *' % int(m.group(1))),
        (r'每(\d+)小时', lambda m: '0 */%d * * *' % int(m.group(1))),
        (r'每天(凌晨|早上|上午)(\d+)点', lambda m: '0 %d * * *' % _hour(m.group(2))),
        (r'每天(下午|晚上)(\d+)点', lambda m: '0 %d * * *' % _hour(m.group(2), pm=True)),
        (r'每天中午(\d+)点', lambda m: '0 %d * * *' % _hour_noon(m.group(1))),
        (r'每天(\d+)点', lambda m: '0 %d * * *' % _hour(m.group(1))),
        (r'每小时', lambda m: '0 * * * *'),
        (r'每天', lambda m: '0 8 * * *'),  # 默认早上8点
        (r'工作日', lambda m: '0 8 * * 1-5'),
        (r'周末', lambda m: '0 8 * * 0,6'),
    ]
    for pattern, cron_func in cron_patterns:
        m = re.search(pattern, req)
        if m:
            return "cron", {"cron": cron_func(m)}

    # WiFi 连接：「连上家里的wifi」这类插字说法用正则覆盖（SSID 区分大小写，从原文提取）
    if re.search(r'(连上?|连接|接入|加入)\S{0,8}wifi', req):
        config = {"event": "wifi_connected"}
        ssid_match = re.search(r'wifi\s*[:：]?\s*([^\s,，。]+)', requirement, re.IGNORECASE)
        if ssid_match:
            config['ssid'] = ssid_match.group(1)
        return "event", config

    # 事件触发：关键词别名 → 事件名（取值须与 EventConfig.ALL 契约一致）
    event_keywords = [
        (('充电',), 'power_connected'),
        (('断电', '拔电'), 'power_disconnected'),
        (('插耳机', '耳机插入'), 'headset_plug'),
        (('蓝牙连接', '连上蓝牙', '蓝牙连上'), 'bt_device_connected'),
        (('蓝牙断开',), 'bt_device_disconnected'),
        (('屏幕亮', '亮屏'), 'screen_on'),
        (('屏幕灭', '息屏'), 'screen_off'),
        (('断网',), 'network_change'),  # 注意：任意网络变化都会触发，脚本内需自行判断是否已断网
        (('摇一摇',), 'shake'),
    ]
    for keywords, event in event_keywords:
        if any(k in req for k in keywords):
            return "event", {"event": event}
    
    # 通知触发：收到通知/通知来自
    if '通知' in req or '收到消息' in req or '微信' in req or 'qq' in req:
        config = {}
        # 提取包名
        package_map = {
            '微信': 'com.tencent.mm',
            'qq': 'com.tencent.mobileqq',
            '钉钉': 'com.alibaba.android.rimet',
            '飞书': 'com.ss.android.lark',
        }
        for keyword, package in package_map.items():
            if keyword in req:
                config['packages'] = [package]
                break
        return "notification", config
    
    return "unknown", {}


def _as_int(v):
    try:
        return int(v)
    except (TypeError, ValueError):
        return None


def _name_in_command(name, command):
    """确认门判定：匹配到的脚本/工作流名是否出现在指令原文里（去空白/标点宽松包含）。
    不重合说明 LLM 可能按语义猜了一个名字（ASR 误识别场景高发），需要用户确认。"""
    import re
    n = re.sub(r"[\s，。,.、！!？?「」《》()（）]", "", name or "")
    c = re.sub(r"[\s，。,.、！!？?「」《》()（）]", "", command or "")
    return bool(n) and n in c


# F2 后台任务：agent 运行超过该秒数仍未完成 → 转后台守护线程，语音通道立即释放；
# 完成时经 channel_agent 高优先级渠道发悬浮通知（NotifyApi.notifyHigh）。
_AGENT_SYNC_WAIT_SEC = 12

# F2 守护线程生命周期上限：转后台后 agent-task 线程最多存活该秒数（从线程启动计，
# 含前台 12s 等待窗口）。取值与 ExecutionBus 的 30 分钟任务超时对齐——同一任务等级的
# 最长合理寿命，此前守护线程无任何超时保护、可无限泄漏。到点线程自行收尾（发超时通知、
# finally 清续跑包）后退出；agent.run 本身无取消机制无法中断，内层 agent-run 线程残留
# 运行（daemon，不阻止进程退出；其线程表注册项 linger 至进程死亡——若它最终返回，
# 自身 finally 会注销），此为残留风险。
# 静默（聊天页/自动修复）同步等待路径同样受此上限约束——此前可无限期挂住调用方。
_AGENT_BG_MAX_SEC = 30 * 60


def _notify_agent_done(task, final):
    """F2：后台 agent 完成 → 悬浮通知（Python→Kotlin，channel_agent 渠道）。
    标题带任务摘要，正文为最终回答（截 240 字）；无通知权限时 NotifyApi 内部已降级日志。"""
    try:
        import time
        from pyassist import _bridge
        nid = int(time.time() * 1000) % 2000000000
        title = "任务完成：%s" % (task or "")[:20]
        _bridge.get_bridge().getNotify().notifyHigh(str(title), str(final or "完成了")[:240], nid)
    except Exception as e:
        print("[voice_assistant] 后台任务通知发送失败: %s" % e)


def _chat_post_done(task, final, source, silent=False):
    """P1 主动消息：opt-in 无头任务（extras chat_post=1）完成 → 成果写进 AI 聊天页（chatPost 桥）。
    silent=True（extras chat_silent=1）只入库亮角标不弹通知（日报/挖掘摘要类，A4 分级）。
    与悬浮通知互补：通知是入口，聊天页里的完整成果才是可继续对话的内容。"""
    try:
        from pyassist import chat_post
        text = (final or "").strip() or "任务完成（无文本成果）"
        src = (source or "").strip() or ((task or "")[:12] or "后台任务")
        resp = chat_post(text, src, silent=silent)
        print("[voice_assistant] 主动消息已写入聊天页: %s" % resp)
    except Exception as e:
        print("[voice_assistant] 主动消息写入失败: %s" % e)


def _headless_from_extras(extras):
    """无头任务推导（纯函数）：extras trigger ≠ "voice" = 定时/反思/目标/MCP run_task/通知摘要
    等无交互入口；聊天页/语音助手 = "voice"（silent=true 只是不 TTS，确认弹窗仍有人看）。
    trigger 缺失按有头（旧调用方/直跑默认交互面，不收紧既有弹窗行为）。"""
    trigger = ((extras or {}).get("trigger") or "")
    return bool(trigger) and trigger != "voice"


def _run_agent_maybe_bg(task, config, history, memory, allowed_tools=None, source=None):
    """F2 后台任务：agent.run 放守护线程跑，前台等 _AGENT_SYNC_WAIT_SEC 秒。
    窗口内完成 → (True, final)，调用方照旧同步播报；超时且非静默 → (False, None) 转后台，
    线程完成时发悬浮通知。静默模式（AI 聊天页/自动修复）不转后台——聊天气泡要同步收尾文本。
    A1 输出归属：主线程捕获 taskctx 任务 logId，agent-task 守护线程入口 bind_thread 透传
    （向 Kotlin 线程表注册），本线程全部 stream/step/say 事件归属本任务 logId——并发
    internal: 任务（反思/目标/MCP 等）各自分流，不再挤全局单槽互相击穿。
    source: 行动留痕（A3）的任务来源（skill_name：每日反思/MCP 任务/技能名）——extras 是线程
    本地的，agent 工作线程里读不到，必须由主线程捕获后显式透传。
    persona_name/persona_prompt 同理：人格卡（dispatcher 交互通道注入 extras，空串不传），
    主线程捕获后随 agent.run 透传，非空时在 SYSTEM_PROMPT 前插人格块（只影响语气风格）。
    headless 同理：主线程按 extras trigger 推导（≠"voice" = 定时/反思/目标/MCP run_task 等
    无交互入口；聊天页/语音助手 = "voice"，silent=true 只是不 TTS、确认弹窗仍有人看）——
    无头任务里需确认的工具不弹 120s 死等窗，agent 直接短路返回明确错误。
    ckpt_ctx 断点续跑：无头任务携带（agentckpt.context_from_extras 主线程构造），agent.run
    各段维护 filesDir/checkpoints/agent_<chain>.json；本线程收尾（finally）删除续跑包，
    超时强杀残留 → 主进程 ExecutionBus 换段续跑（resume=1/resume_seg=N/resume_chain=链id）。"""
    import threading
    state = {"done": False, "bg": False, "final": None}
    lock = threading.Lock()
    log_id = taskctx.get()  # A1：任务归属（runner.run_internal 在执行线程登记），透传给守护线程
    try:
        _extras = intent_extra() or {}
        headless = _headless_from_extras(_extras)
        # 无头预授权透传（发起方显式委托，如「教一遍就会」RecordGeneralizer 授权 mid 执行面；
        # 该键只能由发起链路写入，agent/技能自身无法经它自我抬权）
        auto_allow = str(_extras.get("auto_allow") or "").strip()
        # P1 主动消息 opt-in（extras chat_post=1）：完成时把成果写进 AI 聊天页（chatPost 桥）；
        # 来源名取 skill_name（录制泛化/常驻问答等），与 auto_allow 同源只能由发起链路写入；
        # chat_silent=1 静默入库只亮角标不弹通知（A4 分级：日报/挖掘摘要类用）
        chat_post_flag = str(_extras.get("chat_post") or "").strip() == "1"
        chat_post_src = str(_extras.get("skill_name") or "").strip()
        chat_post_silent = str(_extras.get("chat_silent") or "").strip() == "1"
        # 人格卡透传（dispatcher 交互通道注入 extras；空串不传，保持旧调用形态）
        persona_name = str(_extras.get("persona_name") or "").strip()
        persona_prompt = str(_extras.get("persona_prompt") or "").strip()
        # 断点续跑上下文（仅无头任务：交互通道超时后没人听结果，换段续跑无意义）——
        # 白名单键主线程捕获随 agent.run 透传（extras 线程本地，工作线程读不到）；
        # 续跑段（extras resume=1）经 resume_chain 定位上一段续跑包
        ckpt_ctx = agentckpt.context_from_extras(task, _extras, log_id) if headless else None
    except Exception:
        headless, auto_allow, chat_post_flag, chat_post_src, chat_post_silent = False, "", False, "", False
        persona_name, persona_prompt, ckpt_ctx = "", "", None

    def _work():
        try:
            # 生命周期上限：agent.run 放内层 agent-run 守护线程跑，本线程 join 最多
            # _AGENT_BG_MAX_SEC（见常量注释）；到点本线程不再等待/持有引用，自行收尾退出
            inner = {"final": None}

            def _agent_call():
                # A1：任务归属登记移入本线程（agent.run 的实际执行线程）——外层 agent-task
                # 线程只做 join/通知，不产生 agent 输出；超时残留路径注册项 linger 至进程
                # 死亡（agent 无取消机制，见 _AGENT_BG_MAX_SEC 注释），正常/异常收尾对称注销
                taskctx.bind_thread(log_id)
                try:
                    try:
                        from pyext import agent
                        _persona_kw = {}
                        if persona_prompt:
                            _persona_kw["persona_prompt"] = persona_prompt
                            if persona_name:
                                _persona_kw["persona_name"] = persona_name
                        inner["final"] = agent.run(task, history=history, memory=memory,
                                                   on_delta=_stream_cb, on_stage=_stage,
                                                   allowed_tools=allowed_tools, source=source,
                                                   headless=headless, auto_allow=auto_allow,
                                                   vision_model=(config.get("openai_vision_model") or "").strip() or None,
                                                   ckpt_ctx=ckpt_ctx,
                                                   **_persona_kw, **_llm_kwargs(config))
                    except taskctx.ScriptCancelled:
                        inner["cancelled"] = True
                    except Exception as e:
                        print("[voice_assistant] Agent 执行异常: %s" % e)
                        inner["final"] = "任务执行出错了：%s" % e
                finally:
                    # 与入口 bind_thread 对称注销（线程表不泄漏）
                    taskctx.unbind_thread()

            it = threading.Thread(target=_agent_call, name="agent-run", daemon=True)
            it.start()
            it.join(_AGENT_BG_MAX_SEC)
            if it.is_alive():
                # 到点 agent.run 仍在跑：agent 无取消机制无法中断，本线程丢弃等待、给终态回执后
                # 退出；内层线程残留运行（风险见 _AGENT_BG_MAX_SEC 注释），finally 仍会清续跑包
                print("[voice_assistant] 后台任务超时（%ds）未完成，已停止等待: %s"
                      % (_AGENT_BG_MAX_SEC, (task or "")[:60]))
                final = "后台任务超时未完成，已停止等待"
            elif inner.get("cancelled"):
                with lock:
                    state["done"] = True
                    state["final"] = taskctx.CANCELLED_MESSAGE
                return
            else:
                final = inner["final"]
            with lock:
                state["done"] = True
                state["final"] = final
                notify = state["bg"]
            # P1 主动消息：opt-in（extras chat_post=1）无头任务完成即写进 AI 聊天页——
            # 同步/后台/超时任何终态路径都发（超时文本即终态回执；静默任务没有
            # _notify_agent_done 的悬浮通知路径）
            if chat_post_flag:
                _chat_post_done(task, final, chat_post_src or (source or ""), chat_post_silent)
            if notify:
                _notify_agent_done(task, final)
        finally:
            # 断点续跑收尾（checkpoint_done 语义）：正常完成/异常/超时任一终态路径都删续跑包
            # ——此后超时不再续跑；超时强杀线程猝死走不到这里，文件残留正是主进程换段续跑的凭据
            if ckpt_ctx:
                agentckpt.clear(ckpt_ctx.get("chain"))

    t = threading.Thread(target=_work, name="agent-task", daemon=True)
    t.start()
    if config.get("silent"):
        t.join()  # 聊天页/自动修复：同步等结果
    else:
        t.join(_AGENT_SYNC_WAIT_SEC)
    with lock:
        if state["done"]:
            return True, state["final"]
        state["bg"] = True
    return False, None


def _handle_agent(command, result, config, api_key, voice, style, history, memory):
    """Step 50 Agent 模式：ack 即时播报 → agent 工具调用循环 → 播报最终回答。
    F2：长任务转后台，完成发悬浮通知（见 _run_agent_maybe_bg）。
    静默模式（AI 聊天页）不发 ack 的 SAY——回复区会被 agent 流式/最终回答覆盖，ack 只会闪一下；
    进度由 stage 状态行与思维链步骤事件承载。"""
    params = result.get("parameters") or {}
    task = (params.get("task") or "").strip() or command
    ack = (result.get("response_text") or "好的，我来处理，稍等").strip()
    if not config.get("silent"):
        _emit_say(ack)
        _speak(ack, config, api_key, voice, style)

    _stage("思考执行中")
    provider = _llm_provider(config)
    print("[voice_assistant] Agent 任务（%s）：%s" % (provider, task[:60]))
    done, final = _run_agent_maybe_bg(task, config, history, memory)
    if not done:
        note = "任务量较大，我转到后台继续处理，完成后会给你发通知"
        _emit_say(note)
        _speak(note, config, api_key, voice, style)
        return
    final = (final or "完成了").strip()
    _emit_say(final)
    ok = _speak(final, config, api_key, voice, style)
    print("[voice_assistant] Agent 播报%s" % ("完成" if ok else "失败"))


def _handle_multi(command, result, config, api_key, voice, style, scripts, workflows):
    """P0 多步任务：子意图序列逐个执行。
    立即型（run/stop/query/unknown）内联处理；生成型（create_*/install）复用各自 handler。"""
    subs = ((result.get("parameters") or {}).get("actions")) or []
    subs = [s for s in subs if isinstance(s, dict)]
    if not subs:
        response = result.get("response_text") or "没听清要做什么"
        _emit_say(response)
        _speak(response, config, api_key, voice, style)
        return

    ack = _enc(result.get("response_text") or "好的，我依次处理这 %d 件事" % len(subs))
    _emit_say(ack)
    _speak(ack, config, api_key, voice, style)

    replies = []
    for i, sub in enumerate(subs):
        si = sub.get("intent") or "unknown"
        print("[voice_assistant] 子任务 %d/%d：%s" % (i + 1, len(subs), si))
        if si == "run_script" or si == "run_workflow":
            params = sub.get("parameters") or {}
            if sub.get("kind") == "workflow":
                wid = _as_int(sub.get("workflow_id"))
                valid = {w.get("id") for w in workflows}
                if wid is not None and wid in valid:
                    _stage("正在执行工作流")
                    _emit_action("run_workflow", workflow_id=wid,
                                 workflow_name=sub.get("script_name") or "", parameters=params)
                    replies.append(sub.get("response_text") or "工作流已启动")
                else:
                    replies.append("没找到工作流《%s》" % (sub.get("script_name") or ""))
            else:
                sid = _as_int(sub.get("script_id"))
                valid = {s.get("id") for s in scripts}
                if sid is not None and sid in valid:
                    sname = sub.get("script_name") or ""
                    # 确认门在 multi 里同样生效（误匹配风险不因多步消失）
                    if sname and not _name_in_command(sname, command):
                        _emit_action("confirm_run", kind="script", script_id=sid,
                                     script_name=sname, parameters=params)
                        replies.append("脚本《%s》待你确认" % sname)
                    else:
                        _stage("正在执行脚本")
                        _emit_action("run_script", script_id=sid,
                                     script_name=sname, parameters=params)
                        replies.append(sub.get("response_text") or "脚本已启动")
                else:
                    replies.append("没找到脚本《%s》" % (sub.get("script_name") or ""))
        elif si == "stop":
            _stage("正在停止")
            _emit_action("stop")
            replies.append("已停止")
        elif si == "install_package":
            _handle_install_package(command, sub, config, api_key, voice, style)
        elif si == "create_script":
            _handle_create(command, sub, config, api_key, voice, style)
        elif si == "create_node":
            _handle_create_node(command, sub, config, api_key, voice, style)
        elif si == "create_panel":
            _handle_create_panel(command, sub, config, api_key, voice, style, scripts)
        elif si == "create_automation":
            _handle_create_automation(command, sub, config, api_key, voice, style, scripts, workflows)
        else:
            # query_status / unknown：只收集回复文本
            r = (sub.get("response_text") or "").strip()
            if r:
                replies.append(r)

        if replies:
            final = "；".join(replies)
            _emit_say(final)
            _speak(final, config, api_key, voice, style)
