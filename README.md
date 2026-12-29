# Tian Agent Harness 桌面版 · Python

分支 `python-develop`。本版本由 Windows Tauri 客户端和 Python FastAPI 后端组成。

- `tian-agent-harness-client/`：Tauri 2、Rust、Vue 和 SQLx 桌面端。
- `tian-agent-harness-python/`：Python 后端、知识库、Agent、模型配置和接口测试。

## 启动 Python 后端

需要 Python 3.12 或更新版本。在仓库根目录打开 PowerShell：

~~~powershell
cd tian-agent-harness-python
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -e ".[test]"
if (!(Test-Path .env)) { Copy-Item .env.example .env }
~~~

在 `.env` 中设置 `TIAN_ADMIN_TOKEN`，填入至少 24 个可打印 ASCII 字符。然后运行：

~~~powershell
.\.venv\Scripts\python.exe -m uvicorn tian_harness.app:create_app --factory --host 127.0.0.1 --port 18080
~~~

默认使用 SQLite。首次连接后在「设置 → 模型」配置模型。 [Python 后端说明](tian-agent-harness-python/docs/backend.md)

## 启动 Windows 桌面端

需要 Node.js 20.19+ 或 22.12+、Rust MSVC、Windows C++ Build Tools 和 WebView2。在仓库根目录打开另一个 PowerShell：

~~~powershell
cd tian-agent-harness-client
npm ci
npm run tauri dev
~~~

在「设置 → 服务连接」填写后端地址 `http://127.0.0.1:18080/api/` 和相同的访问令牌。桌面工作区通过 Windows AppContainer 执行命令。已有桌面端保存的连接配置优先，切换版本后请核对服务地址。

运行 `npm run tauri build -- --bundles nsis` 生成 Windows x64 安装包，产物位于 `src-tauri/target/release/bundle/nsis/`。 [桌面端说明](tian-agent-harness-client/README.md)
