# Tian Agent Harness 工作台

本项目基于 Spring AI、RAG、长期会话记忆和受控工具调用。用户可按主题创建独立知识库空间，导入文档、查看引用并运行多步任务。每次检索选择一个完整空间，未选空间时直接对话。原医疗资料保留在内置的 `medical` 空间。

## 核心能力

- 通用问答与 SSE 多轮对话
- 按空间独立上传、索引和检索，支持创建通用空间和医疗空间
- 医疗空间启用确定性急症检查、文档准入和专业复核提示
- 按标题、章节和表格结构解析文档
- Milvus Dense、关键词覆盖率和 MMR 的分阶段检索与消融评测
- Redis RAG 语义缓存按空间与版本隔离，并通过意图、关键约束、词面和向量阈值控制复用
- 带来源编号的证据回答，以及无相关、证据不足、来源冲突的分级处置
- 发布机构、版本、日期、适用人群、有效状态和审核状态管理
- 关键词规则、上下文改写与 LLM 组成的分层意图路由
- ReAct 与 Planner–Executor–Reviewer 动态编排任务 DAG，并行执行无依赖步骤
- Agent 可调用选定空间的知识工具，以及受控网页搜索和原文核验。医疗空间可用医学文献与临床试验工具
- MySQL 会话历史和账号画像、Milvus 跨会话语义记忆
- 异步任务、Tool Gateway 并发/超时约束和工具审计

## 模块

后端包含六个以 `tian-agent-harness-` 开头的 Maven 模块。业务源码统一使用 `com.tianaiagent` 根包，各模块按职责组织。

| 模块 | 职责 |
| --- | --- |
| `api` | HTTP/MCP 对外契约，例如请求体、医疗报告和 MCP 响应封装 |
| `app` | Spring Boot 启动、Bean 装配、运行配置与可执行 JAR |
| `domain` | 按智能体、医疗、会话、知识库和任务组织出站端口、模型、业务规则与用例 |
| `infrastructure` | 领域端口的实现，包括 Redis、MySQL、SQLite、Milvus、OSS、文档解析和模型调用 |
| `trigger` | HTTP、SSE 和 MCP 入站适配 |
| `types` | 跨模块使用的配置、常量和数据类型 |

```text
domain/
├── agent/          ReAct、工具治理和工作流
├── conversation/   会话归属、摘要与语义记忆
├── knowledge/      文档解析、发布、检索与证据评估
├── medical/        医疗安全规则与医疗对话
└── task/           异步任务调度和状态
```

各业务域使用同一套子包约定。

```text
<业务域>/
├── adapter/         领域端口，按实际需要分为 port、repository
├── model/           领域模型，按实际需要分为 entity、valobj、aggregate
└── service/         业务规则和用例编排
```

`app` 依赖 `trigger` 和 `infrastructure`。入口调用领域服务，基础设施实现领域端口。HTTP 和 MCP 共用同一套知识库服务，`doc-mcp.enabled` 控制文档组件和 MCP 入口的装配。

`domain` 直接依赖 `cn.bugstack.wrench:xfg-wrench-starter-design-framework:3.0.0`，责任链与决策树按业务归属放在对应领域的 `service` 包中；跨领域的基础类型按需放入现有 `types` 模块。意图识别采用 `LinkArmory` 责任链，依次执行安全检查、工具清单匹配、关键词判断和模型分类，命中即短路；请求上下文按次创建。同步与 SSE 任务分发共用 `AbstractStrategyRouter` 决策树及 ReAct、Workflow 叶子节点，浏览器工作区仍保持当前连接内执行。普通聊天与流式聊天共用上下文构建方法，附件读取与搜索共用归属和解析状态检查。

编码约束见 [AGENTS.md](AGENTS.md)，采用用户指定的 xfg-ddd-skills 领域设计规范。意图识别实现位于 `domain/medical/service/routing`：`filter` 放独立责任链节点，`factory` 负责组装；任务分发实现位于 `domain/agent/service/dispatch`：`node` 放决策树节点，`factory` 管理入口。调用方依赖 `service` 下的业务接口，命令和结果分别放入 `model/entity`、`model/valobj`。模型分类与查询改写通过领域 Port 连接 `infrastructure/adapter/port/medical`，适配器调用 `gateway/medical`，分类与查询改写共用模型适配器和网关，直接复用领域分类结果。该规范用于代码设计，环境与部署沿用当前项目配置。

上游 3.0.0 的 JAR 内嵌 Spring Boot 2.x 等第三方类，单靠 Maven exclusions 无法剔除。`domain/pom.xml` 将上游依赖声明为 `provided`、`optional`，构建时仅将 `cn/bugstack/wrench/design/framework/**` 及来源、许可证文件提取到领域模块的构建产物，领域测试也排除原始大包。应用运行时通过领域模块复用框架类，保留本项目的 Boot 3.5 依赖。正常使用根目录的 Maven reactor 构建即可，无需新增模块、手工安装或修改本地缓存。

## 启动

使用 Java 21 和 Maven。启动前配置 `agent.access` 下的访问令牌。聊天模型可在启动后由用户在工作台配置，也可以通过 YAML 提供平台默认值。配置项可写入运行目录下的 `config/application.yml`，或在本地修改 `tian-agent-harness-app/src/main/resources/application.yml` 后重新打包。

