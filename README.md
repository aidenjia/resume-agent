# Resume Agent · 简历与岗位匹配工作台

上传一份简历，粘贴一份岗位描述（JD），就能逐条查看哪些要求有经历支撑、哪些还需要补充，以及简历可以怎么改。匹配结论会关联简历引文和岗位原句，方便回到原文核对。用户审阅后可以复制改写，或基于 DOCX 原件生成 Word 副本。

工作台由 Vue 3、Spring Boot WebFlux、AgentScope Java Harness 和 SQLite 构成。应用及数据在本机运行和保存，简历解析调用 DeepSeek OCR，匹配、建议和聊天调用用户配置的外部模型。

## 项目流程

### 从上传简历到审阅改写

```mermaid
flowchart TD
    A["打开对话工作台"] --> B["上传 PDF 或 DOCX"]
    A --> C["粘贴岗位描述 JD"]
    B --> D["DeepSeek OCR 解析，保存原件和识别证据"]
    C --> E["点击分析岗位，保存或复用 JD 快照"]
    D --> F["按简历版本和 JD 快照执行匹配"]
    E --> F
    F --> G["保存基础匹配报告，可回看引用原文"]
    G --> H["基于匹配报告生成投递建议"]
    H -->|失败| I["保留基础报告，仅重试建议"]
    I --> H
    H -->|成功| J["核对依据，补充待确认经历，审阅改写"]
    J --> K["复制已采纳的改写"]
    J --> L["DOCX 有可定位原句时，按选中改写生成 Word 副本"]
```

1. **准备材料。** 在「岗位分析」上传不超过 10 MiB 的 PDF 或 DOCX，并粘贴 JD 正文。岗位链接可选，只记录来源，不抓取正文。OCR 成功后，后端把识别文本组织成带证据 ID 的文本块，并保存原件和新版本。若解析失败，可用同一文件重试，不会覆盖已保存的材料和报告。
2. **生成匹配与建议。** 点击「分析岗位」后，系统使用当前简历版本与 JD 快照生成逐条匹配，再用已校验的匹配结果生成投递判断、优先修改项、岗位画像和匹配优势。建议生成失败时，基础匹配仍可查看，无需重新上传或重新匹配。
3. **核对结论与审阅改写。** 点击简历依据可定位 OCR 文本中的对应引文，点击岗位依据可高亮 JD 原句。遇到待确认事项，选择「在对话中回答」，填写真实经历，预览并确认后只更新相关判断和建议稿。改写可以采纳、编辑后采纳或跳过，审阅记录随当前材料版本保存。
4. **导出结果。** 「复制改写」会复制保存后的最终稿。上传 DOCX 时，可在「Word 副本」中选择带简历原句的已采纳改写，生成包含改前与改后对照的可下载副本，不覆盖原件。若原句无法唯一定位、格式复杂，或改写只以长期事实为依据，请复制文本后手动修改。

### 匹配 Agent 如何产出可核对的结论

```mermaid
flowchart TD
    JD["JD 快照：提取岗位要求并分配要求 ID"] --> A["本次匹配的 HarnessAgent"]
    CV["OCR 文本：按证据 ID 提供基础脱敏后的文本"] --> A
    FACT["可用的长期事实：按岗位要求检索并脱敏"] --> A
    A --> B["加载匹配 Skill 和证据规则，调用证据工具"]
    B --> C["外部模型按要求输出结构化匹配结论及引文"]
    C --> D["后端按要求 ID、证据 ID 和原文校验"]
    D -->|引用可核对| E["保留结论和证据定位"]
    D -->|单项引用无法核对| F["该项标为待确认，其余有效项保留"]
    E --> G["保存基础匹配报告"]
    F --> G
    B -.-> S["工具事件写入 SQLite，由 SSE 推送到前端"]
```

