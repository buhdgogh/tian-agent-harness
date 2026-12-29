# 评测目录开发指南

如果本机仓库根目录有 `AGENTS.md`，同时遵循其中的通用约定。在当前目录运行评测，安装及配置详见 [README](README.md)。

## 项目结构与入口

| 路径 | 职责 |
| --- | --- |
| `evaluate.py` | Python 标准库 HTTP 评测，共用的 HTTP 客户端、SSE 解析和 HTML 渲染。 |
| `overview.py`、`report.html` | 归档各套结果、生成根目录总览 `index.html`、渲染单轮详情。 |
| `ragas/` | 知识库文档召回与精确率评分，可选 Faithfulness。 |
| `deepeval/` | Agent 精确文本、JSON 和模型 Trace 评测。 |
| `promptfoo/` | 独立配置、Provider、专用用例和归档入口。 |
| `tests/rag.json`、`fixtures/` | 多个框架共用的 RAG 问题、预期证据和样本文档。 |

## 测试指令

```powershell
python -X utf8 overview.py
python -X utf8 evaluate.py
python -X utf8 ragas/run.py --rag-space $env:TIAN_EVAL_SPACE_ID
python -X utf8 deepeval/run.py
python -X utf8 promptfoo/run.py chat
```

- 总览生成只读已有报告。HTTP、Ragas、DeepEval、Promptfoo 实跑前配置 `TIAN_EVAL_BASE_URL` 和 `TIAN_EVAL_TOKEN`。RAG 用例还需设置 `TIAN_EVAL_SPACE_ID` 并完成样本文档索引，模型问答用例需在测试账号下配置模型。
- Ragas 和 DeepEval 分别使用对应的 `requirements.txt` 和虚拟环境。Promptfoo 的 `chat`、`agent`、`rag` 分别运行对应配置。从 `promptfoo/` 可用 `npx.cmd --yes promptfoo validate config -c promptfooconfig.yaml promptfoo.agent.yaml promptfoo.rag.yaml` 做静态校验。

## 约定与边界

- 各评测入口经 HTTP 访问 Java 或 Python 后端，复用已有客户端和报告渲染逻辑。框架依赖放在专有子目录，保持评测与后端运行环境独立。
- 更新共用样本时同步检查三套 RAG 用例。保持预期事实和文件名一致。检索准确率、回答忠实度与 Agent 执行结果使用各自的断言及指标。
- 将测试结果、框架评分、真实模型评测和夹具验证分别注明。生成报告时保留实际完成时间、用例标识、失败原因及可用的 Trace ID。
- 历史结果由 `overview.py` 写入 `results/history/` 并刷新 `index.html`。保留每轮记录。生成的 HTML、JSON、虚拟环境及真实令牌应留在本地。
- 对外部裁判模型只提交已授权的样本和证据。调试优先使用临时数据、测试账号和可控模型夹具。