```powershell
mvn -pl tian-agent-harness-app -am clean package -DskipTests
java '-XX:ErrorFile=logs/hs_err_pid%p.log' '-XX:ReplayDataFile=logs/replay_pid%p.log' -jar tian-agent-harness-app/target/tian-agent-harness-backend.jar
```

主服务地址为 `http://localhost:8123/api`，接口文档为 `http://localhost:8123/api/swagger-ui.html`。

从后端根目录启动时，Spring Boot 将 UTF-8 运行日志写入 `logs/tian-agent-harness.log`，并按大小滚动。Maven 的 app 模块测试写入 `logs/tian-agent-harness-test.log`，测试 JVM 的崩溃报告和编译重放文件也写入根目录的 `logs`。使用 IDEA 运行时，将工作目录设为后端根目录，并把上面两个 `-XX` 选项填入 VM options 以收集 JVM 诊断文件。

网页搜索工具 `searchWeb` 使用 SearchAPI。在后端根目录的 `.env` 中填写 `SEARCH_API_KEY` 后重启，也可以通过系统环境变量 `SEARCH_API_KEY` 或 Spring 配置项 `search-api.api-key` 提供密钥。知识库检索使用独立的文档和索引配置。

业务请求需要携带 `Authorization: Bearer <token>`，包括流式请求。健康检查允许匿名访问。令牌至少为 24 个可打印 ASCII 字符，各身份使用不同令牌。

- `agent.access.admin-token` 用于文档上传、列表、删除和工具审计。升级前未按用户区分的历史会话仍可通过管理员令牌访问。
- 在 `agent.access.users` 中配置普通用户，每项包含 `id` 和 `token`。用户 ID 允许 1 至 32 位小写字母、数字和下划线，`admin` 为保留 ID。用户只能访问自己的会话和异步任务。
- `agent.access.mcp-token` 供 OpenClaw 等 MCP 客户端使用，只能调用已发布知识的只读工具。

`doc-mcp.enabled` 默认 `true`。设为 `false` 后重启，上传、检索、知识库问答和文档删除返回 `503`，管理员仍可查看文件列表，已认证用户仍可进行普通医疗对话。启用长期记忆时，删除会话需要语义存储可用，删除失败可在服务恢复后重试。

知识库默认使用 SQLite 文件 `data/knowledge.sqlite`。已有知识库文件可通过[一次性迁移说明](docs/sqlite/README.md)导入。如果需要继续使用归档中的旧 Admin 会话和文件，从后端根目录设置 `$env:TIAN_DATA_DIR = 'tmp/legacy-layout/tian-agent-harness-admin/tmp'` 后再启动。文档工具和配置见 [文档 MCP](docs/guides/document-mcp.md)。

## 本地后端与 Docker 依赖

Spring Boot 在 Windows 本机运行。[Compose](docs/docker/compose.yml) 管理 MySQL、ClickHouse、Redis、Milvus、etcd 和 MinIO。数据库使用独立数据卷，已发布的端口绑定到本机回环地址。

先启动 Docker Desktop，在后端根目录的 `.env` 中通过 `MYSQL_PASSWORD` 配置 MySQL root 密码，再运行以下命令。可在 `.env` 中覆盖容器端口，参考 [环境变量模板](docs/docker/.env.example)。

```powershell
docker compose --env-file .env -f docs/docker/compose.yml up -d
docker compose --env-file .env -f docs/docker/compose.yml ps
```

按 [MySQL 部署配置](docs/mysql/README.md) 准备数据库后，在 IDEA 中选择 `local` 活动配置，或在后端根目录启动 JAR。

IDEA 使用启动类 `com.tianaiagent.TianAgentApp` 的原有运行配置，Active profiles 设为 `local`，工作目录为后端根目录，Before launch 使用 Maven `-pl tian-agent-harness-app -am compile`。该步骤会编译依赖模块并提取 Wrench 框架类。

```powershell
java '-XX:ErrorFile=logs/hs_err_pid%p.log' '-XX:ReplayDataFile=logs/replay_pid%p.log' -jar tian-agent-harness-app/target/tian-agent-harness-backend.jar --spring.profiles.active=local
```

默认配置使用 `127.0.0.1:13306` 的 MySQL 持久化会话，并连接 `127.0.0.1:16379` 的 Redis。`local` 额外启用长期记忆，默认写入 SQLite。MySQL 和 Redis 宿主机端口分别由 `MYSQL_PORT`、`REDIS_PORT` 统一设置。修改 Milvus 端口后，请同步更新 [本地配置](tian-agent-harness-app/src/main/resources/application-local.yml)。

后端健康检查位于 `http://localhost:8123/api/health`。Milvus WebUI 位于 `http://localhost:9091/webui/`，MinIO Console 位于 `http://localhost:9001`。旧版 Compose 的 `admin` 或 `mysql` 容器如仍在运行，可单独停止并保留原数据卷。

### Agent Trace 与审计

