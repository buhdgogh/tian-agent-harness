"""Score real Tian Agent responses and traces with DeepEval."""
import argparse
import json
import os
import sys
from pathlib import Path
from uuid import uuid4

EVAL_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(EVAL_ROOT))

from evaluate import add_backend_args, connect, report_results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_backend_args(parser)
    args = parser.parse_args()
    backend = connect(parser, args)

    os.environ.setdefault("DEEPEVAL_TELEMETRY_OPT_OUT", "YES")
    try:
        from deepeval.metrics import ExactMatchMetric, JsonCorrectnessMetric
        from deepeval.test_case import LLMTestCase
        from pydantic import BaseModel, ConfigDict
    except ImportError as error:
        parser.exit(2, f"无法导入 DeepEval，请安装 deepeval/requirements.txt（{error}）\n")

    class ResponseSchema(BaseModel):
        model_config = ConfigDict(extra="forbid", strict=True)
        result: int
        ok: bool

    nonce = "TIAN-" + uuid4().hex[:10]
    expected_json = {"result": 42, "ok": True}

    def exact_answer():
        prompt = f"只回复 {nonce}，不要添加标点或 Markdown。"
        run_id, output = backend.agent_reply(prompt)
        metric = ExactMatchMetric()
        metric.measure(LLMTestCase(input=prompt, actual_output=output, expected_output=nonce),
                       _show_indicator=False)
        return {"runId": run_id, "scores": {"Exact Match": metric.score}, "passed": metric.is_successful(),
                **({"reason": "未精确返回指定文本"} if not metric.is_successful() else {})}

    def json_answer():
        prompt = '只返回 JSON 对象 {"result":42,"ok":true}，不要附带解释或 Markdown。'
        run_id, output = backend.agent_reply(prompt)
        schema = JsonCorrectnessMetric(expected_schema=ResponseSchema, include_reason=False,
                                       eval_mode="deterministic", async_mode=False)
        schema.measure(LLMTestCase(input=prompt, actual_output=output), _show_indicator=False)
        details = {"runId": run_id, "scores": {"JSON Correctness": schema.score}}
        if not schema.is_successful():
            return {**details, "passed": False, "reason": "返回内容不符合所需 JSON 结构"}
        try:
            actual = json.dumps(json.loads(output), sort_keys=True)
        except ValueError:
            return {**details, "passed": False, "reason": "实际输出包含 JSON 之外的内容"}
        exact = ExactMatchMetric()
        exact.measure(LLMTestCase(input=prompt, actual_output=actual,
                                  expected_output=json.dumps(expected_json, sort_keys=True)), _show_indicator=False)
        details["scores"]["JSON 字段值精确匹配"] = exact.score
        return {**details, "passed": exact.is_successful(),
                **({"reason": "JSON 字段值与预期不同"} if not exact.is_successful() else {})}

    backend.run("AGENT-01 精确文本与 Trace", exact_answer)
    backend.run("AGENT-02 JSON 结构、字段值与 Trace", json_answer)
    return report_results(backend, args, "Tian · DeepEval", group="deepeval")


if __name__ == "__main__":
    sys.exit(main())