- **取证。** Agent 先加载内置的 [岗位匹配 Skill](backend/src/main/resources/skills/job-fit-analysis/SKILL.md)，再通过 `list_job_requirements` 和 `read_resume_blocks` 读取本次岗位要求和简历证据。有可用长期事实时，`find_confirmed_facts` 按岗位要求提供补充依据。后端检查必需的工具是否成功返回，再接受模型输出。
- **校验。** 后端验证模型输出的结构和引用是否属于本次材料，并把引文对齐到原文，兼容 OCR 换行、空格和全半角差异。单项引用无法核对时降级为待确认（`UNKNOWN`），不把无法定位的文本展示为有效证据。若整份输出格式错误或未完成必要取证，本次匹配失败，已保存材料仍可用于重试。
- **进度。** 后端保存工具事件，前端通过 SSE（服务器发送事件）接收，可在「查看分析进度」里查看。JD 提取出至少 8 条要求时，默认允许模型调用 `todo_write` 记录任务进度。任务清单不改材料、不代替证据校验，也不需要用户审批。设置 `RESUME_AGENT_MATCH_TASK_LIST_ENABLED=false` 可关闭。

### 对话与长期事实

模型设置完成后，可以在同一个工作台继续多轮求职提问。每个对话的消息和材料独立保存，刷新后可从侧栏继续。发送给聊天模型的上下文包括当前 JD、简历摘录和最近八轮对话，发送前做基础脱敏。

当前对话里确认过的经历，只有点击「保存为长期事实」，才会进入本机事实库供后续岗位分析复用。普通聊天和仅在本次报告中确认的内容不会被跨对话检索。匹配报告里的「长期事实」可查看事实和来源对话。侧栏可修订或撤回事实，变更会影响下次分析，历史报告保留生成时的记录。

## 本地运行

需要 JDK 21 和 Node.js 22.18.0 或以上版本。在项目根目录打开两个 PowerShell 终端，分别启动后端与前端。

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

```powershell
cd frontend
npm.cmd ci
npm.cmd run dev
```

打开 `http://127.0.0.1:5173`，在「模型设置」测试并保存模型配置，再上传简历、粘贴岗位描述并点击「分析岗位」。

前后端默认绑定本机地址。Vite 将 `/api` 代理至 `http://127.0.0.1:8080`。如果后端端口被占用，在启动后端前设置 `SERVER_PORT`，并在启动前端前将 `RESUME_API_TARGET` 指向新地址。

如果 Maven Wrapper 下载 Maven 超时，在启动后端的 PowerShell 窗口设置 `$env:MVNW_REPOURL = 'https://maven.aliyun.com/repository/central'` 后重试。项目依赖仍按 Maven 的仓库配置解析。

### 模型与 OCR 配置

| 用途 | 配置方式 | 发送的数据 |
| --- | --- | --- |
| 岗位匹配、投递建议和聊天 | 在「模型设置」填写 OpenAI 兼容接口的 Base URL、模型名称和 API 密钥。Base URL 填服务商的 API 根地址，不含 `/chat/completions`。 | 按功能发送 JD、简历文本或引文、关联的已确认事实或聊天上下文。发送前做基础脱敏。 |
| 简历解析 | 使用官方 `https://api.deepseek.com` 时，OCR 可复用页面保存的密钥。使用其他模型服务商或需要独立密钥时，在启动后端前设置 `RESUME_AGENT_DEEPSEEK_OCR_API_KEY`，该变量优先。 | 上传完整的 PDF 或 DOCX 原件。发送给匹配模型前的文本脱敏不适用于 OCR 原件。 |