新运行默认写入 ClickHouse 的 `tian_traces.agent_trace_spans`。默认 HTTP 地址为 `http://127.0.0.1:18123/`，用户为 `default`。可通过 `CLICKHOUSE_URL` 或 `CLICKHOUSE_HTTP_PORT` 覆盖地址，通过 `CLICKHOUSE_DB` 和 `CLICKHOUSE_USER` 覆盖数据库及用户。密码由本地 `.env` 中的 `CLICKHOUSE_PASSWORD` 配置。执行 `docker compose --env-file .env -f docs/docker/compose.yml up -d clickhouse` 应用容器配置，再启动或重启 Java。

同一个 `trace_id` 关联入口请求、子 Agent、工作流、模型调用和工具事件。事件记录状态、耗时、Token 及工具参数摘要。ClickHouse 暂时不可用时，新运行先保存到数据目录下的 `agent-trace-pending`，服务恢复后自动补写。已有 MySQL 或文件审计仍可查询。设置 `CLICKHOUSE_TRACE_ENABLED=false` 可启用原审计存储。

桌面工作区的命令授权与执行结果写入 Trace，缺少回执的命令会等待核对，恢复时不会自动重复执行。桌面端在「运行日志」里打开「查看 Trace 调用链」，可按角色查看调用和 Token。也可使用按账号授权的 `GET /api/agent-runs/trace/{traceId}` 查询调用链，或通过 ClickHouse 查询明细：

```sql
SELECT run_id, parent_run_id, kind, name, status, elapsed_ms, input_tokens, output_tokens
FROM tian_traces.agent_trace_spans FINAL
WHERE trace_id = '<trace_id>'
ORDER BY started_ms, run_id, sequence;
```

桌面端在会话选中工作区后，由 Agent 根据请求判断是否访问工作区，并规划所需角色和顺序。用户可以直接指定调用或跳过哪些角色，例如「只调用测试 Agent」或「修改并测试，跳过复核」。勘查和复核角色只读，修改角色可以创建或编辑文件。每条测试命令自动创建新的 Windows AppContainer 受限进程，无需手动启动沙箱，也无需 Docker。命令使用 Windows cmd 语法，与文件工具共享授权的本地工作区，文件写入会保留供后续命令使用；进程环境和临时目录每次独立。Java 通过同一 Trace 记录路由、模型和工具调用，桌面诊断记录本地执行结果和耗时。

## Agent 工作台接口

| 接口 | 用途 |
|---|---|
| `POST /api/ai/chat`、`/api/ai/chat/stream` | 同步或 SSE 对话。选择空间后注入检索资料 |
| `POST /api/ai/chat/rag` | 知识库问答，返回引用片段 |
| `POST /api/ai/chat/tools` | 受控工具问答 |
| `POST /api/ai/agent/stream` | ReAct 多步执行与 SSE 调用路径 |
| `POST /api/ai/dispatch` | 按意图选择 ReAct 或异步工作流 |
| `POST /api/ai/workflows` | 创建带可选复核的工作流 |

对话请求使用 `message`、`chatId` 和可选的 `spaceId`。选定医疗空间时启用医疗分诊与证据规则。省略 `spaceId` 时不提供任何空间资料或知识库工具。

工作台读取、删除会话时在 `/api/ai/sessions` 及其子路径传入 `workspace=true`，并使用同一个 `spaceId` 和会话类型。无空间通用对话使用独立历史。以下医疗接口继续使用原有历史范围。

### 医疗兼容接口

| 接口 | 用途 |
|---|---|
| `POST /api/ai/medical/chat` | 医疗信息同步对话 |
| `POST /api/ai/medical/chat/stream` | 医疗信息 SSE 对话，敏感内容不进入 URL |
| `POST /api/ai/medical/evidence-report` | 结构化医疗证据报告 |
| `POST /api/ai/medical/rag-chat` | 选定空间后进行带来源的问答，省略空间时直接对话 |
| `POST /api/ai/medical/tool-chat` | 带受控工具的医疗对话 |
| `POST /api/ai/medical-agent/chat` | 多步医疗 Agent SSE，敏感内容不进入 URL |
| `POST /api/ai/medical/dispatch` | 意图路由后自动选择直接 ReAct 或异步 Workflow |

请求示例：

```json
{
  "message": "请解释高血压指南通常关注哪些风险因素，并说明这不是个体诊断。",
  "chatId": "medical_demo_001"
}
```

对话和工作流请求可选填 `spaceId`。省略时不会检索任何空间，也不会提供知识库工具。会话列表、历史消息和删除接口接受同一个 `spaceId`，相同的 `chatId` 在不同空间使用各自的历史。

## 配置中心

工作台的「配置中心」按账号保存 MinerU Token 和 SearchAPI Key。上传文档时，自动模式优先使用当前上传账号的 MinerU Token，缺少 Token 或 MinerU 失败时由 Tika 解析。网页搜索工具使用当前问答账号的 SearchAPI Key。配置读取接口只返回状态。

本机开发可在后端根目录的 `.env` 设置 `PERSONAL_SETTINGS_ADMIN_ENV_FALLBACK=true`。管理员未配置个人凭据时，可使用 `MINERU_TOKEN` 和 `SEARCH_API_KEY`。普通账号使用自己的配置。

桌面 Agent 完成文件修改后，默认用简短文字说明行为变化、验证结论和必要错误。长序列、批量日志及超长单行输出只展示首尾摘要，失败命令优先展示关键诊断；不会把完整源码或测试日志直接拼进完成回复。工具回执保留在默认折叠的「查看执行详情」中，按需展开（工具输出仍受大小上限限制）。

