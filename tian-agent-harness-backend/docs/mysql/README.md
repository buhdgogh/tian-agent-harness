# MySQL 部署配置

项目已更名为 `tian-agent-harness`。数据库 `tian_ai_agent` 和已有持久化数据沿用原标识；Compose 数据卷默认使用旧前缀 `tian-ai-agent`，避免改名后连接空卷。新环境可通过 `TIAN_VOLUME_PREFIX` 指定自己的卷名前缀。已有 Compose 部署切换新项目名时，先使用 `docker compose -p tian-ai-agent --env-file .env -f docs/docker/compose.yml down` 停止旧项目（不要使用 `-v`），再启动新配置，避免旧服务占用端口。

在后端根目录的 `.env` 中设置 `MYSQL_PASSWORD`，再执行 `docker compose --env-file .env -f docs/docker/compose.yml up -d --wait mysql` 启动 MySQL 8.0.33。容器首次初始化 `mysql_workspace_8033_data` 卷时，会创建 `MYSQL_DATABASE` 指定的数据库并执行 `tian_ai_agent.sql`。默认库名为 `tian_ai_agent`，宿主机端口通过 `MYSQL_PORT` 设置，默认是 `13306`。

已有工作台数据库运行在宿主机时，在 `.env` 中将 `WORKSPACE_MYSQL_PORT` 设为该实例的端口，例如 `3306`。此配置只影响后端连接，Compose 仍使用 `MYSQL_PORT` 发布容器端口。

## 启用工作台 MySQL 持久化

[`tian_ai_agent.sql`](tian_ai_agent.sql) 是完整的 MySQL 初始化脚本，包含会话、消息、个人模型配置、运行审计、用户画像和会话摘要表。可在选中目标库后手动执行整份脚本。

容器首次初始化数据卷时会创建目标库并设置 `root` 密码。已有数据卷的密码需在 MySQL 内修改，再同步 `.env`。后端启动时会执行建表脚本，并尝试导入可读取的旧会话历史。MySQL 连接或鉴权失败时，启动会报错。IDEA 中的 `local` 活动配置额外启用长期记忆，默认写入 SQLite。

后端在宿主机运行时，`MYSQL_ROOT_HOST` 使用 Docker 网关的具体 IP。可以用 `docker network inspect tian-agent-harness_default` 查看网关。已有数据卷需在 MySQL 中为该来源配置 `root` 登录权限。

迁移已有实例时，停止向源库写入，用 `mysqldump` 导出 `tian_ai_agent`，恢复到容器中的空库，核对表和行数后再启动后端。迁移时保留后端数据目录中的 `model-settings/storage.key`，以继续读取已加密的配置。

工作台的 MySQL 连接独立于文档知识库的 `spring.datasource`。

## 会话和消息历史

将本地配置中的 JDBC URL 指向实际数据库。初始化脚本可重复执行。

升级前先停止使用旧表名的后端实例。首次启动新版后端时，初始化脚本会用一条 `RENAME TABLE` 将 `agent_conversation` 和 `agent_conversation_message` 原地改为 `agent_session` 和 `agent_session_message`，保留数据和外键。也可以在目标库中手动运行初始化脚本。旧表与新表并存时，MySQL 会拒绝覆盖，需先核对两套表的数据。

- `agent_session` 保存会话标题、所有者、会话类型、检索范围和更新时间。`memory_space` 对应当前的 `medical-agent`、`medical-advisor` 和 `medical-rag`。`storage_id` 沿用 `ConversationScope` 生成的带作用域会话 ID。`scope_id` 存知识库 ID，无知识库的工作台会话用 `general`，旧接口的无空间会话用空字符串。
- `agent_session_message` 按自增 ID 保留会话内的消息顺序。`role` 和 `content` 保存消息角色和正文，`tool_calls` 和 `tool_responses` 保留工具调用 ID、参数和返回值，便于还原 ReAct 上下文。删除会话行会级联删除该会话的消息。
- 后端用访问令牌和已校验的会话范围生成存储 ID。首条用户消息会创建会话，ReAct 用户消息先于模型生成提交，工具记录和回答随执行追加。每次追加与会话时间更新处于同一事务。历史接口读取完整历史，模型上下文按 `agent.memory.max-messages` 读取最近消息。

