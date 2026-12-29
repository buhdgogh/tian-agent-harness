# Tian Agent Harness 工作台 桌面端

桌面端使用 Tauri 2、Rust、Vue 3、TypeScript、Vite、Pinia 和 Vue Router。Vue 通过 Tauri command 请求 Rust 执行操作。Rust 使用 Windows AppContainer 与 Job Object 执行原生命令，使用 HTTP 调用独立运行的 Spring Boot 服务。代码执行不再依赖 Docker。

## 环境和启动

- Node.js 20.19+ 或 22.12+、npm、Rust stable。Windows 上需安装 MSVC C++ Build Tools 和 WebView2 Runtime。[Tauri 环境要求](https://v2.tauri.app/start/prerequisites/)
- 原生执行引擎支持 Windows 10/11；无需 Docker Desktop。Python、Node 等语言使用本机已安装运行时，命令采用 Windows cmd 语法。
- Java Spring Boot 由用户或系统独立启动。桌面端默认检查 `http://127.0.0.1:8080/api/health`，要求 HTTP 200 且正文为 `ok`。本仓库的 Spring Boot 默认端口是 `8123`。

在 `tian-agent-harness-client` 根目录执行：

```powershell
npm ci
$env:TIAN_JAVA_PORT = '8123'    # 按实际 Java 服务端口填写
npm run tauri dev
```

在「配置中心 → 访问配置」填写 Spring Boot 服务的 HTTP/HTTPS URL 和访问令牌，例如 `http://192.168.1.10:8123`、`https://agent.example.com/api` 或 `https://example.com/gateway/api`。末尾未包含 `/api` 时自动补齐；支持域名、IPv4/IPv6、端口和反向代理路径。配置保存在本机，重启自动恢复。未保存配置时，可使用 `TIAN_JAVA_URL`（优先）或旧的 `TIAN_JAVA_PORT`，令牌由 `TIAN_JAVA_TOKEN` 提供。模型 API Key、MCP Token 和工具凭据由 Java 服务管理。Java 服务状态页可手动重试探测。

将后端部署到公网后，可将 EXE 分发给其他 Windows 用户；在访问配置中填写该后端 URL 和 `agent.access.admin-token` 即可连接。远程桌面工作区接口要求管理员令牌、桌面请求标识且不接受浏览器 Origin。模型调用在服务端进行，工作区文件操作和 AppContainer 命令执行在使用 EXE 的用户电脑上完成。

`npm run build` 检查前端类型并生成生产资源。以下命令可生成独立桌面可执行文件。Windows 产物位于 `src-tauri/target/release/tian-agent-harness-desktop.exe`：

```powershell
npm run tauri build -- --no-bundle
```

## 桌面数据存储

默认使用 SQLx 和 SQLite。数据库位于 Tauri 的应用数据目录 `com.tianaiagent.desktop/workbench.sqlite3`，Windows 上通常为 `%APPDATA%\com.tianaiagent.desktop\workbench.sqlite3`。重启后恢复会话、历史消息、执行回执和已授权的本地工作区。原生工作区会话按需重建。

使用 MySQL 时，先创建供桌面端使用的数据库，再在启动桌面应用的 PowerShell 中设置连接地址。账号需要该库的建表及读写权限，密码中的 URL 保留字符需要百分号编码。

```powershell
$env:TIAN_DESKTOP_MYSQL_URL = 'mysql://USER:PASSWORD@127.0.0.1:13306/tian_agent_desktop'
npm run tauri dev
```

也可在同一个 PowerShell 中启动发布版 EXE。配置了 MySQL 后，会话和消息写入 MySQL；连接失败时会提示重试。切换会话数据库不会迁移已有数据。本机 SQLite 始终保存目录授权和 Java 访问配置，防止远程数据库中的路径被当作本机访问授权。Windows 上 Java 访问配置由当前用户的 DPAPI 保护，其他平台将其保存在当前用户私有的应用数据目录。会话按本机安装和 Java 访问身份区分，切回原连接配置时可看到对应历史。

### 与 Web 共享会话

Agent 问答显示通用范围的共享历史，知识库问答显示知识库范围的共享历史。使用与 Web 相同的 Java 服务和账号，点击「同步历史」，再选择「共享」会话打开或续聊。普通问答由 Java 保存到原会话，Web 重新打开即可看到；桌面 SQLx 缓存会话列表和已打开的消息，Java 离线时仍可查看已缓存内容。共享会话的删除会同步到 Java。

本机文件操作、命令、回执、工作区路径和目录授权保存在桌面端。同一共享会话叠加的本机执行结果仅在本机显示。

## 工作区和 Agent

点击「新建会话」后即可输入消息，也可以先从输入框旁选择工作目录。未选目录时，新会话生成的文件保存在桌面应用数据目录的 `runtime/agent-files/<访问配置标识>/<会话 ID>`。已有默认工作区继续使用原目录。

1. 在「Agent 问答」或「工作区」选择本地目录即可使用。无需手动启动沙箱；每条 Shell 命令都会自动创建新的 AppContainer 受限进程。
2. 文件树和文件工具仅访问授权目录。禁止 .git、.codex、.env、凭据目录、设备路径、ADS 与链接路径。编辑文件会修改本地原项目。
3. Shell 命令与文件工具直接共享同一个授权目录。前一次文件工具写入的内容会保留，后续命令可读取这些内容。命令的项目目录权限为只读。每条命令的进程、环境变量、临时目录与 AppContainer 身份均为全新，不复用常驻 Shell。
4. 每次命令创建随机 AppContainer Profile，以零网络能力启动进程，使用 Job Object 限制 512 MiB 作业内存、25% CPU 和 64 个进程。进程先挂起创建、加入 Job、核验 AppContainer 令牌，再恢复运行；没有普通进程或 Docker 降级路径。
5. 命令结束、取消或超时后，清理本条命令的进程树、临时目录、Profile 和工作区临时权限，不删除工作区文件。应用正常退出会取消本实例的所有在执行命令。

| 输入 | 操作 |
| --- | --- |
| /ls 或 /ls docs | 列出工作区目录 |
| /read docs/notes.txt | 读取普通文件 |
| 第一行 /write docs/notes.txt，下一行输入正文 | 写入文件，父目录须已存在 |
| /exec echo hello | 选择「完全权限」并确认后，在新的 AppContainer 受限进程中运行 Windows cmd 命令 |

普通问题仍由 Java Agent 回答。工作区任务按需调用勘查、修改、测试、复核角色，也可指定角色与顺序。文件片段、相对路径和测试输出会通过 Java 发送给配置的模型。

同一 Windows 登录会话中，工作区文件写入与沙箱命令共用磁盘卷互斥锁，包含指向同一目录或嵌套目录的不同聊天会话。写入遇到占用时会返回 `WORKSPACE_BUSY`。修改已读取的文件时会校验当前内容和本会话读取的版本，遇到版本变化、原文无法唯一匹配或新建文件同名时会返回 `FILE_CONFLICT`。重新读取文件后可以基于最新内容提交修改。

普通命令时限 20 秒，Agent 测试命令时限 90 秒；每个输出流最多展示 64 KiB，超过后继续排空以避免管道死锁。文件编辑上限为 64 KiB UTF-8 文本。

工作区不再复制，node_modules、target 等文件可跨命令保留。每条命令只为随机 AppContainer SID 临时授权工作区，结束后精确撤销该 SID，不替换整份用户 ACL；同一磁盘上的命令通过 Windows 命名 Mutex 串行化，以避免嵌套工作区的权限变更互相影响。敏感路径隔离父目录的可写继承权限，.git/.codex 只读，凭据目录与 .env 不授予访问。已有链接/junction 会明确报错，避免授权传播到工作区之外。所需本机运行时仍复制到独立只读目录，不修改工具安装目录 ACL；运行时副本上限为 20000 个文件、128 MiB，Python 默认携带标准库而不复制全局 site-packages。

Windows 实现直接调用 CreateAppContainerProfile、SECURITY_CAPABILITIES、CreateProcessW 和 Job API，控制挂起启动及句柄生命周期。

### 审阅和撤销本次执行

- Java 和 Python 后端沿用同一工作区工具协议。Rust 弹出原生确认，展示即将修改或删除的文件路径，或者完整的待执行命令。命令在只读项目目录中运行，依赖写入项目目录的构建步骤会受限。
- Agent 回复展示本次执行的逐文件 Diff，以及测试的命令、退出码、标准输出和错误输出。写入前后的文本快照保存在本机应用数据目录。默认支持最多 32 个文件，每个文件不超过 64 KiB。
- 「撤销本次改动」按本次执行的文件记录恢复，并在恢复前检查当前内容。如果用户或其他任务已经改过其中的文件，界面会提示冲突。撤销通过 Rust 直接恢复文件，对工作区原有的未提交内容有效。

Agent 写入或删除文件后，对应回复会自动显示「本次文件改动」。可逐个展开文件查看新增行和删除行，新建的未跟踪文件也会显示。差异的基准是本次任务写入之前的文件内容。

## 离线、日志和故障排查

| 现象 | 检查方法 |
| --- | --- |
| Java 不可用 | 显式本地文件/命令操作仍可使用；模型问答需要恢复 Java |
| Java 返回 401 或 403 | 检查访问令牌和账号权限 |
| 原生沙箱不可用 | 在工作区点击「检测原生沙箱」，查看 AppContainer 创建或实际执行自检错误 |
| 部分 cmd 内置文件管理命令返回拒绝访问 | AppContainer 对部分 Windows API 有兼容性限制；文件遍历使用工作区文件树，修改和删除可使用 Python/Node 文件 API，不转到宿主机绕过隔离 |
| 找不到 Python / Node | 确认桌面端启动时 PATH 中存在真实 python.exe / node.exe，WindowsApps 执行别名不作为运行时 |
| 运行时过大 | 运行时副本存在 20000 文件、128 MiB 上限；工作区文件本身不再受复制上限影响 |
| 仍显示 Docker 状态 | 关闭旧 EXE，重新运行本次构建的 EXE；Vite 热更新不会替换旧 Rust 进程 |

## 工作区授权与任务恢复

- 在会话中点击「继续本轮任务」可从原检查点恢复，沿用原账号、设备、模型设置和工作区。已有持久化回执的操作会被跳过。
- 对于缺少回执的命令，先核对实际结果。若确需再执行，点击「重新授权并重试命令」，然后在沙箱授权框中确认。跨工作区恢复时会再次请求目标目录授权。
- 跨工作区确认窗口显示读写范围及命令权限，授权仅本轮有效。命令确认窗口显示实际命令和工作目录，每次授权仅供当前操作使用。两类确认都需要在 40 秒内完成。

本机诊断记录授权结果、执行结果和耗时，运行日志保留 Trace ID。为兼容已有诊断数据，部分序列化审计字段仍称 containerId，其值现在是原生会话 ID，不代表 Docker 容器。

Tauri 只向主窗口暴露固定的业务 Command，未注册 Shell 插件。Vue 无法通过插件直接启动宿主机 Shell，所有执行统一经过 Rust 的原生执行器。

## 验证与构建

在项目根目录运行：

~~~powershell
npm run build
cargo test --manifest-path src-tauri/Cargo.toml -- --test-threads=1
npm run tauri build -- --no-bundle
~~~

原生集成测试实际创建 AppContainer，检查命令输出、宿主机文件访问拒绝、跨命令文件延续、全新进程身份、元数据写保护、临时 ACL 清理、网络隔离、取消与超时，以及本机 Python/Node 执行。数据库持久化测试仍可按需要单独运行。