后端也可部署到公网并向其他 Windows 用户分发桌面 EXE。用户在「配置中心 → 访问配置」填写该服务的 HTTP/HTTPS URL（如 `https://agent.example.com/api`）和后端 `agent.access.admin-token` 即可连接；远程桌面工作区接口仅接受通过管理员令牌认证、带桌面标识且不含浏览器 Origin 的请求。Agent 编排和模型调用在服务端运行，文件读写及 Windows AppContainer 执行发生在各用户电脑已授权的工作区内。

工作区 Agent 的用户请求和完成摘要会写入同一账号、同一会话的 Agent 记忆，后续切换到普通问答仍可回顾任务。桌面端还会发送当前会话最近 12 条文本记录作为本轮上下文，兼容此前只保存在本机的工作区对话；这部分补充历史不会再次写入会话记忆，也不会携带原始工具日志或扩大工作区授权。

## 会话附件（独立于知识库）

普通用户和管理员均可在当前会话上传附件。附件按认证账号、会话 ID 和会话范围隔离，切换到新会话后不会加载旧附件。返回原会话可继续分析。原文件、解析文本和元数据单独保存在 `${TIAN_DATA_DIR:-tmp}/session-attachments`，不进入知识库上传目录、知识库索引、Wiki 或共享解析缓存。会话附件优先复用 MinerU 上传解析（开启 OCR），使用当前认证账号的 MinerU 凭据；MinerU 不可用、解析失败或未返回有效正文时自动回退本地 Tika。仅复用解析客户端，不触发知识库建库、缓存或索引；即使 `doc-mcp.enabled=false`，仍可通过 Tika 解析带文字的附件。

| 接口 | 用途 |
| --- | --- |
| `POST /api/ai/sessions/{chatId}/attachments` | 使用 multipart 字段 `file` 上传一个附件，返回 `202` 和附件状态 |
| `GET /api/ai/sessions/{chatId}/attachments` | 查看本会话附件及解析状态 |
| `GET /api/ai/sessions/{chatId}/attachments/{id}` | 下载本会话原文件 |
| `DELETE /api/ai/sessions/{chatId}/attachments/{id}` | 删除附件及解析正文 |

附件接口默认 `workspace=true`，对应通用工作台聊天入口；选择知识库时传相同的 `spaceId`。医疗兼容入口传 `workspace=false`。前端必须复用聊天请求的 `chatId`，新建会话时生成新 ID。接口从 Bearer 令牌确定账号，不能通过请求参数指定其他账号。附件不存在或属于其他会话、其他账号时，下载与删除返回 `404`。

状态为 `PARSING`、`READY` 或 `FAILED`。上传后轮询附件列表，等到 `READY` 再发送聊天请求。使用原来的 `/api/ai/chat`、`/chat/stream`、`/chat/tools`、`/agent/stream` 或 `/dispatch/stream`，按普通方式提交用户要求即可，不需要把附件正文放入 `message`。后端自动提供本会话附件清单与预览，并提供受会话约束的正文分段读取和关键词查找工具；动态工作流和桌面工作区角色同样可以读取附件。预览最多每个文件 2000 字符，全文分析需要分段读取，不能把预览当作全文。超出模型上下文或 Agent 步数预算的文档应按章节分次分析，模型不能保证无限长文档一次处理完毕。

默认每份附件最多 20 MiB，每个会话最多 8 份，可分别通过 `agent.attachments.max-file-bytes` 和 `agent.attachments.max-files-per-session` 调整。支持 PDF、Word、Excel、PowerPoint、TXT、Markdown、CSV、TSV、RTF、HTML 的可提取文字；正文上限为 200 万字符，超过上限会解析失败，不静默截断。图片型 PDF 优先通过 MinerU OCR 提取正文；请在配置中心保存当前账号的 MinerU Token。管理员的环境凭据回退仍由 `PERSONAL_SETTINGS_ADMIN_ENV_FALLBACK` 控制。Tika 回退只提取已有文字，不能替代 OCR。解析失败和队列繁忙会写入附件的 `error`；服务重启时未完成的解析会标记为失败，原文件仍可下载。

上传过附件的会话不写入跨会话语义记忆或账号画像，摘要只保留在原会话。删除最后一份附件后仍保留会话隐私标记，防止已有分析结果被后续问答导出到共享记忆。删除会话时同步清理该会话附件。当前附件存储面向单实例后端；多实例部署需要改为共享存储并增加分布式并发控制。

Web 工作台的 Agent 问答、普通对话，以及独立桌面端的 Agent 问答均在输入框旁提供「上传附件」。选择文件后会显示上传或解析状态；解析完成后发送对文件的分析要求。可以逐份移除附件，新开会话会立即清空当前附件展示。前端不会把附件清单或正文保存在全局浏览器状态中。

前端异步隔离检查可在安装好两个前端的既有依赖后，从后端根目录运行 `node docs/scripts/check-session-attachment-clients.cjs`。该检查覆盖旧列表延迟返回、上传期间切换会话、新建会话上传，以及解析期间阻止发送，不需要连接模型服务。

