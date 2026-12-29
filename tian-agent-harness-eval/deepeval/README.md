# DeepEval 评测

使用 Python 3.12，从 `tian-agent-harness-eval` 目录运行。先在被测后端的评测账号下配置可用的聊天模型。

```powershell
python -m venv .venv-deepeval
.\.venv-deepeval\Scripts\python.exe -m pip install -r deepeval/requirements.txt

$env:TIAN_EVAL_BASE_URL = 'http://127.0.0.1:18080/api'
$env:TIAN_EVAL_TOKEN = Read-Host '工作台访问令牌' -MaskInput
.\.venv-deepeval\Scripts\python.exe -X utf8 deepeval/run.py --html results/deepeval.html
```

Java 后端使用 `8123`，Python 后端使用 `18080`。可通过 `--model-id` 指定工作台里已配置的模型提供方 ID。

脚本通过 SSE 发起两轮独立 Agent 对话，并校验每轮对应的模型 Trace。

- **精确文本**由 DeepEval 的 Exact Match 指标评分。
- **结构化回复**由 JSON Correctness 检查字段和类型，再用 Exact Match 校验字段值。JSON 键顺序和空白不影响字段值评分。

这两项为确定性指标，评测脚本可直接用后端已配置的模型，无需额外裁判 Key。终端输出 JSON，`--html` 可生成离线报告。任一用例失败时退出码为 1。

[DeepEval 指标文档](https://deepeval.com/docs/metrics-introduction)
