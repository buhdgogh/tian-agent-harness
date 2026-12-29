# Tian Agent Harness 桌面版 · Java

分支 `java-develop`。本版本由 Windows Tauri 客户端和 Java 21 / Spring Boot 后端组成。

- `tian-agent-harness-client/`：Tauri 2、Rust、Vue 和 SQLx 桌面端。
- `tian-agent-harness-backend/`：Java 后端、知识库、Agent、模型与数据库配置。

## 启动 Java 后端

需要 JDK 21、Maven 和 Docker Compose。从仓库根目录在 PowerShell 中执行：

~~~powershell
cd tian-agent-harness-backend
if (!(Test-Path .env)) { Copy-Item docs/docker/.env.example .env }
~~~

在 `.env` 中设置本地数据库密码和后端访问令牌，变量名及管理员设置见 [Java 后端说明](tian-agent-harness-backend/README.md)。

~~~powershell
docker compose --env-file .env -f docs/docker/compose.yml up -d
mvn -pl tian-agent-harness-app -am package -DskipTests
java -jar tian-agent-harness-app/target/tian-agent-harness-backend.jar
~~~

默认服务地址为 `http://127.0.0.1:8123/api/`，健康检查为 `GET /api/health`。

## 启动 Windows 桌面端

需要 Node.js 20.19+ 或 22.12+、Rust MSVC、Windows C++ Build Tools 和 WebView2。在仓库根目录打开另一个 PowerShell：

~~~powershell
cd tian-agent-harness-client
npm ci
npm run tauri dev
~~~

在「设置 → 服务连接」填写后端地址 `http://127.0.0.1:8123/api/` 和相同的访问令牌。桌面工作区通过 Windows AppContainer 执行命令。已有桌面端保存的连接配置优先，切换版本后请核对服务地址。

运行 `npm run tauri build -- --bundles nsis` 生成 Windows x64 安装包，产物位于 `src-tauri/target/release/bundle/nsis/`。 [桌面端说明](tian-agent-harness-client/README.md)
