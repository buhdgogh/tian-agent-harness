# Tian Agent Harness 独立评测

## 评测总览

在此目录打开 [index.html](index.html)，可按框架查看评测内容、完成时间、通过率、指标和单轮报告。历史记录保存于 `results/history/`。旧版单文件报告会以文件时间显示。

独立 Python、Ragas 和 DeepEval 每次运行后会自动保存结果并刷新总览。Promptfoo 使用以下入口，按需运行普通对话、Agent 路由或知识库问答。

```powershell
python -X utf8 promptfoo/run.py chat
python -X utf8 promptfoo/run.py agent
python -X utf8 promptfoo/run.py rag
```

如需手动刷新总览，运行 `python -X utf8 overview.py`。此命令只读取本地报告。

## Python HTTP 评测

[evaluate.py](evaluate.py) 使用 Python 3.10+ 标准库，可从独立环境运行。脚本通过 HTTP 连接任一后端。Java 和 Python 服务使用相同的评测入口。

在 `tian-agent-harness-eval` 目录运行。按启动的后端选择端口，Java 默认 `8123`，Python 默认 `18080`。

```powershell
$env:TIAN_EVAL_BASE_URL = 'http://127.0.0.1:18080/api'
$env:TIAN_EVAL_TOKEN = Read-Host '工作台访问令牌' -MaskInput
python -X utf8 evaluate.py --html results/report.html
```

- 默认检查真实 HTTP 健康状态、未认证访问拒绝和认证后的知识库列表。
- 按[知识库用例说明](promptfoo/README.md#知识库用例)导入[两份评测文档](fixtures/)，索引完成后运行 `python -X utf8 evaluate.py --rag-space <空间ID>`。三条检索用例验证精确查找、同义改写和跨文档召回。每个证据同时核对文件名和正文中的预期事实。报告包含 Recall@K 和 MRR@K。
- 使用配置了可用聊天模型的评测账号运行 `python -X utf8 evaluate.py --model-tests`。脚本发起两个独立会话，检查精确响应、JSON 结构、SSE 完成事件和同一运行的模型 Trace。可通过 `--model-id` 固定模型。
- 标准输出为 JSON，任一用例失败时退出码为 1。模型用例会调用该账号配置的模型并产生会话。检索评测读取已索引的空间。
- 传入 `--html results/report.html` 同时导出单文件报告。用浏览器打开即可查看通过率、耗时分布、Recall/MRR、命中文档排名和失败原因。没有运行检索用例时，页面省略检索指标。

## 独立框架评测

| 框架 | 评测内容 | 入口 |
| --- | --- | --- |
| Ragas | 知识库文档精确率、召回率，可选用裁判模型计算 Faithfulness | [Ragas 使用说明](ragas/README.md) |
| DeepEval | Agent 精确输出、JSON 结构和字段值，并校验对应模型 Trace | [DeepEval 使用说明](deepeval/README.md) |
| Promptfoo | 普通对话、Agent 路由、带引用的知识库问答 | [Promptfoo 使用说明](promptfoo/README.md) |

Ragas 和 DeepEval 分别安装依赖，可连接 Java 或 Python 后端。两个入口都输出 JSON，也可用 `--html` 导出报告。