开启 `import-legacy-history` 时，`agent.memory.backend` 指定旧历史来自 Redis 还是本地文件。后端启动会导入仍可读取的旧会话和消息，已入库的会话会跳过。切换存储时请让新后端连接原 Redis 或原文件数据目录。删除会话会清理旧存储中的对应历史，并由 MySQL 外键清理消息。只有 MySQL 数据的新环境可关闭 `import-legacy-history`。

## 用户模型配置

`agent_model_settings` 按访问令牌解析出的 `owner_id` 记录配置归属。`agent_model_provider` 保存提供商标识、协议、Base URL、模型名、启用状态、优先级和同优先级的配置顺序。API Key 以 AES-GCM 密文写入 `api_key_ciphertext`。读取页面时仅返回密钥是否已设置。

首次启用时，已有的 `model-settings/providers.enc` 会按账号导入。MySQL 会保留清空过配置的账号记录，避免重启后再次导入旧配置。迁移或备份时，一并保留数据目录下的 `model-settings/storage.key`。运行中的路由仍在本实例维护，因此这套配置适用于单实例部署。

## 个人 MCP 服务

`agent_mcp_server` 按账号保存远程 Streamable HTTP 端点、启用状态和获准调用的工具定义。可选的 Bearer Token 使用存储密钥加密，页面只显示是否已保存。

先将可信 MCP 服务的来源加入 `agent.mcp.allowed-origins` 并重启后端。例如来源填写 `https://tools.example.com`，页面端点填写 `https://tools.example.com/mcp`。在「MCP 设置」导入服务，保存时会发现并注册工具。也可先预览并勾选所需工具。启用的工具会加入该账号的通用 Agent 问答和工作流，并通过工具网关审计。删除配置会撤销对应的工具。

## Skill 目录与 Prompt 模板

Skill 内容保存在后端 `agent.skills.directory` 指定的目录，默认 `<TIAN_DATA_DIR 或启动目录/tmp>/skills`，可通过 `TIAN_SKILLS_DIR` 覆盖。目录不在桌面客户端，也不在用户工作区；部署时应挂载持久数据卷。

```text
skills/<owner_id>/<32位 skill_id>/
  SKILL.md
  references/
  scripts/
  assets/
```

`SKILL.md` 是内容及元数据的唯一来源，包含 YAML frontmatter（name、description、enabled）和 Markdown 正文。前端原有 Skill 创建、编辑、启停、删除接口保持不变。编辑正文使用同目录临时文件加原子替换，保留配套目录。删除会将整个 Skill 移到 `skills/.trash/<owner_id>/`，再移除索引，便于找回资源。

`agent_skill` 只保存账号、ID、名称、简介、相对目录、启用状态、SHA-256 和更新时间，不保存正文。目录清单访问会同步索引，直接修改 SKILL.md 后无需重启；账号之间独立隔离。关闭 MySQL 时使用相同目录格式，不依赖数据库索引。匹配只把名称、简介交给模型，选中后注入正文；模型可使用 listSkillResources、readSkillResource 按需读取配套 UTF-8 文本，每次不超过 128 KiB。脚本不会因位于 scripts 中就自动运行；需要执行时仍通过工作区审批和沙箱。

