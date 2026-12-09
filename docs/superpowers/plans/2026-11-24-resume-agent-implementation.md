# 简历与岗位匹配工作台实施计划

后续按阶段实施，每一阶段都交付一个可运行入口、一组可复现输入和实际验收结果。先用离线脚本模型验证框架机制，再用同一组虚构样例验证真实模型行为。

**首版目标**　用户上传 PDF 或 DOCX、粘贴岗位描述（JD），查看逐条匹配证据，按需补充经历，并审阅和复制可直接采用的改写稿。

**后续目标**　在同一工作台加入确认后生成 Word 副本、版本预览和下载。按学习路线逐阶段验证 AgentScope 的工具调用、Skill 加载、短期会话恢复、长期记忆、上下文压缩和沙箱。

**技术基线**　Java 21、Spring Boot 3.5 系列、Maven Wrapper、AgentScope Java 2.0.3、Vue 3、Vite、TypeScript、Apache POI XWPF、嵌入式 SQLite 和 Docker Compose。第一阶段用实际构建锁定 Spring Boot 补丁版本与前端依赖，提交 Maven Wrapper 与 npm 锁文件。SQLite 随应用进程运行。 [AgentScope 2.0.3 快速开始](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/quickstart.md) · [Spring Boot 3.5 环境要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Vue 快速开始](https://vuejs.org/guide/quick-start.html) · [SQLite 进程内运行方式](https://www.sqlite.org/serverless.html)

## 0. 首版范围与阶段顺序

- 默认运行一台主机、一个后端实例、一个本地用户。Vue 与 Spring Boot 独立构建、独立启动，业务数据由嵌入式 SQLite 和本机文件持久化。开发时 Vite 代理 `/api` 到后端，开发启动绑定 `127.0.0.1`。Docker Compose 归入末期部署，前端服务提供 Vue 静态资源并代理后端 REST API 和 SSE。
- 首版接受一份 PDF 或 DOCX 和一份粘贴的 JD，岗位链接可随附作为来源。公开链接自动读取可在材料录入阶段完成后单独推进，失败时保留粘贴入口。
- 上传时将整份文件发给 DeepSeek OCR，解析成功后保存原件和逐页文本。匹配、追问和改写调用外部模型前，对发送的岗位要求与简历文本做基础脱敏。
- 首版交互顺序为 **上传简历 → 粘贴 JD → 查看匹配证据和可生成的初稿 → 按需回答追问 → 审阅并复制改写稿**。改写以简历证据及用户已确认的事实为依据。
- 实施顺序为 **基础骨架 → 材料录入与证据定位 → 匹配与 Skills → 追问与短期会话恢复 → 审阅与复制**。首版验收后再推进 **Word 副本与下载 → 长期记忆 → 上下文压缩 → Agent 协作对照 → Docker 部署和渲染沙箱**。
- 每阶段按“写清楚现象和预期 → 构造样例 → 观察模型输入、工具及持久化 → 复测”收尾。只有验收记录能支持“已经跑通”。多岗位对比和面试准备在首版稳定后使用相同数据模型扩展。 [学习路线与大纲](../../../学习路线与大纲.md)

## 1. 组件与数据边界

```mermaid
flowchart LR
    UI[Vue 工作台] -->|REST 和 SSE| API[Spring Boot API]
    API --> CASE[求职工作台服务]
    CASE --> DOC[简历导入与版本管理]
    DOC --> OCR[DeepSeek OCR]
    CASE --> DATA[(嵌入式 SQLite)]
    DOC --> FILES[(原件与版本文件)]
    CASE --> AGENT[HarnessAgent]
    AGENT --> TOOL[只读业务工具与 Skills]
    TOOL --> DATA
    AGENT --> STATE[(Harness 会话与工作区)]
    DOC -. 可选渲染阶段 .-> RENDER[离线渲染容器]
```

- **`/data/artifacts`** 保存原件和新版 DOCX。文档服务按 `ownerId` 和版本授权读写，以文件摘要、服务端 ID 和元数据定位。
- **`/data/app/workbench.db`** 保存岗位快照、匹配、待审阅修改、审批和用户明确保存的长期事实与偏好。业务服务维护版本和状态。Agent 通过受限只读工具读取当前有效事实。
- **`/data/harness/workspace` 与 `/data/harness/state`** 保存 Harness 短期会话历史和框架状态。当前模型上下文每轮生成，包含系统指令、当前请求、会话历史或摘要、实际加载的 Skill 和工具结果。
- **渲染专用目录** 保存交给渲染进程的单份文档与任务清单。输出经业务校验后入库，工作文件按任务清理。

本机免登录工作台使用固定用户标识和当前运行会话构造 `RuntimeContext.userId/sessionId`。从旧版升级时，原账户下的工作台归入本机工作台。一个工作台围绕一个岗位快照，可开多个会话。浏览器刷新默认重新加载同一会话。换一个会话时，已保存的业务成果仍可见，旧聊天只有通过同一 `sessionId` 才恢复，跨会话事实遵循长期记忆规则。

部署时分别保留 `/data/app`、`/data/artifacts`、`/data/harness` 三个逻辑目录，统一挂载在 `resume-data:/data`。业务服务用自己的存储组件读取业务文件。涉及 Harness workspace 内容时使用框架提供的 workspace I/O，保留以后切换 filesystem 实现的余地。 [AgentScope 2.0.3 文件系统](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/filesystem.md) · [Docker volumes](https://docs.docker.com/engine/storage/volumes/)

### 核心数据契约

- `Case(id, ownerId, activeResumeVersionId, activeJobSnapshotId)` 关联当前简历及岗位，保留可独立恢复的报告和待办。
- `ResumeVersion(id, ownerId, parentId, artifactKey, sha256)`。原件的 `parentId` 为空，改写生成子版本。`ResumeBlock(id, versionId, location, text, editable)` 的新版本按 OCR 页码定位，历史版本沿用段落或表格单元格定位。块 ID 属于一个版本。
- `JobSnapshot(id, ownerId, sourceType, sourceUrl, rawText, contentHash, capturedAt)` 保存分析时使用的正文。`JobRequirement(id, jobId, kind, sourceSpan, text)` 引用原句范围。岗位正文变更创建新快照。
- `MatchItem(requirementId, status, evidenceIds, explanation, question)` 使用 `DIRECT`（有直接证据）、`TRANSFERABLE`（有可迁移经验）、`UNKNOWN`（待确认）或 `GAP`（明确差距）。证据 ID 指向可见的简历块或已确认事实。充分材料或用户确认能证明差距时标记 `GAP`，材料不全时保留 `UNKNOWN`。
- `ConfirmedFact(id, ownerId, key, value, sourceRef, confirmedAt, scope, revision, supersedesId)`。会话内事实默认 `SESSION`，用户选择保存后使用 `USER`。业务查询只读取当前有效事实。修改和撤回有版本记录。
- `EditProposal(id, caseId, baseVersionId, requirementIds, blockId, beforeTextHash, afterText, evidenceIds, status)`。模型负责提出建议，后端核对结构、证据归属与重复目标段落。首版审阅保存建议 ID、用户决定和最终文本，后续 Word 写回复用这些记录。
- `AnalysisRun(id, caseId, resumeVersionId, jobSnapshotId, status)` 绑定一组输入。更新简历基准或岗位快照时旧报告保留历史，旧建议不能应用到新输入。SSE 对外发送 `id`、`type`、`runId` 和必要的 `data`。

## 2. 阶段一　可运行骨架与首个 Agent 工具调用

**产物**　启动 Vue 页面，点击一次「运行分析」，后端用 AgentScope 执行一次真实 Tool Calling 循环。页面依次看到 `run.started`、`tool.started`、`tool.completed`、`run.completed`。脚本模型生成预置工具请求和最终消息，实际运行 `HarnessAgent`、`Toolkit` 和只读工具。

- `backend/pom.xml`、`backend/.mvn/wrapper/maven-wrapper.properties`、`backend/mvnw`、`backend/mvnw.cmd` 固定 Maven、Java 与 AgentScope 构建基线。
- `backend/src/main/java/com/resumeagent/ResumeAgentApplication.java` 提供 Spring Boot 入口。
- `backend/src/main/java/com/resumeagent/jobanalysis/` 下的 `JobAnalysisAgentService.java`、`ScriptedAnalysisModel.java`、`JobRequirementTools.java` 和 `JobAnalysisController.java` 组装 Harness、脚本模型、只读工具 `read_job_requirement` 与 HTTP 接口。新增业务按功能归类。
- `backend/src/main/resources/application.yml` 提供运行配置，`backend/src/test/java/com/resumeagent/jobanalysis/JobAnalysisControllerTest.java` 验证实际工具调用和 HTTP 事件。
- `frontend/package.json`、`frontend/vite.config.ts`、`frontend/src/App.vue` 与 `frontend/src/features/job-analysis/` 提供 Vue 单页、开发代理 `/api` 和示例事件展示。
- 根目录 `.editorconfig`、Maven Spotless、前端 ESLint 与 Prettier 固定代码规范。`README.md` 提供独立启动和检查命令。

本计划的 Maven Wrapper 命令在 `backend/` 执行，前端在 `frontend/` 执行 npm 命令，也可从仓库根目录使用 `npm --prefix frontend`。

- [x] 本地检查 JDK 21、Maven Wrapper 3.9.11 与 Node 24。两个模块使用独立端口启动，容器验收归入最后的部署阶段。
- [x] 用 `JobAnalysisControllerTest` 验证实际请求 `read_job_requirement`，工具返回 `R1`，终态引用相同证据，每次运行使用不同 ID。先观察示例端点返回 `404`，再验证完整事件链。
- [x] 组装 `HarnessAgent`。设置 `RuntimeContext`、注册只读工具、关闭通用文件和 shell 工具、自动记忆写入和子 Agent。通过 `streamEvents()` 映射事件。演示使用虚构数据，框架日志保留本次调用轨迹。
- [x] 增加 `GET /api/health`，返回 `{"status":"UP","mode":"offline"}`。`POST /api/job-analysis/runs` 无必填输入，使用 `text/event-stream` 返回本次运行。Vue 使用 `fetch` 读 POST SSE，断开后能重新发起一次独立示例调用。
- [x] 本地检查通过 Maven Wrapper `verify` 与 `npm run check`。浏览器已验证桌面、窄屏、键盘启动、HTTP 失败后重试及四类事件。真实模型模式在匹配阶段使用虚构资料单独验收。

首个端到端用例使用固定返回 `{"requirementId":"R1","text":"能追踪 Agent 工具调用"}`。对 `/api/job-analysis/runs` 做 HTTP 验收时，检查响应类型、四类事件顺序、`tool.completed` 的工具名与证据 ID，以及 `run.completed` 引用相同的 `R1`。另测工具抛错时以 `run.failed` 结束。保留 `RuntimeContext` 的测试标识与两次模型请求顺序。这个阶段对应第 1～4 课的 Builder、ReAct 循环、workspace 和上下文边界。

## 3. 阶段二　上传、解析和可定位证据

**当前导入**　PDF 和 DOCX 统一交给 DeepSeek OCR。`DeepSeekOcrClient` 从响应读取逐页文字，`ResumeService` 保存原件和带页码的证据块。匹配对整页文本脱敏并校验引用。解析失败时保留当前版本，可重新上传。以下为迁移前的阶段记录。

- [x] 初始化 SQLite schema 与本地登录。单个账户由服务端配置，登录后通过 HTTP Session 和 CSRF 保护变更接口。重启后可重新登录并以稳定的用户 ID 找回工作台。`POST /api/cases` 创建工作台，`GET /api/cases/{caseId}` 返回现有状态。越权资源统一按不可见处理。
- [x] `POST /api/cases/{caseId}/resumes` 接收 `multipart/form-data`。限制上传 10 MiB，校验 DOCX 容器和关键部件后再解析，按顺序读取正文及表格单元格。用服务端 ID 存原件并计算 SHA-256，保留段落位置和样式复杂度信息。对图片、文本框等未能解析的区域，在预览中提示覆盖范围。
- [x] `PUT /api/cases/{caseId}/job` 接收 `{text,sourceUrl}`，正文必填，URL 可选，生成可追溯快照。前端显示原文和来源。解析或录入失败时允许重新提交当前步骤。
- [x] 用包含中文、列表、表格、跨 run 文本的合成 DOCX 验证 `GET /api/cases/{caseId}/resumes/{versionId}/blocks` 能定位同一段落，验证错误类型、超限、空正文和越权访问。用 `.\mvnw.cmd '-Dtest=DocxResumeParserTest,CaseAccessTest' test` 与浏览器验收。

**实测记录**　后端 `clean verify` 通过 16 项测试，前端 `npm.cmd run check` 通过 5 项测试与生产构建。Chromium 使用合成 DOCX 验证了登录重试、无效文件后重传、表格证据定位、保存 JD 和刷新恢复。后端重启并重新登录后，工作台 ID、岗位快照、证据 ID 和原件 SHA-256 均保持一致。

## 4. 阶段三　岗位匹配、运行时 Skills 与 SSE

**文件范围**　`backend/src/main/java/com/resumeagent/agent/ResumeAgentFactory.java`、`EvidenceTools.java`，`backend/src/main/java/com/resumeagent/match/MatchService.java`、`MatchValidator.java`，`backend/src/main/resources/skills/job-fit-analysis/SKILL.md`、`references/evidence-rules.md`，`frontend/src/features/job-analysis/MatchReportPanel.vue`。真实模型接入时补充 `ModelConfiguration.java`。

- [x] `POST /api/cases/{caseId}/analyses` 绑定简历版本与 JD 快照并返回 `runId`。`GET /api/cases/{caseId}/runs/{runId}/events` 流式返回有序业务事件。`GET /api/cases/{caseId}/runs/{runId}` 返回已持久化状态和报告。断线后先加载持久状态，仍在运行时用 `Last-Event-ID` 重连。模型失败或进程重启造成运行中断时，保留已上传的简历和已录入的 JD，页面提供「重试」，用相同输入新建一次运行。
- [x] `HarnessAgent` 使用 Classpath 打包运行时 Skill。业务工具 `list_job_requirements`、`read_resume_blocks` 只在当前工作台读取有限范围。先从 JD 取硬性要求、核心职责和加分项，保留原句定位。结构化匹配输出必须通过后端校验，逐项核对证据存在、归属和原句范围。无效结果不给出成功报告。
- [ ] 混合结果示例使用四类状态。用户可从每条判断点回 JD 原句和相应的简历段落或已确认事实。概览展示核心要求直接覆盖数、待确认数与硬条件缺口，核心要求总数作为覆盖分母，分母为零时显示暂无核心要求。优先展示 1～3 条可行动的改写或补证事项。
- [ ] 在模型调用边界检查真实模式的输入。JD 提取只传岗位正文，匹配、追问与改写只传相关要求、简历片段和已确认事实。对直接消息、会话历史及工具回填统一检查，确保绕经这些路径的内容也经过本地脱敏，保留可回查的证据 ID。测试用虚构姓名、手机号、邮箱，并检查实际发送的请求。
- [ ] 构造短问答与详细匹配对照。检查 Skill 元数据出现、`load_skill_through_path` 调用、工具返回实际正文、详细任务按需读取参考资料。另用虚构样例实际调用页面配置的 OpenAI 兼容模型。缺少配置时提供明确提示。匹配结果和事件流分别记录可核验的运行证据。 [AgentScope 2.0.3 Skills](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/skill.md)

**第一轮实测**　脚本模型加载 `job-fit-analysis` 和证据校验参考文件，随后调用两个只读工具。以「开发 Agent 工具」和「三年以上 Go 开发经验」为岗位要求，合成简历得到一条直接匹配和一条待确认。后端 27 项、前端 11 项测试通过，覆盖无效证据 ID 校验和 SSE 续传。浏览器验证岗位原句高亮、简历段落跳转、刷新后恢复报告和更换 JD 后隐藏旧报告。运行打包后的应用验证了重启后旧报告一致、中断任务标记失败，以及新任务仍能加载 Skill 并执行工具。

**外部模式联调**　OpenAI 兼容模型配置、模式选择、匹配时的本地脱敏、片段筛选和原文校验已实现。后端 42 项、前端 13 项测试通过。浏览器通过已打包的后端和本地兼容测试服务，验证同一材料切换模式、报告恢复和原文跳转。测试服务检查了五轮实际 HTTP 请求中的合成姓名、电话和邮箱。真实服务的启动命令被自动审批拦截，真实模型结果等待单独验收。

**当前匹配入口**　新报告统一由配置的外部模型生成。阶段一的示例入口和本地规则匹配已下线。已保存的简历、岗位描述和历史报告仍可查看。 [外部模型配置](../../../README.md#配置外部模型)

**工作台配置方式**　打开本机工作台后在「模型设置」填写 Base URL、模型名称和 API 密钥。连接测试使用当前表单发送一条固定短消息，保存后新的匹配立即使用保存配置。旧版工作台材料在本机继续可用。后端 38 项、前端 10 项测试通过。浏览器与本地兼容服务验证了免登录进入、测试失败提示、测试草稿、保存生效和材料匹配。重启打包后的后端后，配置和报告均可读取，使用保存的 API 密钥再次测试也通过。

## 5. 阶段四　追问、短期记忆与重启恢复

**文件范围**　`backend/src/main/java/com/resumeagent/chat/CaseChatService.java`、`ChatController.java`，`backend/src/main/java/com/resumeagent/agent/HarnessStateConfiguration.java`，`frontend/src/components/ConversationPanel.vue`。

- [ ] 使用稳定 `agentId` 与 `JsonFileAgentStateStore`。`POST /api/cases/{caseId}/sessions` 创建会话，`POST /api/cases/{caseId}/sessions/{sessionId}/messages` 提交回答并返回 `runId`。同一会话的模型调用串行执行，运行上限和超时由后端配置。
- [ ] 先显示已能判断的匹配结果及可生成的改写初稿。再根据硬性或核心要求里的 `UNKNOWN`，提供最多 3 条可能改变判断的追问。用户可以逐条回答或跳过。收集回答后展示提取的事实、来源消息和所属要求。
- [ ] 用户通过 `POST /api/cases/{caseId}/sessions/{sessionId}/facts/{candidateId}/confirm` 确认或修正后写入会话事实，只重新评估与该事实关联的匹配项及改写建议。其他项沿用已验证结果。跳过问题后对应判断保留 `UNKNOWN`。
- [ ] 以三组固定身份测试。同用户同会话重建 Java 进程后恢复短期历史，同用户新会话可以读业务报告但没有旧聊天，同 `sessionId` 的另一测试用户无法读取原用户数据。分别检查实际模型输入与 `GET /api/cases/{caseId}` 的恢复结果。停在待审阅或分析失败状态时重启，也应有可继续的页面入口。

## 6. 阶段五　逐条审阅与复制改写稿

**文件范围**　`backend/src/main/java/com/resumeagent/review/RevisionService.java`、`ReviewController.java`，`backend/src/main/resources/skills/resume-rewrite/SKILL.md`，`frontend/src/components/RevisionReview.vue`。

- [ ] `POST /api/cases/{caseId}/proposals` 创建改写建议集。依据当前报告、简历原文及已确认事实生成 `EditProposal`。服务端持久化，前端逐条展示原句、改写稿、改写原因及证据链接。对模型添加的数字、职责范围与技术名词要求可追溯的依据。
- [ ] `PATCH /api/cases/{caseId}/proposals/{proposalId}` 保存逐条审阅结果。用户可采纳、编辑后采纳或跳过。服务端核对建议归属和当前输入版本。点击「复制改写」时，页面复制用户最终采纳的文本。刷新后恢复审阅结果，原 DOCX 始终保留。

### 首版验收

- [ ] **改写可用**。使用一份脱敏的真实 DOCX 和一个真实岗位的 JD，从 Vue 走完整流程。至少一条改写达到用户愿意直接采用的标准，并能点回对应的 JD 原句和简历段落。编辑后采纳时，复制结果与最终文本一致。
- [ ] **缺口判断准确**。用缺少关键经历证据的用例验证「待确认」。跳过追问后保留该状态。确认一条新的相关事实后，检查相应匹配项和改写稿更新，其他项保持原有结果。
- [ ] **失败后能继续**。模拟一次模型超时或错误，确认原简历和已粘贴的 JD 仍可用。刷新后点击「重试」，使用同一份材料获得报告，无需重新上传或粘贴。

### 首版之后　确认写回、Word 新版本与预览

**文件范围**　`backend/src/main/java/com/resumeagent/review/ReviewController.java`，`backend/src/main/java/com/resumeagent/resume/DocxVersionWriter.java`，`frontend/src/components/RevisionReview.vue`、`ResumePreview.vue`。

- [ ] `POST /api/cases/{caseId}/apply` 接收 `{baseVersionId,jobSnapshotId,selectedEdits,idempotencyKey}`。同一幂等键与相同请求返回同一结果，键相同而请求内容不同时返回 `409`。校验当前版本、岗位快照、所有者、建议归属、目标段落原文哈希，以及同一段落只有一项被选中。校验失败要求刷新审阅状态。
- [ ] 将选中修改写入基准版本的副本。按工作台串行执行修改发布，提交时复核当前版本与岗位快照。先写同卷临时文件，重新打开核验、计算摘要，原子移动到版本路径，再在一个 SQLite 事务提交版本、审批和幂等结果。中途失败保留可重试的建议，未登记的输出不对外暴露，恢复时清理未登记文件。原件和已提交历史可按版本查阅。
- [ ] 初次支持写回时，允许改写样式简单的正文及表格段落，保留段落属性和可继承的文本样式。对有特殊内联元素或存在多个不可安全映射样式的段落保留复制路径。浏览器显示结构化预览，`GET /api/cases/{caseId}/versions/{versionId}/file` 下载真实文件。
- [ ] 用四条建议、采纳两条的固定 DOCX 验证。断言原件哈希、两个被选中段落、新版的未选段落、样式、损坏回滚、重复请求只生成一版、过期审批返回 `409`。在 Word 或 LibreOffice 打开生成物，检查项目样例的分页与列表，再记录前端预览对照。 [Apache POI DOCX 接口](https://poi.apache.org/components/document/)

**当前实现**　工作台已接入 Word 副本的选择、发布、改前改后对照和下载。后端从已采纳的审阅记录读取最终稿，使用基准 DOCX 的 SHA-256 和唯一原句核对写入目标。用虚构 DOCX 的四条建议采纳两条，已在 Chrome 验证生成、下载、重试和刷新恢复，在 Microsoft Word 验证原件与副本均为一页且保留表格。测试覆盖原件摘要、两处改写、未选段落、基本样式和损坏原件时不发布版本。

## 7. 阶段六　长期记忆、修订与归并

**文件范围**　`backend/src/main/java/com/resumeagent/memory/FactMemoryService.java`、`MemoryTools.java`、`MemoryController.java`，`frontend/src/components/SavedFactsPanel.vue`，`backend/src/test/java/com/resumeagent/memory/MemoryIsolationTest.java`。

- [ ] `GET /api/memory/facts` 查看当前有效事实与偏好。使用 `POST /api/memory/facts` 从已确认会话事实显式保存，`PATCH /api/memory/facts/{id}` 修订，`DELETE /api/memory/facts/{id}` 撤回。后端按用户过滤，保存来源与版本。整体数据删除须覆盖该用户存储与会话资料，具体保留周期随部署环境确认。
- [ ] 用只读工具 `find_confirmed_facts` 根据要求、项目和关键词查询有效事实，返回少量摘要、事实 ID 和来源，缺少证据时由 Agent 继续问用户。用户确认才新增或更新记忆。检索按用户、有效版本、当前任务相关性过滤。相同来源和键值的重复写入合并，内容冲突时交给用户选定版本。
- [x] 参照第 6～7 课，另外用虚构数据建立隔离实验，观察框架 `memory_search` 与 daily log → `MEMORY.md` 的归并，以及未命中、错误摘要和覆盖冲突。默认业务关闭自动写入，避免模型总结直接成为履历依据。实验记录分别检查文件写入、工具命中和模型最终是否引用。参见 [原生记忆隔离实验](../../experiments/native-memory.md)。
- [ ] 固定验证四种输入。确认后新会话能调用工具读到事实。仅在旧会话提过的内容在新会话查询时无结果。事实修订后旧版不再用于改写。另一用户即使知道事实 ID 也读不到内容。 [AgentScope 2.0.3 Memory](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/memory.md)

**当前实现**　已接通补证确认 → 显式保存 → 后续岗位匹配 → 查看事实来源。事实存入本地 SQLite，保留来源和版本，检索按工作台所有者和岗位要求过滤。只有实际调用 `find_confirmed_facts` 并能核对引文时，模型输出才能引用事实。已生成结果保留历史记录，旧版不再用于生成新建议。当前使用轻量关键词检索，通用聊天不自动写入。原生记忆已用本地脚本模型完成 8 项隔离场景，默认正式匹配未开启这些工具。

**只读开发配置**　后续已为可选的 `memory-lab` 配置加入 `memory_search` 和受限的 `memory_get`。普通启动默认不开放，正式证据来源不变。虚构文件通过离线测试与 DeepSeek 真模型的搜索、按行读取和回答验证。记忆写入、自动提取与注入继续关闭。 [实验记录](../../experiments/native-memory.md)

## 8. 阶段七　上下文压缩与关键事实恢复

**文件范围**　先在 `backend/src/test/java/com/resumeagent/agent/` 下通过 `ResumeCompactionTest`、`ResumeCompactionLab` 和 `ResumeCompactionLiveIT` 做隔离对照，记录至 [压缩实验](../../experiments/compaction.md)。生产 `CompactionConfiguration` 留待业务接入决策。

- [ ] 固定输入做单变量对照。用同一模型、同一段多轮对话、同一简历与 JD，只降低 `CompactionConfig.triggerMessages`。实验可从 1000/6 条消息两组起步，`keepMessages(2)`，固定足够高的 token 阈值，设置 `flushBeforeCompact(false)`，使用不同会话和干净存储。首轮使用脚本摘要模型验证机制，再用真实模型复测。实际业务参数根据所选模型上下文窗口和实验结果设置。
- [x] 记录摘要调用次数、摘要前后消息块、保留尾部、离线估算输入 token、关键事实命中与耗时。脚本用例故意让摘要漏掉一个早期事实，然后从证据工具取回并显示来源。只有观察到摘要调用与后续模型输入发生对应变化，才判定压缩已触发。
- [ ] 保持审批、岗位快照和已确认事实从业务存储重新读取。断言压缩前后待审批 ID、选中的修改和阶段不变。较长工具结果优先用证据 ID 分批读取，保留需要的可追溯资源。观察上下文超限和摘要失败的恢复行为，真实行为通过对应模型验证。 [AgentScope 2.0.3 压缩配置](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/memory.md#enable-compaction)

**当前实现**　完成单变量离线对照、压缩后原文取证以及临时 SQLite 状态不变的断言。四项测试还覆盖摘要失败、短会话超限和长会话超限时的真实重试输入。显式 DeepSeek 复测首请求返回 401，需有效凭据才能复测实际生成和用量。未启用生产压缩，长证据分页尚未接入。

**长会话试开**　新增 12 轮铺垫的隔离实验，控制组与实验组只改变触发阈值。离线全程估算输入为 5,796 对 4,138 token（含实验组的 3 次摘要），原文引用和业务状态均一致。真模型入口会汇总两组的实际用量与耗时，本次仍因 DeepSeek HTTP 401 未取得生成结果。正式工厂和工具白名单未改。 [复现命令](../../experiments/compaction.md#4-长会话试开压缩)

**真模型补测**　借助工作台已保存的 DeepSeek 官方配置跑通一轮对照。两组引用均正确，但压缩组全程总 token 为 15,963，未压缩组为 9,233。保持默认关闭，尚未复测真实提供方的超限或摘要失败。 [真模型补测](../../experiments/compaction.md#使用工作台已保存配置的补测)

## 9. 部署后阶段　沙箱、权限和独立渲染

**文件范围**　`infra/render/Dockerfile`、`infra/render/entrypoint.sh`、`compose.yaml`，`backend/src/main/java/com/resumeagent/render/RenderJobService.java`，`docs/experiments/sandbox.md`。

- [ ] 在可信开发主机单独做 `DockerFilesystemSpec` 实验，使用 `IsolationScope.SESSION` 与两组虚构会话。通过框架 workspace I/O 向会话 A 写入样例，再验证 A 的读取、B 的隔离、失败和资源清理。按 AgentScope 2.0.3 的 API 与真实 Docker 输出核对路径，给出与本地 filesystem 的对照记录。 [AgentScope 2.0.3 Docker filesystem](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/filesystem.md)
- [ ] 需要页面级预览时，用 Compose 的 `render` profile 增加固定命令的 LibreOffice worker。应用把已提交版本复制到独立任务输入卷并原子发布任务清单。worker 只读输入卷，写独立输出卷，应用校验 PDF 和任务 ID 后发布结果。worker 使用无网络、非 root、只读根文件系统、临时可写目录和超时、内存限制。应用容器与 worker 都无 Docker socket，worker 无权读数据库、会话目录或模型密钥。
- [ ] 手动启动 `docker compose --profile render up --build -d --wait` 复测成功、无效 DOCX、超时、重复任务和未授权路径。保存输入与输出摘要、worker 退出状态和临时路径清理结果。渲染失败仍可查看结构化预览和下载 DOCX。
- [ ] 增加越权实验。模型可以提出渲染或改写建议，后端只接受具备正确业务状态的操作。沙箱验证受限文件与执行环境，审批验证允许对哪个版本应用哪些变更。两组实验分别采集证据。 [Docker 容器运行与隔离](https://docs.docker.com/engine/containers/run/)

## 10. 阶段八　计划模式、子 Agent 和对照评测

在单 Agent 基线上建立实验 profile。使用第 13 课的 Plan Mode 保存分析计划，只对主体流程需要的长任务展示计划，同时保持业务审批在应用服务。用第 14 课的子 Agent 实验比较「单 Agent 完成 JD 提取和证据收集」与「两个只读子 Agent 各自处理一部分，主 Agent 校验汇总」。子任务输入携带明确的证据范围，只返回结构化结果和事件。

- [x] 在 `backend/src/test/java/com/resumeagent/agent/AgentWorkflowComparisonTest.java` 与 `docs/experiments/agent-workflow.md` 完成 6 类虚构样例的离线对照。覆盖完整证据、缺失证据、错误归因、工具失败、审批等待和跨用户隔离，逐例记录最终结果、无证据陈述、工具次数、总耗时和消息 token 估算。另验证计划批准和拒绝的路径。
- [ ] 使用真实模型复测实际用量、引用质量和耗时。终端 `AgentWorkflowLiveIT` 仍返回 HTTP 401，工作台已保存的 DeepSeek 配置已完成完整证据场景的两轮对照，单 Agent 通过 2/2，双 Agent 通过 1/2 且用量更高。其他场景仍待真模型验证，双 Agent 不接入默认流程。
- [ ] 首版稳定后可使用同一 `ResumeVersion` 打开多个 `Case`，每个岗位保留快照和独立修改历史。岗位对比按相同要求分类计算覆盖，面试题引用当前可见事实。 [AgentScope 2.0.3 Plan Mode](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/plan-mode.md) · [AgentScope 2.0.3 Subagent](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.3/docs/v2/en/docs/harness/subagent.md)

**当前实现**　隔离实验中 Plan Mode 的计划与任务状态可查看，未批准时不取证。两条路径的离线结果均符合预期 6/6，双 Agent 在取证样例增加了 4 次子模型调用，未见正确性收益。正式工厂未改，多岗位复用仍待办。 [实验记录](../../experiments/agent-workflow.md)

**正式匹配的任务清单**　按后续决定只为解析出至少 8 条岗位要求的匹配加入 `todo_write`，通过 `RESUME_AGENT_MATCH_TASK_LIST_ENABLED` 控制，默认开启。工具可选且不改变取证、引用校验或业务审批。2026-12-08 使用工作台已保存的 DeepSeek 配置和虚构材料验证，模型成功调用两次 `todo_write`，最终报告保留 8 条结论和正确的原文引用。Plan Mode、子 Agent、上下文压缩、原生记忆和通用工作区工具未开启。

**工厂配置清理**　新增 `agent-debug` 调试配置，将 Trace 与工具授权分开，常规启动仍不输出详细 Trace。移除 AgentScope 2.0.3 的无效项 `disableSessionPersistence()`、与默认值相同的 `enablePendingToolRecovery(false)`，以及在子 Agent 总开关已关闭时重复的 `disableDynamicSubagents()`。运行态仍使用内存状态存储，业务报告仍由工作台保存。

## 11. 末期部署与独立岗位链接适配

- [ ] 在 `backend/src/main/java/com/resumeagent/job/JobSourceResolver.java` 增加按来源注册的解析适配器，先用公开测试页核对正文抽取、超时、跳转与来源快照。只访问已配置的可信 HTTPS 来源，每次重定向重新校验。BOSS 入口根据具体页面可访问性和公开接入条件验证，遇到登录、验证码、正文缺失或超时时显示粘贴入口，保留来源链接。仅用来源确认的正文生成 `JobSnapshot`。
- [ ] 分别构建前端静态服务镜像和 Spring Boot 运行镜像，通过同一台主机上的 Compose 部署。前端服务代理 `/api`，对 SSE 禁用代理缓冲。SQLite 与业务文件留在后端持久卷，验证重建后数据可恢复，再运行沙箱实验。
- [ ] 在 `README.md` 验证从干净机器启动、通过页面配置外部模型、运行匹配、备份恢复和启动可选渲染。单机备份在应用停止后完整复制持久卷，恢复到测试卷后再校验原件、版本与会话。备份模型配置时同时保留 SQLite 和本机密钥文件，样例使用虚构数据。
- [ ] `docker compose up --build -d --wait` 后完成浏览器端到端流程，再重启服务，确认报告和版本恢复。记录解析错误、模型超时、文件写入失败和 SSE 断开时的页面行为。当前文档阶段只核对了工具与依赖来源，以上是实施后的验收命令。

## 12. 逐阶段评审

### 专业投递建议与补证

1. 使用已完成的匹配报告作为建议的输入。为分析运行增加独立的建议读取和生成接口，保存岗位画像、匹配优势和最多三项优先行动。通过 JD 要求 ID、证据块 ID 和原句校验来源。验证生成失败时仍能读取原报告。
2. Vue 在新匹配完成后生成建议，在已有报告上提供生成入口。优先展示可直接改写、待补证、明确差距三类行动，逐条匹配作为可展开的明细，改写稿支持复制。
3. 用户确认一条补充事实后，仅将它和关联证据交给模型重新判断。以建议版本防止并发覆盖，保留原判断以便对照。验证旧报告、不同 JD、重复提交、失败重试及刷新恢复。

阶段三的匹配流程已由用户验证。迁移到 DeepSeek OCR 后，用虚构 PDF 和 DOCX 复测真实服务的解析质量、证据跳转与失败重试。脱敏的真实材料用于首版产品验收。

首版产品验收完成后，先交付确认写回和 Word 下载，再按第 6～9 课的顺序做记忆和压缩对照。随后验证计划和协作，最后完成单机部署与沙箱实验。每阶段记录输入、开关、预期、实际轨迹与故障现象。对真实模型、BOSS 活链接、格式保真和沙箱只记录实测覆盖的样例与环境。
