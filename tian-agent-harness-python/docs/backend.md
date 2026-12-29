# Tian Agent Harness Python 后端

Python 后端使用 FastAPI、Uvicorn、Pydantic、HTTPX、SQLAlchemy 和 aiosqlite。Vue 和 Windows Tauri 仍通过 `/api` 连接。Python 联调端口为 18080，Java 源码保留用于对照。

## 目录结构

```text
tian-agent-harness-python/
├── tian_harness/
│   ├── app.py            FastAPI 应用工厂和服务生命周期
│   ├── config.py         环境配置
│   ├── java_mysql.py     复用现有 MySQL 和模型配置的启动入口
│   ├── api/              HTTP 与 SSE 路由、鉴权、请求结构
│   ├── agent/            工作流、任务检查点、审计与 Harness 评估
│   ├── conversation/     会话上下文、摘要与记忆
│   ├── models/           模型配置、路由与故障回退
│   ├── workspace/        桌面工作区请求和工具回执
│   ├── knowledge/        文档入库、检索与 Wiki
│   ├── tools/            MCP、Skills、Prompt 与会话附件
│   └── persistence/      数据库、文件和外部存储适配
├── tests/
│   ├── contract/         客户端接口契约
│   └── integration/      工作流、知识库、MCP 等功能联测
├── docs/
│   ├── backend.md        后端使用与配置说明
│   └── database/         本地 SQLite 数据库
├── runtime/              日志、任务检查点和运行文件
├── pyproject.toml
└── .env.example
```

## 启动

在本目录打开 PowerShell，安装 Python 3.12 依赖。

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -e ".[test]"
Copy-Item .env.example .env
```

在本地 `.env` 填入 `TIAN_ADMIN_TOKEN`，可使用当前客户端已有的管理员令牌。令牌至少包含 24 个可打印 ASCII 字符。需要不同账号时，用 `TIAN_USERS` 配置账号和令牌，每个令牌唯一。默认白名单包含 DeepSeek、OpenAI、Anthropic、百炼、Kimi、智谱、MiniMax、火山方舟、硅基流动、Gemini 和 OpenRouter 等公共 API 来源。自建网关可通过 `TIAN_MODEL_ALLOWED_ORIGINS` 配置。设置该变量会替换默认列表，配置时请保留仍需使用的来源。

```powershell
.\.venv\Scripts\python.exe -m uvicorn tian_harness.app:create_app --factory --host 127.0.0.1 --port 18080
```

- 健康检查访问 `http://127.0.0.1:18080/api/health`，返回纯文本 `ok`。
- Vue 在 frontend 启动前设置 `$env:VITE_API_BASE_URL='http://127.0.0.1:18080/api'`，然后运行原来的开发命令。在界面使用上面配置的访问令牌。
- Tauri 在访问配置中输入 `http://127.0.0.1:18080` 和相同的访问令牌。远程部署时填写可访问的 HTTPS 地址，生产反代应禁用 SSE 响应缓冲。
- 首次使用独立 SQLite 时，在模型配置中添加对话模型后再发送消息。开两个账号可以验证模型设置和会话隔离。

## 数据和兼容范围

从 Python 项目根目录启动时，模型设置和会话默认写入 `docs/database/harness.sqlite`，知识库默认写入 `docs/database/knowledge.sqlite`。API Key 使用独立的 AES-GCM 存储密钥加密，备份数据库时同时保留 `runtime/model-settings/storage.key` 或 `TIAN_MODEL_KEY_FILE` 指定的文件。对话完成后一次事务提交用户和助手消息。中断或上游在部分输出后报错时，本轮不会作为完整会话写入。

工作流检查点、上传文件、解析结果、Wiki 产物、审计重试队列和 OpenCode 临时目录默认位于 `runtime/`。可通过 `TIAN_DATA_DIR` 修改运行目录，MySQL 联调入口使用 `TIAN_PYTHON_DATA_DIR` 指定 Python 运行目录。若启动命令重定向输出，日志可放在 `runtime/logs/`。

已有 Java 历史和模型设置保存在 MySQL 时，可显式使用相同表结构联调。先在数据副本上验证，Python 会读写配置中指定的模型和会话表。

本地仓库可直接启动 MySQL 联调模式。它读取相邻 Java 项目的配置和原存储密钥，按现有表结构访问数据库，无需把访问令牌或数据库密码写入 Python 配置。