升级前停止旧后端写入并备份数据库和整个数据目录。新版启动时，先将 agent_preset 中 SKILL 记录转换为目录并校验，再写入 agent_skill 索引；原始记录备份到 skills/.migration-backup 后，才按原值条件删除旧 Skill 行。文件模式的旧 agent-presets/<owner_id>/SKILL/*.json 会改为 *.json.migrated 留存。迁移可重复执行，遇到同 ID 内容冲突时停止并保留两份内容。Prompt 模板继续保存在 agent_preset（或原 JSON 存储），不参与迁移。

备份、恢复必须同时包含数据库与 Skill 根目录，不能只备份索引。当前同一进程内串行修改；多实例部署需共享目录并确保单写者。

## 运行审计

`agent_run` 保存账号、运行状态和汇总用量，`agent_request_log` 按运行 ID 和事件序号保存阶段、工具和模型调用记录。通过 `kind = 'MODEL'` 可筛选模型调用，包括厂商、模型、耗时、Token 和失败原因码。一次运行结束后，摘要和事件在同一事务内写入。

模型审计新增 cached_input_tokens（缓存读取 Token）、cache_eligible_input_tokens（已提供缓存用量的输入 Token）和 model_elapsed_ms（模型请求耗时）。运行命中率为累计缓存读取 Token / 累计可统计输入 Token，不对各请求百分比取简单平均；服务商未提供的字段保存 NULL，旧记录不回填成 0。速度为输出 Token / 模型请求累计秒数，包含首 Token 等待，不含工作区工具时间；并发调用按各模型耗时之和统计平均吞吐。

原始 HTTP 和 SSE 用量在 SDK 解析前采集，支持 OpenAI cached_tokens、DeepSeek prompt_cache_hit_tokens、Anthropic cache_read_input_tokens。Anthropic 的输入总量包含普通输入、缓存读取和缓存写入，缓存写入不算命中。用量通过 usage SSE 事件更新桌面输入框；流式中间 Token 使用本地 tokenizer 估算并标记“约”，收到服务端用量后替换。估算数据不写入计费审计。若服务商或 CLI 没有返回用量，则展示“未提供”。MySQL 启动迁移以可空字段扩展现有表，ClickHouse 同样补齐字段，文件审计保持旧记录可读。

旧库中存在 `agent_run_event` 且新表尚未创建时，启动脚本会原地改名。启用 MySQL 后，启动时也会按运行 ID 导入数据目录下 `agent-runs` 中可读取的旧 JSON，已入库的运行会跳过。运行日志页面通过原有接口按账号查询。

## 用户画像与跨会话记忆

`agent_account_profile` 按账号保存用户明确表达的背景和偏好。保留 facts_json、preferences_json 作为唯一写入来源，增加 22 个虚拟生成字段，已有 JSON 数据无需复制即可查询：职业、行业、教育背景、工作年限、技术栈、专业方向、学习目标、项目目标、当前项目、工作场景、兴趣、角色、技术水平，以及语言、回答风格、详细程度、示例偏好、技术偏好、输出格式、代码风格、时区和框架偏好。

画像随达到阈值的会话压缩异步提取，不会每轮额外调用模型，也不会根据提问推测用户身份。提取和上下文注入共用字段白名单，历史 JSON 中的其他字段保留但不注入。删除单个会话保留账号画像。

设置 `agent.memory.long-term.enabled: true` 后，压缩摘要写入 `doc-mcp.milvus.memory-collection-name` 指定的集合。召回按账号、会话类型和知识库范围过滤。文档索引可以继续使用 SQLite，本功能使用独立的 Milvus 记忆集合。需要配置 Milvus 的 URI、数据库及适用的凭证。

`agent_memory_summary` 按 memory_key 保存当前会话的持久化摘要，供同会话直接恢复，未启用 Milvus 时也会读写。memory_key 沿用历史复合作用域键，包含会话类型和带账号、空间的会话 ID；它不是单独的账号 ID。跨会话相关性检索仍由 Milvus 提供。

升级前停止旧版后端写入并备份数据库，同时保留 model-settings/storage.key。启动脚本原地将 agent_long_term_memory 改名为 agent_memory_summary，将 owner_id 改为 memory_key，完整保留记录；启动迁移校验并转换 facts_json 为 JSON，为已有画像表补齐生成字段。初始化及迁移可重复执行。若新旧摘要表并存或旧记录含无效 JSON，迁移报错并保留原始数据，需要人工核对后再继续。MySQL DDL 会隐式提交，失败后应修复并重试，不能依赖事务自动回滚。

仍在使用的 agent_model_settings、agent_model_provider、agent_preset、会话、MCP、工具凭证和运行审计表均保留；只移除完成原地迁移的旧表名，不清空业务数据。
