# Tian Agent Harness Web 版

分支 `web-develop`。本版本由 Vue 3 Web 前端和 Java 21 / Spring Boot 后端组成，提供 Agent 对话、知识库、Wiki 和运行日志。

- `tian-agent-harness-frontend/`：Web 前端。
- `tian-agent-harness-backend/`：Java 后端及数据库、部署配置。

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

## 启动 Web 前端

需要 Node.js 20 或更新版本。在仓库根目录打开新的 PowerShell：

~~~powershell
cd tian-agent-harness-frontend
npm ci
npm run dev
~~~

打开 [Web 工作台](http://localhost:3000)，用右上角的「设置访问令牌」连接后端。Vite 默认将 `/api` 转发至本机 `8123` 端口。

运行 `npm run build` 生成 `dist/`。部署时通过 [Nginx 配置](tian-agent-harness-frontend/nginx.conf) 将 `/api` 转发至 Java 服务，并关闭 SSE 响应缓冲。
