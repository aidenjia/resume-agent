# AgentScope 2.0.3 原生记忆隔离实验

## 后续只读接入

原生工具在可选的 `memory-lab` 开发配置中开放，普通启动默认关闭。工厂保留 Harness 内置的总记忆开关关闭，只显式注册原生 `MemorySearchTool` 与受限的 `memory_get`，后者仅对 `MEMORY.md` 和 `memory/` 直接子项中的 Markdown 笔记委托原生按行读取。这样不会注册 `memory_save` 或 `session_search`，也不会将文件自动注入模型。

`ResumeReadOnlyMemoryTest` 在临时工作区写入虚构笔记。搜索结果返回来源和行号，读取工具返回原段，脚本仅根据后续推理拿到的工具结果作答。覆盖关闭、当前用户总笔记、每日笔记、跨用户拒绝和拒绝读取非记忆文件。测试前后记忆文件内容和清单相同。`ExternalMatchHttpTest` 验证开发配置只多出两个工具，原有简历证据校验不变。

2026-12-08，使用工作台已保存的 DeepSeek 官方配置对独立虚构笔记完成一次实测。同一用户的新会话依次执行 `memory_search` 和 `memory_get`，正确返回原段中的代号，笔记内容未变。不代表正式匹配已改用文件记忆。

## 原生记忆机制单独验证

本实验对应实施计划的阶段六，复用第 6～7 课的对照方法。运行真实 Harness 记忆组件，但由脚本模型固定工具调用及生成结果，输入为虚构项目。**无需 API Key，不发起外部模型请求，不读取工作台数据，也不修改业务 Agent 的配置。**

## 如何复现

在 `backend` 目录运行：

```powershell
.mvnw.cmd --batch-mode '-Dtest=NativeMemoryExperimentTest' test
```

如果本机已安装 Maven，可将 `.mvnw.cmd` 换成 `mvn.cmd`。共 8 个场景，每个都有独立的 JUnit 临时工作区。看终端里的 `[search]`、`[flush]`、`[merge]`，或者 `backend/target/surefire-reports/TEST-com.resumeagent.experiment.NativeMemoryExperimentTest.xml`。

## 1. 从搜到事实到用上事实

应用测试代码预先把虚构代号 `CEDAR-MEM42` 写进 Alice 的每日流水。会话 A 负责写入，会话 B 负责读取。关闭了工作区上下文注入、记忆 hooks 和上下文压缩，避免模型从其他渠道看到代号。实验组的模型只看到 `memory_search`，基线组不暴露工具。

- **基线**。相同用户和数据，关闭搜索工具。没有工具调用，脚本模型回答「没有找到依据」。
- **跨会话命中**。Alice 在会话 B 搜「项目代号」。验证了首次模型输入没有代号、原生工具调用成功且结果包含代号、下一轮模型输入的 `ToolResultBlock` 包含代号，以及最后回答引用了代号。
- **关键词未命中**。只把查询换成「项目编号」。工具执行成功，但返回没有匹配项。成功调用和命中是两件事。
- **用户隔离**。换成 Bob，保留会话 B 和同一关键词。工具没有返回 Alice 的代号。

脚本模型按预设发出搜索调用，并只根据返回的工具结果作答。实验验证的是工具链路和用户隔离，不证明真实模型会自主选择正确的关键词。

## 2. 后台写入和显式保存是两件事

两组都关闭所有模型工具，包括 `memory_save`。只切换记忆 hooks，输入同一句虚构更正「对外接口有 8 个」。

- hooks 关闭时，提取模型调用次数为 0，未出现每日流水。
- hooks 开启时，主模型先正常回复，后台提取模型收到更正内容并被调用 1 次。等后台任务结束后，`memory/YYYY-MM-DD.md` 中有提取结果。

因此，关掉工具不等于关掉后台记忆写入。在生产工厂里，两类开关仍分别关闭。

## 3. 归并会改写摘要，不负责验证履历

这一组关闭 hooks，固定先有 `MEMORY.md`（原记录称接口有 12 个），再有每日流水（用户更正为 8 个）。显式执行框架的 `MemoryConsolidator`，避免后台运行顺序影响结论。

- 脚本模型输出 8 个时，`MEMORY.md` 改为 8 个，旧的 12 个被替换。
- 脚本模型故意输出材料里不存在的 20 个时，框架仍把 20 个写进 `MEMORY.md`。两组的每日流水都保持不变。

这不是在测模型会不会出错，而是在确认**一旦归并输出出错，框架也会写下错误的摘要**。因此，项目仍只用已明确保存、带出处和版本的 SQLite 事实作为跨对话的履历证据，不把框架归并结果接到业务匹配。

参考 [AgentScope Java v2.0.3 Memory](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/memory.md)。