## 本地工作区

在 Chrome 或 Edge 通过 HTTPS 或 localhost 打开工作台，进入 Agent 问答，点击输入框旁的「选择工作区」并授权读取项目目录。可以提问「请阅读 README 和构建配置，说明这个项目如何启动」。目录句柄留在浏览器。Agent 按需取得目录条目和 UTF-8 文本片段，片段会发给后端与当前模型供本轮回答使用。

工作区问答使用当前页面的流式连接，只提供只读目录工具。关闭或刷新页面后需要重新选目录。读取会跳过常见的凭据文件、版本库元数据和依赖目录，单个文本文件上限为 1 MiB。

## Skills 与 Prompt 模板

在「Skills / Prompt」可为当前账号新增、编辑、启停和删除配置。Agent 问答会根据当前任务和已启用 Skill 的名称、简介自动匹配，只有匹配后才加载正文。创建 Skill 时，可在简介写明适用任务和触发场景。也可在输入框旁手动勾选最多 5 个 Skill，手动勾选优先。正文仅用于本轮 Agent 问答、工作流或桌面沙箱协作。输入 `/` 可选择 Prompt 模板并将正文插入输入框。

配置接口为 `/api/skills` 和 `/api/prompt-templates`，支持列表、新增、更新和删除。调用 Agent 问答接口时，可在 `/api/ai/dispatch`、`/api/ai/dispatch/stream` 或 `/api/ai/agent/stream` 的请求体中传入 `skillIds`。启用工作台 MySQL 时，配置写入 `agent_preset`，否则保存在数据目录的 `agent-presets` 下。

## 模型提供商与运行审计

登录工作台后，点击右上角「模型设置」，选择提供商或自定义协议，填写 Base URL、模型名称和自己的 API Key。保存后，当前账号的后续请求使用自己的模型列表。移除所有个人模型并保存后，恢复使用平台默认配置。普通用户的身份来自各自的 `agent.access.users` 访问令牌，个人 API Key 由后端加密保存，读取配置时仅返回密钥是否已设置。

### OpenCode 平台默认模型

「模型设置 → 免费模型」预置了 OpenCode 免费模型。每个账号保存一份 OpenCode API Key 后，即可在 Web 的「Agent 问答」中选择这些模型。Key 沿用个人模型的加密存储。

