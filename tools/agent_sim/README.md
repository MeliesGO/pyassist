# agent.py mock-LLM 行为仿真（tools/agent_sim）

对 `app/src/main/python/pyext/agent.py` 主循环 `run()` 的行为回归套件：mock LLM 按剧本应答，
驱动真实主循环 + 真实工具执行（workspace/codecheck/runner 全真），只对桥与外部服务打桩。
每个场景跑完自动断言关键行为（熔断次数/弹窗次数/轮次/沉淀 meta/产物落盘），失败即非零退出。
源起 /tmp/agent_sim（2026-09-21 收编进仓库，S0-S3 后桥面已对齐）。

## 什么时候必须跑

- **改动 `pyext/agent.py` 主循环（run/网关五道闸/G 系列防线）必跑**
- **改动 `_tool_gateway`/`_exec_tool` 工具网关（ToolGateway）必跑**
- **改动 `SYSTEM_PROMPT` 或纠偏文案（截断回填/连败提示/G5 注入）必跑**
- 改动危险分级 `_DANGER_LEVEL`、确认链路（pyext/popup.py、`_confirm_dangerous`）必跑
- 改动桥返回形状（AgentApi.kt）时：先对账 simlib.py 的 FakeAgentApi/FakePopup 再跑
- 例行全量回归：`tools/check.sh`（本套件是第三节，失败即红）

## 运行

```bash
tools/check.sh                                  # 三节全跑（推荐）
python3 tools/agent_sim/sim1_edit_loop.py       # 单跑某场景（host python3 直跑）
```

全部仿真合计 <2s（纯 host、无网络、LLM 全 mock），无 @slow 场景。
每个场景 HOME 独立 mkdtemp，不动仓库文件；大素材（sim2 的 4005 行脚本/sim4 的 8 份长文档）
一律运行时生成，仓库不收大文件。

## 打桩套路（simlib.py）

- **桩 `_chat_openai`**：剧本驱动——`scripted=[(content, calls, err) | Exception | callable]`，
  每轮 LLM 请求消费一条；`call(name, args)` 造工具调用；`round_tool/round_text/round_trunc`
  造一轮应答；callable 条目可看过往 messages 再决定应答。
- **桩 `_load_skills`/`memdb.db`/`apiinfo.index_text`/`mcpc.agent_tools`/`time.sleep`**：
  隔离外部依赖；memdb 是 mock，`remember_calls` 可取回沉淀 meta 做断言。
- **桥走真 `pyassist._bridge.set_bridge`** 注入 `FakeBridge`：
  - `FakePopup`：confirm（两态，high）/confirmAllowAll（三态，mid）共用剧本队列；
    契约对齐 pyext/popup.py（confirm 返回 "ok"/"cancel"/None，confirmAllowAll 多 "ok_all"）。
  - `FakeAgentApi`：createScript/updateScript 真实落盘 `$HOME/scripts/<id>.py`
    （run_script 同进程直读），updateScript 快照旧版进版本历史（rollback_script 可用）；
    返回形状对齐 AgentApi.kt（rpc 补 ok=true、updateScript 带 rollback_hint、
    readLogs(logId,limit) 双模式、scriptDisplayName 三态语义）。
  - 其余桥杂项面（toast/clipboard/tts/device…）`_Stub` benign 成功。
- **spy `_compress_context`**：记压缩事件（before/after tokens、entries_changed）进时间线。
- **取证面**：`run_scenario` 返回 `{timeline, final, stdout, pa_events, rounds_msgs,
  remember_calls, bridge, home, rounds}`——轮次/工具调用/弹窗/熔断/沉淀全部可断言。
  场景前置 `setup(home, bridge)`：落工作区文件、播种 `bridge.agent.logs` 运行日志（证据机检/
  轮询类场景用）；桥句柄可 stash 后由 callable 剧本轮次中途改数据（sim6b 轮询出新日志）。

## 怎么加新场景

1. 复制最近似的 simN 文件，命名 `sim<数字>_<事故名>.py`（`sim[0-9]*.py` 才会被 check.sh 拾取；simlib.py 不会被跑）。
2. 写剧本：每轮 LLM 一条 `round_tool/round_text/round_trunc`；危险工具配 `popup_script`。
3. 断言用 `Expect`：`ex.eq(got, want, label)` / `ex.check(cond, label, detail)`，
   `ex.watch(tag, res)` 登记后失败自动 dump 时间线；末尾 `ex.finish()`。
   辅助函数：`breaker_count/g5_intercepts/confirm_count/last_tool_content/round_contents/remember_metas`。
4. 大素材运行时生成；需要桥新面时先扩 FakeAgentApi（对齐 AgentApi.kt 返回形状），别桩过时契约。
5. 跑通后把「场景 ↔ 事故」对应关系补进下表。

## 场景 ↔ 真实事故对应

| 场景 | 事故 | 防线（被测机制） |
| --- | --- | --- |
| sim1 烂编辑循环 | 模型对不存在的锚点反复 edit 死循环 | Gate2 结果感知熔断 v2（同工具+同目标+同错误第 3 次回填熔断；恢复编辑成功不熔）、D3 连败提示、G6 相似片段反馈 |
| sim1b 消息级取证 | 同上，细到模型每轮看到的反馈全文 | 熔断文案/recoverable=false、D3 注入轮次、G6 反馈内容、恢复编辑成功回喂 |
| sim2 盲写大文件 | 一口气全量生成 4000 行脚本被 max_tokens 截断 | 截断不执行半截调用、纠偏文案指「骨架+patch_script 逐段填充」（2c 评审项3）、三连截如实收尾（2a）、紧凑版恢复（2b）、**骨架+连打 3 个成功补丁不被熔断**（2c 关键回归：v2 前第 3 个必熔） |
| sim3 计划漂移 | 5 步计划做 2 步宣布完成/谎报交付/编假证据 | G5 计划收尾核验（拦满 2 次+最后通牒）、S3 证据制计划（3c 标假 done 拦截）、**证据机检 v2**（3c 假路径打回→真实路径+logId 放行）、D5 沉淀诚实账本（completed=false） |
| sim4 该派不派 | 长文档盘点死磕主循环烧穿上下文 | G4 预算化压缩、压缩后回读通道（ws_read offset 分页取回尾部结论） |
| sim5 确认轰炸 | 一连 4-5 个 mid 危险工具连环弹窗 | mid 三态弹窗：允许一次=per 工具名缓存（5a 基线 3 弹）、本次任务都允许=全 mid 免弹（5b 2 弹）、high 照弹、拒绝后换参硬拒；v2 对照：熔断=0 不干扰确认链路 |
| sim6 空转轮询 | 盯状态等变化式空调用死循环（结果一直不变） | Gate2 结果感知熔断 v2 ③（ok 但同结果第 3 次=无进展 → 熔）、think nudge v2 停滞检测（连续 2 轮无写入+结果重复才提示；think 后移除）；6b 对照：轮询结果各异永不熔不 nudge |

现状 pin（刻意断言的已知行为，改动时会红、需评审后更新断言）：
- sim3b：最后通牒后用户可见文案=模型原话（谎言收尾），但沉淀账本诚实（completed=false）。
- sim4：被压缩文档的尾部结论（OMEGA_3/4）不在最终上下文——设计预期模型自行分页回读，剧本只回读了 doc1/2。

已解除的旧 pin（2026-09 机械闸校正包）：sim1「同路径恢复编辑被同目标指纹连带熔断、模型谎称改好而文件未动」——
熔断 v2 结果感知后恢复编辑（结果签名不同）不再被误熔，文件真实落盘，断言已翻转为新行为。