「测试连接」使用当前表单发送一条固定短消息，不会保存设置。点击「保存设置」后，新请求才使用该配置。缺少模型配置时，仍可查看已保存的材料和报告。[DeepSeek 模型与 API 地址示例](https://api-docs.deepseek.com/quick_start/pricing/) · [DeepSeek OCR 文档](https://api-docs.deepseek.com/zh-cn/guides/ocr/)

### 本地数据与文件预览

- 从 `backend/` 启动时，数据根目录默认为 `backend/.resume-agent/data`。SQLite 数据库位于 `app/workbench.db`，原件位于 `artifacts/`，导出的 Word 副本位于 `word-versions/`。可通过 `RESUME_AGENT_DATA_DIRECTORY` 更换目录，每个目录只供一个后端实例使用。
- API 密钥以密文保存在 SQLite，解密需要同一数据根目录里的 `app/model-settings.key`。迁移或备份时可保留整个数据目录。
- 「材料预览」中的 PDF 版式使用上传原件。DOCX 在 Windows 默认使用本机 Microsoft Word 生成 PDF 预览，也可将 `RESUME_AGENT_SOFFICE` 指向 LibreOffice 的 `soffice` 可执行文件。其他平台默认查找 PATH 中的 `soffice`。预览渲染不可用时，仍可查看 OCR 文本、下载原件。

## 开发入口

| 环节 | 后端入口 | 前端入口 |
| --- | --- | --- |
| 会话和工作台 | [casework](backend/src/main/java/com/resumeagent/casework/) 管理对话与 SQLite 持久化，[web](backend/src/main/java/com/resumeagent/web/) 处理本机 API 边界和 CSRF。 | [IntakePanel.vue](frontend/src/components/IntakePanel.vue) 负责对话与材料录入。 |
| 材料解析和定位 | [resume](backend/src/main/java/com/resumeagent/resume/) 管理简历版本及预览，[DeepSeekOcrClient.java](backend/src/main/java/com/resumeagent/agent/DeepSeekOcrClient.java) 请求 OCR，[job](backend/src/main/java/com/resumeagent/job/) 保存 JD 快照。 | [MaterialPreview.vue](frontend/src/components/MaterialPreview.vue) 展示材料和引用位置。 |
| 匹配与校验 | [EvidenceMatchEngine.java](backend/src/main/java/com/resumeagent/agent/EvidenceMatchEngine.java) 执行匹配，[ResumeAgentFactory.java](backend/src/main/java/com/resumeagent/agent/ResumeAgentFactory.java) 组装 Agent，[match](backend/src/main/java/com/resumeagent/match/) 管理校验、运行状态、报告和 SSE。 | [MatchReportPanel.vue](frontend/src/features/job-analysis/MatchReportPanel.vue) 展示匹配报告和工具事件。 |
| 建议、审阅和导出 | [AdviceService.java](backend/src/main/java/com/resumeagent/match/AdviceService.java) 生成建议和处理事实确认，[WordVersionService.java](backend/src/main/java/com/resumeagent/match/WordVersionService.java) 生成 Word 副本。 | [job-analysis](frontend/src/features/job-analysis/) 包含投递建议、改写审阅和导出组件。 |

### Agent 调试日志

默认不输出 Harness 详细 Trace，工具事件仍会保存在「查看分析进度」中。排查 Skill 或证据工具是否被调用时，在 `backend/` 下运行以下命令，也可设置 `RESUME_AGENT_MATCH_TRACE_ENABLED=true` 开启，设为 `false` 可覆盖调试配置。Trace 可能包含模型文本片段，建议用虚构或脱敏材料排查。开启 Trace 不会改变工具权限，也不会保存额外的会话记录。

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=agent-debug'
```

### 开发配置中的只读记忆

默认匹配使用应用自管的已确认事实库，不启用 Harness 原生记忆工具。可从 `backend/` 使用以下命令或设置 `RESUME_AGENT_MATCH_READ_ONLY_MEMORY_ENABLED=true`，试用原生只读工具 `memory_search` 与 `memory_get`。

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=memory-lab'
```

该配置从数据目录下独立的 `memory-lab-workspace` 读取实验笔记。没有预置笔记，也不会导入 SQLite 的已确认事实。记忆写入、自动提取与归并及工作区内容自动注入仍关闭。实验笔记不能作为匹配证据，与外部模型联调时请使用可发送的脱敏或虚构笔记。

不需要 API Key 的只读搜索测试可以在 `backend/` 运行。

```powershell
.\mvnw.cmd --batch-mode '-Dtest=ResumeReadOnlyMemoryTest' test
```

项目固定使用 AgentScope Java 2.0.3。Plan Mode、子 Agent 和上下文压缩不在默认匹配流程中。相关隔离实验见 [Agent 工作流](docs/experiments/agent-workflow.md)、[上下文压缩](docs/experiments/compaction.md)和[原生记忆](docs/experiments/native-memory.md)。

## 质量检查

```powershell
cd backend
.\mvnw.cmd verify
```

```powershell
cd frontend
npm.cmd run check
```

根目录 `.editorconfig` 统一编码、换行与缩进。后端使用 Spotless 和 Google Java Format（AOSP 风格），可执行 `.\mvnw.cmd spotless:apply` 修正格式。前端使用 ESLint 和 Prettier，可执行 `npm.cmd run format` 格式化。`npm.cmd run check` 同时检查格式、Lint、测试与生产构建。

Docker Compose 属于后续部署阶段，当前仓库的启动方式见上文。[实施计划](docs/superpowers/plans/2026-11-24-resume-agent-implementation.md)
