# Tian Agent Harness 工作台

Tian 是一个用于智能问答、任务编排和工具调用的 AI Agent 工作台。Agent 可以直接对话，也可以检索选定的知识库并带来源回答。知识库支持按主题导入资料和浏览 Wiki 图谱，内置的 `medical` 空间用于管理医疗资料。Windows 桌面端可在授权的工作区读写文件，并通过 AppContainer 沙箱运行命令。

## Windows 桌面版 v0.1.1

安装 Windows x64 版本后，在左下角「设置 → 服务连接」填写后端地址和访问令牌。常用地址为 Java 的 `http://127.0.0.1:8123/api/` 或 Python 的 `http://127.0.0.1:18080/api/`。 [GitHub 发版页面](https://github.com/buhdgogh/tian-agent-harness/releases/tag/v0.1.1)

- 侧栏「知识库」直接进入问答，选库后即可提问。右上角可导入文件并跟踪逐文件索引进度，顶部可切换 Wiki。文档管理支持筛选、勾选和批量删除。
- 输入框提供仅可查看、工作区内可修改、完全权限和帮我审查四种模式。Agent 回复中显示文件改动摘要、逐文件差异和实际测试结果，支持撤销本轮文件改动。
- 设置将服务连接、模型、MCP、Skills 与 Prompt、服务状态分组。已保存模型和高级参数可按需展开。

## 工作台

| 页面 | 功能 |
| --- | --- |
| **知识库导入** | 创建通用或医疗空间，批量选择文件，查看异步解析和索引进度。同一空间内按文件 SHA-256 去重，删除空间时需输入当前账号名确认。 |
| **Agent 问答** | 可选一个完整知识库空间。意图路由选择 ReAct 或 Planner–Executor–Reviewer 工作流，页面通过 SSE 展示回复、执行路径和工具调用。输入框右下角可为后续请求指定优先模型。 |
| **桌面工作区** | 左侧按目录分组管理会话，支持直接聊天、按需写入默认目录，以及在同一工作区新建多个会话。文件操作由 Rust 限定在授权目录，命令通过 Windows AppContainer 运行。 |
| **Wiki 知识图谱** | 按空间读取完整解析 Markdown，分段提取实体、概念和综合页，生成带来源和引用的 Markdown。支持在图谱上查看相邻节点和页面正文。跨文档综合阶段遇到模型不可用时，可保留已提取的页面和引用。 |
| **运行日志** | 按账号查看模型尝试与切换、工具调用、执行阶段、缓存命中与未命中、耗时、Token 和失败原因。 |
| **模型设置** | 按账号配置 OpenAI 兼容或 Anthropic 接口，可设置 Base URL、模型名、API Key 和优先级。已有 DashScope 原生配置可继续管理。 |
| **MCP 设置** | 添加远程 Streamable HTTP 服务，发现工具、勾选授权项并保存。支持可选的 Bearer Token。 |

文档经过解析、清洗和分层切片后入库。清洗会处理可识别的页眉页脚、页码、水印和重复文本块。配置 MinerU 后可利用版面解析能力，自动模式可回退到本地 Tika。检索在选定空间内融合向量相似度与关键词覆盖率，再通过 MMR 降低结果重复。解析和索引配置见 [文档处理与 MCP](tian-agent-harness-backend/docs/guides/document-mcp.md)。

## 项目结构

```text
Tian-Agent-Harness-main/
├── tian-agent-harness-frontend/        Web 工作台（Vue 3、Vite 4、TinyRobot、ECharts）
├── tian-agent-harness-client/          独立桌面端（Tauri 2、Rust、Vue 3、TypeScript、Pinia、SQLx）
│   ├── src/                      桌面页面、路由和 Tauri 调用封装
│   └── src-tauri/                Windows 沙箱、后端客户端、SQLx 持久化和打包配置
├── tian-agent-harness-python/          Python FastAPI 后端
├── tian-agent-harness-eval/            HTTP、Promptfoo、Ragas、DeepEval 和评测报告
└── tian-agent-harness-backend/         Java 21、Spring Boot 3.5、Spring AI 1.0
    ├── tian-agent-harness-api/         HTTP 和 MCP 请求、响应契约
    ├── tian-agent-harness-app/         Spring Boot 启动类、Bean 装配与运行配置
    ├── tian-agent-harness-domain/      Agent、会话、知识库、医疗、任务业务域
    ├── tian-agent-harness-infrastructure/  数据库 Mapper、模型和外部服务适配
    ├── tian-agent-harness-trigger/     REST、SSE 和 MCP 入站接口
    ├── tian-agent-harness-types/       跨模块配置、类型与异常
    └── docs/                     MySQL 初始化脚本、Docker Compose 和使用说明
```

桌面端通过 Tauri command 调用 Rust。Rust 通过 HTTP 访问独立启动的 Java 或 Python 后端，并在 Windows 本机管理工作区。后端不可用时，仍可查看已缓存的会话和执行权限模式允许的显式本地操作。

领域模块按业务划分，每个业务域按需组织 `adapter`、`model` 和 `service`。Java 的 MySQL 和 SQLite 数据源分别绑定 Mapper。桌面端通过 SQLx 管理自己的会话库。

| 存储 | 数据 |
| --- | --- |
| Java MySQL | 普通 Agent 和知识库对话存入 `agent_session`、`agent_session_message`。还保存账号画像、模型配置和个人 MCP 配置。 |
| ClickHouse | 默认保存 Trace、执行阶段、工具调用、模型切换、耗时及 Token。暂时不可用时，后端写入待补传队列。旧版 MySQL 和文件审计仍可查询。 |
| Java SQLite | 知识库空间、解析任务、文档和 Chunk 元数据。后端默认文件为 `data/knowledge.sqlite`，本地向量也保存在该文件。 |
| 桌面 SQLx | 默认使用本机 SQLite，也可独立配置 MySQL。保存桌面会话、共享历史缓存和沙箱回执。本机 SQLite 另保存目录授权和 Java 访问配置。 |
| Milvus | 可选的知识库和长期记忆存储。叶子 Chunk 和长期记忆分别写入独立集合，默认使用 SQLite。 |
| Redis | 上传限流、RAG 语义缓存，以及可导入的旧版会话历史。 |
| 文件系统或 OSS | 原始上传文件。解析后的 Markdown 和编译后的 Wiki 版本保存在配置的本地目录。 |

## 开发协作

根目录的 `AGENTS.md` 是本地协作指南，涵盖全仓结构、测试和边界约定。仓库内可直接查阅 [Java 模块 AGENTS.md](tian-agent-harness-backend/AGENTS.md) 和 [评测模块 AGENTS.md](tian-agent-harness-eval/AGENTS.md)。

## 开发环境

| 部分 | 环境要求 |
| --- | --- |
| Java 后端 | JDK 21、Maven。后端使用 Spring Boot 3.5.13 和 Spring AI 1.0.0。 |
| Web 前端 | Node.js 20 或更新版本、npm；Vue 3 和 Vite 4。 |
| 桌面前端 | Node.js 20.19+ 或 22.12+、npm；Vue 3、TypeScript 和 Vite 7。 |
| Windows 桌面开发和打包 | Tauri 2、Rust stable MSVC、Visual Studio C++ 桌面开发工作负载、Windows SDK 和 Microsoft Edge WebView2 Runtime。 |
| 本地数据服务 | Docker Compose 启动 MySQL、ClickHouse、Redis、Milvus、etcd 和 MinIO。Java 和桌面端各自打开本机 SQLite。 |

后端构建前运行 `mvn -v`，确认 Maven 使用 Java 21。如果当前终端使用其他 JDK，可在 PowerShell 中为本次会话切换。下面的路径请替换为实际安装位置。

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
mvn -v
```

使用 rustup 安装 Rust 后，在 Windows x64 上运行 `rustup default stable-msvc`，并用 `rustc -vV` 确认 `host` 为 `x86_64-pc-windows-msvc`。Tauri CLI 随桌面端 npm 依赖安装。 [Tauri Windows 前置要求](https://v2.tauri.app/start/prerequisites/#windows)

## 本地启动

使用 Web 或桌面端的模型与知识库功能时，先启动对应后端及其数据服务。只使用 Windows 桌面端的显式本地工作区操作时，可直接启动桌面端。

### 1. 准备 MySQL 和 Docker 依赖

Compose 首次初始化 MySQL 数据卷时创建 `tian_ai_agent` 库、设置 `root` 密码，并在容器内执行[建表 SQL](tian-agent-harness-backend/docs/mysql/tian_ai_agent.sql)。已有项目库时，先把源库导入新容器并核对数据，再启动后端。 [MySQL 迁移说明](tian-agent-harness-backend/docs/mysql/README.md)

在项目根目录打开 PowerShell，进入后端目录并准备 `.env`。

```powershell
cd tian-agent-harness-backend
if (!(Test-Path .env)) { Copy-Item docs/docker/.env.example .env }
```

在后端根目录的 `.env` 中设置 `MYSQL_PASSWORD` 和 `CLICKHOUSE_PASSWORD`。`MINERU_TOKEN` 和 `SEARCH_API_KEY` 可按需配置。MySQL 默认使用 `127.0.0.1:13306`，ClickHouse HTTP 默认使用 `127.0.0.1:18123`，可通过 `MYSQL_PORT` 和 `CLICKHOUSE_HTTP_PORT` 修改宿主机端口。

```powershell
docker compose --env-file .env -f docs/docker/compose.yml up -d
docker compose --env-file .env -f docs/docker/compose.yml ps
```

### 2. 启动后端

已有旧知识库的工作区可在首次启动新版前按[SQLite 迁移说明](tian-agent-harness-backend/docs/sqlite/README.md)迁移数据。

在 [application.yml](tian-agent-harness-backend/tian-agent-harness-app/src/main/resources/application.yml) 的 `agent.access` 下配置访问令牌。管理员使用 `admin-token`，普通用户在 `users` 中配置 `id` 和 `token`，外部知识库 MCP 客户端可使用专用的 `mcp-token`。各令牌使用不同的值，长度至少 24 个可打印 ASCII 字符。

在后端根目录打包并启动应用。

```powershell
mvn -pl tian-agent-harness-app -am package -DskipTests
java -jar tian-agent-harness-app/target/tian-agent-harness-backend.jar
```

也可以在 IDEA 中运行 `TianAiAgentAdminApplication`，工作目录选后端根目录。启动参数加上 `--spring.profiles.active=local` 可启用长期记忆。知识库向量和长期记忆默认存入 SQLite，将 `doc-mcp.vector-store` 配置为 `milvus` 可统一切换到 Milvus。

- 后端 API 根路径为 `http://localhost:8123/api`。
- 健康检查为 `GET /api/health`。
- Swagger UI 路径为 `/api/swagger-ui.html`。

### 3. 启动 Web 端

从项目根目录另开 PowerShell：

```powershell
cd tian-agent-harness-frontend
npm ci
npm run dev
```

打开 [Web 工作台](http://localhost:3000)，在右上角「设置访问令牌」填写步骤 2 中配置的令牌。Vite 将同源 `/api` 请求代理到 `http://127.0.0.1:8123`。如需直接连接其他后端，可在 Web 项目的 `.env.local` 设置 `VITE_API_BASE_URL`。 [Web Vite 配置](tian-agent-harness-frontend/vite.config.js)

### 4. 启动 Windows 桌面端

从项目根目录另开 PowerShell：

```powershell
cd tian-agent-harness-client
npm ci
$env:TIAN_JAVA_PORT = '8123'
npm run tauri dev
```

桌面开发服务使用 `127.0.0.1:1420`，可与 Web 开发服务同时运行。桌面端默认探测 `http://127.0.0.1:8080/api/health`；本仓库的 Java 服务使用 `8123`，因此上例显式设置端口。

在「设置 → 服务连接」填写后端地址和访问令牌。首次启动也可从进程环境读取 `TIAN_JAVA_URL`、`TIAN_JAVA_PORT` 和 `TIAN_JAVA_TOKEN`。通过「服务状态」检查连通性。 [桌面端说明](tian-agent-harness-client/README.md) · [Python 后端启动说明](tian-agent-harness-python/docs/backend.md)

### 桌面会话和工作区

「Agent 问答」左侧按工作区分组。点击分组名称可以折叠或展开会话。

- **新建对话**。直接开始聊天。文件任务会按需启动沙箱，文件写入当前会话的默认目录。Windows 上该目录位于 `%APPDATA%\com.tianaiagent.desktop\runtime\agent-files\<访问配置标识>\<会话 ID>`，回复会显示完整路径。
- **添加工作区**。选择本机目录后创建分组及首个会话。点击分组旁的「＋」可在同一目录下新建独立会话。每个会话的绑定在选定后固定，各自使用沙箱和聊天记录，共用目录中的本机文件。
- **本轮授权其他目录**。确认目标目录及权限后，Agent 在独立沙箱中执行，该授权仅用于当轮任务。

Agent 根据任务自动选择勘查、修改、测试和复核步骤。原生文件工具按所选权限直接处理工作区。运行命令或测试时选择「完全权限」并确认，命令在新的 AppContainer 进程中运行，项目目录对该进程以只读方式开放。可使用 `/ls`、`/read 路径`、`/write 路径`（换行输入正文）或 `/exec echo hello`。

工作区任务中断后，原会话会显示「已中断」「可继续」或「需要确认」。续跑沿用原设备与工作区，跳过已保存回执的步骤。命令可能已经执行而回执缺失时，核对后可明确选择重试，并重新确认命令授权。

跨工作区授权显示目标目录、读写范围和命令权限，仅本轮有效。每条沙箱命令单独确认，提示包含完整命令和目录。确认窗口为 40 秒。授权决策及执行结果可在会话运行日志和桌面诊断中排查。 [桌面工作区与续跑说明](tian-agent-harness-client/README.md#工作区授权与任务恢复)

### 跨端历史和桌面存储

使用同一 Java 服务和账号，在桌面端点击「同步历史」即可打开 Web 中的共享会话。继续对话时沿用原会话 ID 和知识库范围。普通 Agent 和知识库回复由 Java 写入共享历史，回到 Web 刷新对应会话即可查看。沙箱回执、目录绑定和授权保存在本机。

桌面端默认使用 SQLx 和 SQLite，Windows 上的数据库为 `%APPDATA%\com.tianaiagent.desktop\workbench.sqlite3`。Java 离线时，仍能查看已缓存的会话列表和消息。也可先创建桌面专用 MySQL 数据库，在启动桌面应用的 PowerShell 中设置连接地址。

```powershell
$env:TIAN_DESKTOP_MYSQL_URL = 'mysql://USER:PASSWORD@127.0.0.1:13306/tian_agent_desktop'
```

配置 MySQL 后，桌面会话和共享历史缓存写入该库，连接失败时界面会提示重试。切换数据库需要自行迁移已有数据。本机目录授权和 Java 访问配置使用本机 SQLite，Windows 上的访问令牌由当前用户的 DPAPI 保护。

运行链路可在「运行日志」查看。服务端 Trace 默认写入 ClickHouse 的 `tian_traces.agent_trace_spans`。桌面沙箱和单轮目录授权的记录可从「桌面诊断」查看。 [Trace 查询与配置](tian-agent-harness-backend/README.md#agent-trace-与审计)

## 构建 Web 和桌面端

分别在对应目录安装依赖后执行：

| 目标 | 目录 | 命令 | 产物 |
| --- | --- | --- | --- |
| Web 静态文件 | `tian-agent-harness-frontend` | `npm run build` | `dist/`。部署时由 Web 服务器转发 `/api`，可参考 [Nginx 示例](tian-agent-harness-frontend/nginx.conf)。 |
| Windows x64 安装包 | `tian-agent-harness-client` | `npm run tauri build -- --bundles nsis` | `src-tauri/target/release/bundle/nsis/*_x64-setup.exe`。 |
| Windows 独立可执行文件 | `tian-agent-harness-client` | `npm run tauri build -- --no-bundle` | `src-tauri/target/release/tian-agent-harness-desktop.exe`。 |

在项目根目录可直接启动已构建的桌面端。

```powershell
& .\tian-agent-harness-client\src-tauri\target\release\tian-agent-harness-desktop.exe
```

Windows 应用运行需要 WebView2，工作区命令使用系统 AppContainer。安装包包含桌面客户端，模型和知识库功能需单独连接后端。

## 配置模型和 MCP

### 模型

在「模型设置」选择 **OpenAI 兼容**或 **Anthropic**，填写对应的 Base URL、模型名和厂商 API Key。OpenAI 兼容支持 OpenAI、DeepSeek、Qwen 等预设，Anthropic 默认地址为 `https://api.anthropic.com`。自定义地址的来源需要加入 `agent.models.allowed-user-origins`。

模型配置按账号保存，API Key 加密存入 MySQL。Agent 输入框右下角的「自动选择」按优先级从小到大尝试，同优先级轮询。手动选择会把该模型提前到本轮的首选位置，遇到可安全重试的故障时按原顺序切换。实际尝试和切换记录可在「运行日志」查看。OpenCode 免费模型按显式选择调用，失败时会返回对应错误。

「模型设置」按聊天、向量嵌入和免费模型分组。创建知识库时，从当前账号已启用的嵌入模型中选择一个。OpenCode 免费模型共用一份个人 API Key，后端需要安装官方 OpenCode CLI，并通过 PATH 或 `OPENCODE_EXECUTABLE` 指定可执行文件。保存 Key 后可在 Agent 问答中选择免费模型。 [OpenCode 后端配置](tian-agent-harness-backend/README.md#opencode-平台默认模型)

### MCP

- **连接第三方工具**。先将信任的来源加入 `agent.mcp.allowed-origins` 并重启后端，再在「MCP 设置」填写完整 Streamable HTTP 端点。比如白名单填 `https://tools.example.com`，端点填 `https://tools.example.com/mcp`。发现工具、勾选并保存后，当前账号的通用 Agent 和工作流可以调用它们，执行仍经过工具网关。
- **对外提供知识库工具**。启用 `doc-mcp.enabled` 时，外部客户端可连接 `POST /api/mcp`，调用空间列表、混合检索、带来源问答、Chunk 上下文和空间状态。请求使用管理员或专用 MCP 访问令牌。

工作台访问令牌用于识别本系统账号。模型 API Key 和远程 MCP Bearer Token 分别用于向对应外部服务鉴权。备份数据库时，也要保留后端数据目录下的 `model-settings/storage.key`。

## 运行评测

在 `tian-agent-harness-eval` 目录执行。先启动测试后端，填写评测账号令牌。Java 默认端口为 `8123`，Python 默认端口为 `18080`。

```powershell
$env:TIAN_EVAL_BASE_URL = 'http://127.0.0.1:8123/api'
$env:TIAN_EVAL_TOKEN = Read-Host '评测账号访问令牌' -MaskInput
```

| 入口 | 运行方式 | 评测内容 |
| --- | --- | --- |
| Python HTTP | `python -X utf8 evaluate.py` | 健康检查、鉴权、可选的 Agent SSE/Trace 与检索。 |
| [Promptfoo](tian-agent-harness-eval/promptfoo/README.md) | `python -X utf8 promptfoo/run.py chat`，或将 `chat` 改成 `agent`、`rag` | 普通对话、Agent 路由、知识库回答与引用。需 Node.js 和 npm。 |
| [Ragas](tian-agent-harness-eval/ragas/README.md) | 安装 `ragas/requirements.txt` 后运行 `python -X utf8 ragas/run.py` | 文档精确率、召回率和可选的 Faithfulness。 |
| [DeepEval](tian-agent-harness-eval/deepeval/README.md) | 安装 `deepeval/requirements.txt` 后运行 `python -X utf8 deepeval/run.py` | Agent 精确文本、JSON 结构与字段值、模型 Trace。 |

知识库用例需要先导入评测样本文档、等待索引完成，并设置 `TIAN_EVAL_SPACE_ID`。模型类用例使用评测账号已启用的模型。Ragas 的 Faithfulness 另需配置裁判模型。 [评测准备和完整命令](tian-agent-harness-eval/README.md)

各评测入口会按完成时间归档到 `tian-agent-harness-eval/results/history/`，并刷新本地 `tian-agent-harness-eval/index.html`。在浏览器打开总览可按框架查看历史、通过率、指标和单轮报告。也可以运行 `python -X utf8 overview.py` 刷新已有记录。

## 常用接口

| 接口 | 用途 |
| --- | --- |
| `POST /api/ai/dispatch/stream` | Agent 问答。请求包含 `message`、`chatId`，可传 `spaceId` 和 `modelProviderId`。 |
| `GET /api/ai/sessions`、`GET /api/ai/sessions/{chatId}/messages` | 查询当前账号的共享会话列表和消息。Web 与桌面端传入相同的 `type=agent`、`workspace=true` 和知识库范围。 |
| `GET /api/knowledge-base/spaces`、`POST /api/knowledge-base/upload` | 查看空间和上传文件。上传使用 multipart 表单字段 `file`、`spaceId`。 |
| `POST /api/knowledge-base/wiki-compile`、`GET /api/knowledge-base/wiki-graph` | 按 `spaceId` 提交 Wiki 编译任务或加载图谱。 |
| `GET /api/tasks/{taskId}`、`GET /api/agent-runs/{id}` | 查询任务进度或查看运行审计。 |
| `GET /api/model-providers`、`GET /api/mcp-servers` | 查询当前账号的模型和 MCP 配置。 |

业务接口使用 `Authorization: Bearer <token>`。文档操作需要管理员权限。更多细节见 [后端说明](tian-agent-harness-backend/README.md)、[工作流指南](tian-agent-harness-backend/docs/guides/agentworkflow.md) 和 [Docker Compose](tian-agent-harness-backend/docs/docker/compose.yml)。