```powershell
.\.venv\Scripts\python.exe -m pip install -e ".[mysql]"
.\.venv\Scripts\python.exe -m tian_harness.java_mysql --port 18080
```

启动前请先让现有 MySQL 服务就绪。若实际端口与 Java 的 `.env` 不同，可指定 `--mysql-port`。若 Java 使用自定义数据目录，可用 `--java-data-dir` 指向包含 `model-settings/storage.key` 的目录。

若要在已保存的对话模型全部不可用时继续联调，可追加 `--with-java-default-model`，将 Java 的默认 DashScope 模型用作本进程的备用模型。该选项不会改写 MySQL 中保存的模型列表。

1. 使用 `python -m pip install -e ".[mysql,test]"` 安装 MySQL 驱动。
2. 将 `TIAN_DATABASE_URL` 指向已初始化 Java 表结构的数据库，格式为 `mysql+asyncmy://user:password@host:port/database?charset=utf8mb4`。URL 中的特殊字符需要编码。
3. 将 `TIAN_MODEL_KEY_FILE` 指向对应 Java 数据目录中 `model-settings/storage.key` 的副本。模型密码兼容现有的 AES-GCM 信封及账号绑定格式。仅迁移会话时不需要旧模型密钥。
4. 使用 `TIAN_KNOWLEDGE_DB` 指向 Java 的知识库 SQLite 文件可复用空间、文档元数据和本地索引。空间和文档变更将写入该文件。

Python 实现按模块组织。

| 模块 | 实现 |
| --- | --- |
| 对话与模型 | 账号隔离的会话、SSE、模型优先级与故障回退。支持 OpenAI 兼容、Anthropic、DashScope、Embedding 和配置后的 OpenCode CLI。 |
| Agent 与任务 | 受限 ReAct、DAG 后台步骤、复核、模型和工具审计、任务查询与取消。Python 检查点支持服务端重启续跑。旧 Java 任务记录可查询，运行中的旧任务由原引擎继续处理。 |
| 桌面工作区 | SSE 分发角色工具，Rust 继续执行 AppContainer 内的命令与文件操作。续跑沿用原账号、会话、设备、原模型设置和目录。已保存回执的工具直接通过检查点恢复。缺少命令回执时等待用户核对并重新授权。 |
| Skills、Prompt 和附件 | Skill 正文与资源保存在目录，Prompt 使用原有表。附件与会话绑定，解析文本仅注入原会话。 |
| 知识库与 Wiki | 文档入库、MinerU 与本地解析、分层索引、向量与关键词融合、MMR、引用、Wiki 编译和 RAG 评测。 |
| MCP 与审计 | 远端工具发现和逐项授权、MCP 知识库接口、MySQL 审计与可选 ClickHouse 镜像。 |
| 上下文与 Harness | 请求前预算、阈值摘要、用户偏好、可选跨会话召回，以及固定测试集评估后的版本发布和回滚。 |

MySQL 联调模式沿用 Java 的账号、会话、模型配置和已有知识库元数据。Python 首次连接会创建 `agent_workflow_publication`，用于保证恢复任务发布结果时不会重复追加消息。部署时应持久化 `runtime/`、本地 SQLite 数据库及原模型存储密钥。

- Milvus 使用 `.[vector]`，阿里云 OSS 使用 `.[object-storage]`。只在相应模式启用时需要安装。OpenCode 通过 `TIAN_OPENCODE_EXECUTABLE` 或 Java 原有的 CLI 配置启用。
- 现有 Java Redis/Kryo 历史应先导入 MySQL。Python 不直接读取 Kryo 文件。
- Java 已启动但不可确认结果的旧工作区任务，需要在原引擎核对。Python 任务检查点与其自身工具回执对应。
- SearchAPI 网页搜索的凭据管理已接入，查询执行需要单独确认向供应商发送哪些文本。

文件任务和会话锁采用单进程模式，启动一个 Uvicorn worker。切换知识库或 Skill 写入端时使用同一个后端实例管理相应资源。

## 测试

```powershell
python -m pytest -q
```

测试使用独立 SQLite 与模拟模型服务，覆盖对话协议、模型回退、账户隔离、可恢复工作流、知识库入库检索、Wiki、RAG 评测、附件、Skills、MCP 和审计。测试无需真实模型密钥。桌面工作区 Trace 记录命令授权决策、执行结果和缺少回执时的待核对状态。通过 HTTP 运行独立评测的方式见[评测 README](../../tian-agent-harness-eval/README.md)。
