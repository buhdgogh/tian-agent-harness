# Ragas 评测

使用 Python 3.12，从 `tian-agent-harness-eval` 目录运行。在已有知识库空间导入 [两份样本文档](../fixtures/)，等待索引完成。三条问题沿用 [检索样本](../tests/rag.json)，文件名是样本的文档标签，同一文档的多个 Chunk 按一个文档计算。

```powershell
python -m venv .venv-ragas
.\.venv-ragas\Scripts\python.exe -m pip install -r ragas/requirements.txt

$env:TIAN_EVAL_BASE_URL = 'http://127.0.0.1:18080/api'
$env:TIAN_EVAL_TOKEN = Read-Host '工作台访问令牌' -MaskInput
$env:TIAN_EVAL_SPACE_ID = Read-Host '评测知识库空间 ID'
.\.venv-ragas\Scripts\python.exe -X utf8 ragas/run.py --html results/ragas.html
```

- Java 后端使用 `8123`，Python 后端使用 `18080`。可通过 `--base-url` 或 `TIAN_EVAL_BASE_URL` 切换。
- 默认通过真实检索接口取得 Top 5 结果，由 Ragas 计算文档精确率和召回率。可通过 `--top-k` 修改结果数，通过 `--min-recall` 修改通过门槛（默认 `1.0`）。默认模式只调用知识库检索接口。
- 启用 `--judge-model 模型名` 后，额外请求知识库回答，并用 Ragas Faithfulness 判断回答能否由这次回答实际返回的证据支撑。需要设置 `TIAN_EVAL_JUDGE_API_KEY`，以及可选的 `TIAN_EVAL_JUDGE_BASE_URL`（默认 OpenAI 的 `/v1` 接口）。裁判接口需支持结构化返回。该模式会把样本问题、回答和证据发给配置的裁判服务。通过门槛可用 `--min-faithfulness` 修改（默认 `0.8`）。
- 终端输出 JSON，`--html` 可生成离线报告。任一用例失败时退出码为 1。

[Ragas 指标文档](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/)
