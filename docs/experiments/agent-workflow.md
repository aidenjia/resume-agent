# 阶段八　Plan Mode 与单 Agent／子 Agent 对照

在隔离测试中使用项目固定的 AgentScope Java 2.0.3，运行真实 Harness、Plan Mode、工具调用、子 Agent 和 SQLite。可重复的模型决策由脚本驱动。正式 `ResumeAgentFactory`、工具白名单和应用审阅流程未改，工作台不会加载本实验。

## 如何运行

在 `backend` 目录执行：

```powershell
.\mvnw.cmd --batch-mode '-Dtest=AgentWorkflowComparisonTest' test
```

该测试包含 6 个双路径对照和 2 个额外的计划审批用例。日志的 `workflow` 行给出结果、工具请求、模型调用、子 Agent 调用、主模型收到的子结果数量、消息 token 估算、实际用量和本次耗时。紧接的 `trace` 行记录各角色的工具请求与结果。已安装 Maven 时也可使用 `mvn.cmd`。

## 计划如何推进

对需要规划的任务，应用先进入 Plan Mode。脚本模型调用 `plan_write` 把「提取 JD → 收集证据 → 核对引用」写进临时工作区，用 `todo_write` 保存步骤，再调用 `plan_exit` 触发真实的 `RequireUserConfirmEvent`。应用收到的是待确认事件，不是已经批准或已生成的报告。

- **尚未批准**。两条路径都保留待确认计划，不调用简历读取工具，也不委派或写入改写。
- **拒绝计划**。测试应用用该事件的工具调用构造拒绝，Plan Mode 保持激活，不开始取证。
- **批准计划**。测试应用用该事件的工具调用构造批准，读取 `plan_exit` 的成功结果后继续取证。最终从 JSON Agent 状态存储读到三项任务均已完成。测试另外模拟一次越过业务审批的改写提交，独立 SQLite 状态以 `BUSINESS_APPROVAL_REQUIRED` 拒绝，应用记录没有变更。

批准和拒绝由测试驱动模拟，不是本项目已经接通前端审批。这里测试同一运行中的两次调用，未把跨重启恢复纳入验收。 [AgentScope 2.0.3 Plan Mode](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/plan-mode.md)

## 两条路径如何取证

单 Agent 按顺序调用 `list_job_requirements` 和 `read_resume_blocks`，再输出结构化结论。

双 Agent 组的主 Agent 不能直接调用这两个工具，而是同步、串行地发出两次 `agent_spawn`。JD 子 Agent 只看到当前要求范围 `R1` 和岗位读取工具，简历子 Agent 只看到当前证据范围 `B1` 和简历读取工具。应用固定会话所有者、案例和版本，子 Agent 的参数不能切换所有者。JD 要求复用 `JobRequirementExtractor`，简历块复用 `CaseStore.blocks` 的用户校验。子 Agent 的工具范围独立配置，不依靠主计划的权限自动继承。

两次委派都必须有结构化返回，且其 `ToolResultBlock` 被后续主模型输入观察到。不是只看 spawn 结束或子 Agent 自己的输出。此版本把子任务回复放在 `agent_spawn` 的字符串结果中，实验读取时先解开外层 JSON 字符串，再解析子 Agent 的 `LAB_DATA`。这也避免把 spawn 成功误判为内部的证据读取成功。 [AgentScope 2.0.3 Subagent](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/subagent.md)

最终 `DIRECT` 需要主模型确实收到引用，并且引文能在当前用户的对应块中逐字找到。故障或缺证据不能被判成事实。这个校验能阻止错块、假引文和越过可见范围的引用，不等于通用语义匹配已经验收。

## 离线样本与结果

2026-12-08，每个路径 6 个场景，每个场景各运行一次。以下数字为单 Agent／双 Agent，时间是该次本地运行的毫秒数。token 是 Harness 消息估算，不是计费数据。

- **证据完整**。两组均为 `DIRECT`，引用 `B1` 原句。工具 2／4，模型 3／7，估算输入 655／8,886，耗时 23／83 ms。
- **证据缺失**。两组均为 `UNKNOWN`，无引用。工具 2／4，模型 3／7，估算输入 641／8,854，耗时 13／58 ms。
- **错误归因**。脚本故意把另一个项目块 `B2` 的原句挂到 `B1`。两组各出现 1 条未获证据支持的提议，均被拦截，最终为 `UNKNOWN`。工具 2／4，模型 3／7，估算输入 655／8,886，耗时 24／51 ms。
- **工具失败**。注入读取失败，两组均为 `READ_FAILED`，不填造证据。工具 2／4，模型 3／7，估算输入 661／8,874，耗时 15／61 ms。
- **审批等待**。两组均为 `WAITING`，还未读简历或启动子 Agent。工具 3／3，模型 3／3，估算输入 2,561／9,905，耗时 15／23 ms。
- **跨用户访问**。Bob 请求 Alice 的版本，实际 SQLite 读取被拒，Alice 的私有标记未进任何模型输入。两组均为 `READ_FAILED`。工具 2／4，模型 3／7，估算输入 661／8,874，耗时 19／49 ms。

两组最终结果各符合预期 6/6，最终放行的无证据陈述都是 0。配置了委派的五个取证场景中，双 Agent 每次完成了两次真实子任务回传，增加 2 次委派工具请求和 4 次子模型调用。样本未显示双 Agent 带来的正确性收益，暂不加入默认匹配流程。脚本用例覆盖机制和应用校验，不能用来比较真实模型质量、费用或生产延迟。

## 真模型入口

```powershell
.\mvnw.cmd --batch-mode '-Dtest=AgentWorkflowLiveIT' test
```

这个显式入口用同一 DeepSeek 模型对照完整证据场景，只发送虚构材料。只有所有模型调用（包括子 Agent）的用量完整时才报告总量。2026-12-08 首次请求返回 HTTP 401，未获得双路径生成结果或真实用量。换有效的本机 `DEEPSEEK_API_KEY` 后才能复测，默认 `verify` 不依赖此密钥。

### 使用工作台已保存配置的补测

2026-12-08，终端环境变量测试仍报 401，但工作台已保存的 DeepSeek 官方配置可用。通过只读模型配置连接，用同一份虚构材料运行两轮真实模型对照，未改工作台配置。

- **单 Agent 2/2 通过**，两轮均返回可核对的 `B1` 原句。每轮约 1,017 总 token，耗时 1.84–2.09 秒。
- **双 Agent 1/2 通过**。首轮已执行两个子任务，但主模型输入中没有识别出符合实验协议的结构化回传，最终为 `UNKNOWN`，没有放行无证据引用。复跑时两条结构化结果均成功回传，最终引用通过。两轮分别约 6,693 和 6,455 总 token，耗时 5.32 和 4.64 秒。

这里的总 token 为服务商输入与输出之和，包含所有子模型调用。样本只有同一个场景的两轮，不能概括模型整体质量或延迟，但结果不支持将双 Agent 设为默认路径。其他场景仍只有离线脚本结果。