在运行 Spring Boot 的主机上安装 [OpenCode CLI](https://opencode.ai/docs/cli/commands/) v2（已验证 v2.2.3），确保后端能在 PATH 中找到 `opencode`，或在后端 `.env` 中设置 `OPENCODE_EXECUTABLE` 为可执行文件的绝对路径。Windows 上填写 `opencode.exe` 的路径。重启后端后，选中 OpenCode 免费模型的请求会通过 CLI 发出。上游返回 `429` 时，聊天会提示免费额度或限流。

在后端 `.env` 或环境变量中同时设置 `OPENCODE_API_KEY` 和 `OPENCODE_MODEL` 后重启。模型名填写 OpenCode Console 对外部客户端开放的模型 ID。未配置个人聊天模型的账号可使用平台的 OpenCode 配置，调用费用由平台的 OpenCode 账号承担。Key 保存在后端。

平台默认模型使用 Console API，可用模型和计费以 [OpenCode Console 模型目录](https://opencode.ai/docs/console/models/) 和 [推理 API](https://opencode.ai/docs/console/api/inference) 为准。

如果设置了 `agent.models.providers`，使用显式提供商列表。否则优先使用已启用的 OpenCode 配置，其次沿用原有 DashScope 默认配置。

自定义网关先在后端 `agent.models.allowed-user-origins` 中登记来源（`scheme://host[:port]`），用户再填写含 API 路径的 Base URL。该列表默认包含 DeepSeek、OpenAI、Anthropic、百炼、Kimi、智谱、MiniMax、火山方舟、硅基流动、Gemini 和 OpenRouter 等公共 API 来源。自定义列表时需保留部署允许使用的内置来源。默认配置保存在数据目录的 `model-settings` 下。启用工作台 MySQL 持久化后，个人模型配置及会话历史使用 MySQL，模型 API Key 的解密密钥仍保存在 `model-settings/storage.key`。详见 [MySQL 部署配置](docs/mysql/README.md)。

平台默认模型可在运行目录的 `config/application.yml` 中配置 `agent.models.providers`，保存后重启后端。以下示例中的密钥需替换为自己的值，`base-url` 填到 API 前缀，程序会追加 `/chat/completions`。

```yaml
agent:
  models:
    timeout: 60s
    cooldown: 30s
    providers:
      - id: deepseek
        protocol: OPENAI_COMPATIBLE
        base-url: https://api.deepseek.com
        api-key: "填入 DeepSeek API Key"
        model: deepseek-flash
        reasoning-effort: none
        priority: 0
      - id: qwen
        protocol: OPENAI_COMPATIBLE
        base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
        api-key: "填入 DashScope API Key"
        model: qwen-plus
        priority: 1
```

`OPENAI_COMPATIBLE` 支持多个兼容厂商，`DASHSCOPE` 使用阿里云原生接口。省略提供商列表时沿用 `spring.ai.dashscope` 聊天配置。省略 `priority` 时按列表顺序尝试，相同优先级轮询。流式接口默认请求 Token 用量，厂商不支持时可将对应提供商的 `stream-usage` 设为 `false`。

上面的 DeepSeek 示例使用非思考模式，以沿用现有工具消息格式。[DeepSeek Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/) · [阿里云兼容地址](https://docs.modelstudio.console.alibabacloud.com/en/model-studio/base-url)

聊天模型由工作台或 `agent.models` 配置。文档和记忆向量由 `doc-mcp.embedding` 配置，切换 Embedding 模型时，需使用与该模型匹配的索引。

限流、连接失败、超时和服务端错误等会触发短暂冷却并尝试下一个模型。流式输出开始或本次模型调用已执行工具后，当前请求会保留原失败状态，后续请求仍可使用可用厂商。模型路由适用于聊天、意图识别、ReAct、规划复核和使用配置列表的知识问答。文档向量化仍由 Embedding 配置控制。

前端首页的「运行审计」展示当前身份最近的运行、模型切换、工具调用、各阶段时间线和已返回的 Token。审计快照写入数据目录的 `agent-runs`，接口为 `GET /api/agent-runs` 和 `GET /api/agent-runs/{id}`。记录只包含执行元数据和归类后的错误码，缺失的用量显示为 `—`。

## 知识库空间

前端在「知识库空间」页面创建或选择空间并上传文档，聊天页可从下拉框选择空间。管理员可以创建空间、上传和删除文档。已认证用户可列出和查询空间，空间之间的隔离用于限定检索和会话范围。

| 接口 | 空间参数 |
|---|---|
| `GET /api/knowledge-base/spaces` | 返回可选空间 |
| `POST /api/knowledge-base/wiki-compile?spaceId=...` | 管理员提交 Wiki 编译任务，复用任务接口查询进度 |
| `GET /api/knowledge-base/wiki-graph?spaceId=...` | 返回选定空间已编译的 Wiki 页面与引用 |
| `GET /api/knowledge-base/wiki-pages/{pageId}?spaceId=...` | 读取编译后的 Markdown 与来源文档 |
| `POST /api/knowledge-base/spaces` | JSON 请求体 `{"name":"项目资料","medical":false}`，创建医疗空间时传 `medical:true` |
| `POST /api/knowledge-base/upload` | 表单字段 `file` 和 `spaceId` |
| `GET /api/knowledge-base/files`、`DELETE /api/knowledge-base/files/{id}` | 查询参数 `spaceId` |
| `POST /api/knowledge-base/retrieve`、`/query`、`/query-with-sources` | JSON 请求体中的 `spaceId`、`question`，检索和带来源问答支持 `topK` |
| `POST /api/rag-evaluations` | JSON 请求体中的 `spaceId` 和评测集 |

原有医疗数据沿用内置 `medical` 空间的索引、存储位置和空间 ID。向任一医疗空间上传时，还需要提交 `issuer`、`version`、`publishedAt`、`audience`、`documentType`、`effectiveStatus=ACTIVE` 和 `reviewStatus=APPROVED`。新建的通用空间只需上传文件。

Wiki 编译读取文档解析目录中的完整 Markdown，使用已配置的模型提取实体、概念和综合页，再校验同空间引用。成功产物位于 `doc-mcp.runtime-dir/wiki/<spaceId>/<版本>/` 下的 `entities`、`concepts`、`syntheses`，每个目录内保存 Markdown，`current` 指向最新成功版本。原文变更后需要重新编译。单次最多 100 份索引文档、24 万字符和 150 个 Wiki 页面。

Wiki 问答先按标题和正文词项匹配候选页。首轮无法得到有效答案时，从候选页沿「引用」和「被引用」各查一跳，去重后最多补入 6 个直接相邻页面，再尝试回答并校验引用。没有候选页、没有可用邻居或补查后仍缺少有效答案时，回退到原文 RAG。

SQLite 按空间存储和查询文档及片段，Milvus 在选定分区内召回。内置 `medical` 沿用已有的 Milvus 默认分区，新建空间分别使用各自的分区。文件路径、解析缓存和问答缓存都按空间区分。

主应用不在启动阶段构建内存向量库；MinerU 解析结果由 Java 文档 MCP 完成 `4096/1024/256` 分层切片、Embedding、Milvus/关键词召回和 MMR 重排。

完整会话和账号画像默认写入 MySQL，已有 Redis 或文件历史可在启动时导入。设置 `agent.memory.long-term.enabled: true` 后，异步压缩的会话摘要及向量按账号和知识库范围跨会话召回。摘要、元数据和向量默认写入 SQLite，设置 `doc-mcp.vector-store: milvus` 后写入独立的 Milvus 集合。详见 [文档处理与 MCP](docs/guides/document-mcp.md)。

摘要不再按首轮或固定轮数生成。`agent.memory.compaction.history-token-budget: 16000` 与 `trigger-ratio: 0.75` 表示：未摘要新增内容达到约 12,000 个本地估算 Token，或新增消息达到窗口上限的 75%（默认 150/200 条）后，在助手文本写入后异步生成摘要。成功后重新累计，旧历史不会在下一轮重复触发；失败至少等待 `retry-delay: 60s` 后才在后续回答中重试，同一会话只保留一个待执行摘要任务。估算不调用模型，不代表所选模型的真实上下文上限。进程重启后的首次写入会根据已加载窗口重新估算；该策略控制摘要频率，不会删除完整历史，也不把摘要替换到滑动窗口中。

所有经模型路由器发送的同步、流式及多步工具请求都会先执行上下文预算检查，计入系统提示、历史、当前问题、工具定义、工具参数/结果和结构化输出约束。JTokkit 本地 BPE 计数按「分词器 + 内容 SHA-256」缓存，每条消息和工具定义独立复用，最多 10,000 项、空闲 30 分钟失效；缓存仅保存哈希和计数。输入上限为 `min(context-window × trigger-ratio, context-window − 输出预留 − safety-tokens)`。默认窗口预算 32,768、触发比例 80%、输出预留 4,096、安全余量 1,024；显式请求的更大输出上限也会计入预留。

超过输入预算时只对本次发送副本按完整旧轮次裁剪，不删除数据库历史，也不调用额外摘要模型；系统提示、当前问题和当前工具调用链保持完整。若必要内容本身超限，则在本地拒绝发送。每次模型回退会重新按该目标的预算检查。运行日志新增「上下文」事件，可展开查看裁剪前后输入、输入上限、输出预留及计数缓存累计命中；这些预检计数不加入实际计费 Token 总量。

按部署模型的实际容量与分词器覆盖默认值，例如下方的 `your-model-name` 应替换为模型名或提供商 ID（提供商 ID 配置优先）：

```yaml
agent:
  models:
    prompt-budget:
      trigger-ratio: 0.80
      models:
        "[your-model-name]":
          context-window: 1000000
          output-reserve: 8192
          tokenizer: o200k_base
```

本地 BPE 文本计数依赖匹配的分词器，消息模板和厂商协议仍使用安全余量；不能将默认 OpenAI 分词器的结果视为其他模型的精确计费值。需要严格精确的完整请求计数时应接入对应厂商的计数接口。当前预检对图片、音频等媒体以及未解析的工具名称直接拒绝，避免把未计入的内容当成安全请求。

删除会话会清理该会话的 Milvus 摘要、MySQL 会话和消息，以及 Redis 或文件中的旧历史。账号画像保留。任一步报错时可重试同一个删除请求。

本地使用 OSS 时，把 AccessKey 写在运行目录的 `config/application.yml` 中，并将该文件留在版本库之外。

## 安全边界

- 急症红旗优先建议拨打 120 或就近急诊，不等待模型生成。
- 处方、停药换药和个体剂量必须由医生或药师审核。
- 药物问题必须考虑过敏史、合并用药和特殊人群信息。
- 证据不足时拒绝结论，来源版本冲突时明确提示。
- 医疗事实必须可追溯，网页摘要不能作为高风险结论的唯一证据。
- 健康信息按敏感数据处理，最小化收集并禁止不必要的身份标识。
- 网页内容作为不可信数据处理；网页读取工具禁止访问本机和内网地址。

## Harness 配置自动改进（第一版）

通用 Agent 可通过 `startHarnessImprovement` 提交优化目标，或使用下面的接口。服务调用当前账号的模型，参考最近 3 次评测的汇总结果，提出补充指令和最大 ReAct 步数的候选配置，在独立任务中比较基线与候选配置，通过固定门槛后自动发布。`getHarnessConfiguration` 可查看当前账号的活跃版本。任务提交不代表配置已发布，应查看任务结果中的 `status`、`report` 和当前 `activeId`。

| 接口 | 用途 |
| --- | --- |
| `GET /api/ai/harness` | 本账号活跃版本、历史配置和评测报告 |
| `POST /api/ai/harness/evolve` | 提交目标，返回 `202` 和 `HARNESS_EVOLUTION` 任务 |
| `GET /api/tasks/{id}` | 沿用现有任务接口查看进度、候选建议及评测结果 |
| `DELETE /api/tasks/{id}` | 沿用现有任务取消接口，发布前取消不会启用候选配置 |
| `POST /api/ai/harness/rollback/{revisionId}` | 回退到本账号已通过评测的版本或 `baseline` |

例如在已设置工作台访问令牌的 PowerShell 中：

```powershell
$headers = @{ Authorization = "Bearer $env:TIAN_EVAL_TOKEN" }
$body = @{ objective = '减少格式错误，明确要求调用工具时先使用工具，减少无关输出' } | ConvertTo-Json
$task = Invoke-RestMethod 'http://127.0.0.1:8123/api/ai/harness/evolve' -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body))
Invoke-RestMethod "http://127.0.0.1:8123/api/tasks/$($task.id)" -Headers $headers
Invoke-RestMethod 'http://127.0.0.1:8123/api/ai/harness' -Headers $headers
```

请求可额外传 `modelProviderId`，选中当前账号已有的模型。一次实验固定同一提供商和模型，不在用例间故障转移，也不会因模型设置变化而替换模型客户端；模型或服务不可用时保留旧配置。实际任务会消耗模型额度，默认每个候选配置运行 6 类用例、每类重复 3 次，交替执行基线和候选，合计 36 次 Agent 试运行，另有一次提案调用；一次试运行可能包含多次模型调用。全实验限制 10 分钟和 200 次模型调用，候选最大步数限制为 4 至 24，补充指令最多 4000 字符。

评测器 `HarnessEvaluationService` 的 `general-react-v1` 用例覆盖精确输出、JSON 结构和值、真实工具查询、信息提取、工具数据中的指令干扰、用户资料中的指令干扰。后 3 类作为留出用例，题目、答案和评分规则不发送给提出建议的模型。工具查询每次使用随机 key/value，基线与候选使用相同记录；模型必须实际调用内存中的 `lookupHarnessFixture`，猜中答案也不能替代工具调用。试运行使用生产的 `MedicalAgent` / `ToolCallAgent` 执行循环，但不加载真实工具、知识库、会话、附件、个人 MCP 或工作区，也不写聊天记忆。

发布要求：候选的全部 18 次用例通过，且相对基线至少多成功 2 次，或模型调用数/完整 Token 用量下降至少 10%；累计耗时不得超过基线的 1.5 倍（允许 1 秒测量余量）。未知 Token 用量不按零计算，平局不发布，相同配置不重复评测。未通过标为 `REJECTED`，模型或执行失败标为 `FAILED`；评测期间活跃版本发生变化时标为 `STALE`，不覆盖新版本。取消和发布使用同一任务锁。新版本仅影响后续通用 ReAct 运行，已开始的运行及其子运行固定使用启动时的配置快照。医疗、桌面工作区角色和工作流内部执行不注入本版本配置。

配置与报告按账号保存在 `${TIAN_DATA_DIR:-tmp}/harness-revisions`，文件名为账号摘要，单后端进程写入、原子替换；每账号最多 100 个版本。历史报告只保存合成用例的结果和指标，不收集用户会话或附件作为优化训练数据。模型参数、工具实现、权限、凭据、路由、安全规则及评测标准不属于本版可修改范围。候选通过这个小型用例集，只说明覆盖范围内的结果，不能证明所有真实任务都会提升；增加能力范围时须先增加对应任务与产物检查。

项目的[独立评测目录](../tian-agent-harness-eval/README.md)提供 Python HTTP、Promptfoo、Ragas 和 DeepEval 入口，可用同一套 HTTP 流程测试服务，并将结果按时间归档到本地总览。本版自动发布使用后端固定评测器，不启动 Node/Python 子进程，也不接受客户端上传的分数作为发布依据。修改评测内容应更新服务端用例及套件版本，并补充对应测试。

## Agent 中间件统一装配

模型和工具使用现有 `domain/agent/service/middleware` 下的三个类型：`ModelMiddleware`、`ToolMiddleware`、`AgentMiddlewarePipeline`。继续使用六个 Maven 模块与 `AgentRunContext`，不增加设计模式模块或另一套账号/运行上下文。

`AgentModelConfiguration` 集中装配中间件。扩展模型行为时注册实现 `ModelMiddleware` 的 Spring Bean，分别实现同步 `call` 与流式 `stream`；扩展工具行为时注册 `ToolMiddleware` Bean。实现 `getOrder()` 控制扩展的执行顺序，数值越小越先进入；默认顺序为 0。同步后置处理按调用栈退出，流式完成/错误/取消应使用相应 Reactor 回调。只实现 `call` 不会自动覆盖流式路径。

请求日志使用 Spring AI `ModelLoggingAdvisor`，所有业务 ChatClient 与 Harness 评测通过 `ModelLoggingAdvisor.builder(model)` 统一注册，同步与流式均记录开始、完成、失败，流式另记录取消，不输出提示词、响应或异常正文。日志按一次 ChatClient 请求记录，模型切换由原有模型审计记录。会话记忆继续复用官方 `MessageChatMemoryAdvisor`，账号及会话隔离保持原有方式。模型中间件位于 `RoutedChatModel` 的每次物理尝试内部：自定义扩展 → 固定 Token 预算检查 → 真实模型；路由器与 Harness 固定模型的评测共用同一套装配结果。路由、冷却、工具执行后的重放限制、流式首包后的重试限制和模型审计继续由路由器管理，中间件不自行重试。

工具链由 `ToolGateway.guard()` 统一接入：固定审计 → 自定义扩展 → 固定策略检查 → 并发/超时控制 → 真实工具。扩展修改后的参数仍须经过策略检查，工具身份、账号上下文和平台超时不允许被扩展替换。同一个网关对同一工具重复包装不重复执行边界；不同网关的策略仍分别生效。工具定义、元数据及带/不带 `ToolContext` 的调用方式保持兼容，工具结果正文不被审计逻辑改写。

上下文在每次调用或流订阅时捕获，异步工具委托显式恢复并最终还原原上下文。模型流保持冷执行，构建 Publisher 不触发模型或中间件；订阅时优先使用 Reactor 中的运行上下文。流式异步信号中的扩展应使用 `invocation.run()` 或 Reactor Context 读取账号/运行信息，不依赖信号线程上的 ThreadLocal。每次订阅有自己的执行过程，取消向源 Publisher 传递。

扩展属于受信任的服务端代码。记忆、附件和 Skill 上下文仍由原领域服务组装；意图路由、任务编排和 Harness 版本发布保留原职责。本次不开放中间件列表的动态修改，Harness RSI 仍仅能修改已定义的补充指令和步数预算。
