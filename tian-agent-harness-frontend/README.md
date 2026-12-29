# Tian Agent Harness 工作台 Web 端

基于 Vue 3 + Vite 的 Agent 工作台，支持流式问答、知识库检索、Wiki 图谱、工具配置和运行日志。医疗空间提供循证信息与沟通支持，诊断、审方和急救由专业人员负责。

## 页面

- `/agent` 提供通用 Agent 问答，也可选择知识库进行带来源的问答。旧医疗问答路由继续指向此页。
- `/knowledge-base` 管理文档上传和异步索引，`/wiki` 浏览知识页面和引用图谱。
- `/agent-runs` 查看 Agent 运行日志、Trace 和关联任务。
- `/model-settings`、`/mcp-settings`、`/agent-presets`、`/tool-settings` 管理模型、工具和个人配置。

所有 AI 对话内容均按 Markdown 渲染，并在插入页面前使用 DOMPurify 清洗。健康问题只通过 POST 请求体提交，不会出现在 URL 中；流式请求支持主动停止并保留不完整结果。

## 本地开发

```bash
npm install
npm run dev
```

开发服务器默认运行于 `http://localhost:3000`，并将 `/api` 代理到 `http://127.0.0.1:8123`。可复制 `.env.example` 并通过 `VITE_API_BASE_URL` 覆盖 API 地址。

## 构建

```bash
npm run build
```

Nginx 配置包含适用于 POST SSE 的关闭缓冲与长连接设置。

## Windows 桌面端

Windows 桌面应用的日常开发和打包入口见[独立桌面端 README](../tian-agent-harness-client/README.md)。以下命令适用于本目录中的旧桌面入口。

旧桌面入口共用此处的 Vue 页面和 Java API。启动 Java 后端后，在本目录运行以下命令，Tauri 会启动端口 3000 上的 Vite。若已有 Web 开发服务占用该端口，先停止该实例。

### 调试和打包

~~~powershell
npm run tauri -- dev
npm run tauri -- build --bundles nsis
~~~

桌面前端输出到 dist-desktop，Windows 安装包默认生成在 src-tauri/target/release/bundle/nsis。Web 构建仍输出到 dist。

### 后端连接

首次打开桌面端时，输入管理员提供的后端 API 地址和工作台访问令牌，点击「验证并连接」。连接成功后，可以在「模型设置」保存个人模型和 API Key。后端地址会保留在本机，访问令牌随窗口会话保存。通过右上角「访问配置」可切换后端。

用户必须能够访问所填的 Java 后端。跨网络使用时采用可访问的 HTTPS 地址，例如 `https://agent.example.com/api`。可通过 `.env.desktop.local` 中的 `VITE_DESKTOP_API_BASE_URL` 为安装包预填地址。

## 医疗安全约束

- 任意页面持续展示“不能替代专业诊疗与急救”的安全边界。
- 回复包含“拨打 120”或报告风险级别为 `EMERGENCY` 时，显示不可关闭的红色紧急提示。
- 循证来源展示发布机构、版本、发布日期、适用人群、生效状态和审核状态。
- 未检索到来源时明确提示证据不足，不把回答包装成确定的医疗结论。
- 输入区提醒用户不要提交无关的身份信息。
