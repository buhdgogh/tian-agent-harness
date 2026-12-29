# Tian Agent Harness Python 后端

Python 后端使用 FastAPI、Uvicorn、Pydantic、HTTPX、SQLAlchemy 和 aiosqlite。Windows Tauri 通过 `/api` 连接，默认端口为 18080。

## 目录结构

```text
tian-agent-harness-python/
├── tian_harness/
│   ├── app.py            FastAPI 应用工厂和服务生命周期
│   ├── config.py         环境配置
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
- Tauri 在访问配置中输入 `http://127.0.0.1:18080` 和相同的访问令牌。远程部署时填写可访问的 HTTPS 地址，生产反代应禁用 SSE 响应缓冲。
- 首次使用独立 SQLite 时，在模型配置中添加对话模型后再发送消息。开两个账号可以验证模型设置和会话隔离。

## 数据和兼容范围

从 Python 项目根目录启动时，模型设置和会话默认写入 `docs/database/harness.sqlite`，知识库默认写入 `docs/database/knowledge.sqlite`。API Key 使用独立的 AES-GCM 存储密钥加密，备份数据库时同时保留 `runtime/model-settings/storage.key` 或 `TIAN_MODEL_KEY_FILE` 指定的文件。对话完成后一次事务提交用户和助手消息。中断或上游在部分输出后报错时，本轮不会作为完整会话写入。

工作流检查点、上传文件、解析结果、Wiki 产物、审计重试队列和 OpenCode 临时目录默认位于 `runtime/`。可通过 `TIAN_DATA_DIR` 修改运行目录。若启动命令重定向输出，日志可放在 `runtime/logs/`。

Python 实现按模块组织。

| 模块 | 实现 |
| --- | --- |
| 对话与模型 | 账号隔离的会话、SSE、模型优先级与故障回退。支持 OpenAI 兼容、Anthropic、DashScope、Embedding 和配置后的 OpenCode CLI。 |
| Agent 与任务 | 受限 ReAct、DAG 后台步骤、复核、模型和工具审计、任务查询与取消。Python 检查点支持服务端重启续跑。 |
| 桌面工作区 | SSE 分发角色工具，Rust 继续执行 AppContainer 内的命令与文件操作。续跑沿用原账号、会话、设备和目录。未知执行结果需要人工核对。 |
| Skills、Prompt 和附件 | Skill 正文与资源保存在目录，Prompt 使用数据库保存。附件与会话绑定，解析文本仅注入原会话。 |
| 知识库与 Wiki | 文档入库、MinerU 与本地解析、分层索引、向量与关键词融合、MMR、引用、Wiki 编译和 RAG 评测。 |
| MCP 与审计 | 远端工具发现和逐项授权、MCP 知识库接口、MySQL 审计与可选 ClickHouse 镜像。 |
| 上下文与 Harness | 请求前预算、阈值摘要、用户偏好、可选跨会话召回，以及固定测试集评估后的版本发布和回滚。 |

默认使用 SQLite。部署时应持久化本地数据库、运行目录和模型存储密钥。

- Milvus 使用 `.[vector]`，阿里云 OSS 使用 `.[object-storage]`。只在相应模式启用时需要安装。OpenCode 通过 `TIAN_OPENCODE_EXECUTABLE`启用。
- SearchAPI 网页搜索的凭据管理已接入，查询执行需要单独确认向供应商发送哪些文本。

文件任务和会话锁采用单进程模式，启动一个 Uvicorn worker。切换知识库或 Skill 写入端时使用同一个后端实例管理相应资源。

## 测试

```powershell
python -m pytest -q
```

测试使用独立 SQLite 与模拟模型服务，覆盖对话协议、模型回退、账户隔离、可恢复工作流、知识库入库检索、Wiki、RAG 评测、附件、Skills、MCP 和审计。测试无需真实模型密钥。
