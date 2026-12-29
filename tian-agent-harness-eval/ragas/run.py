"""Score Tian knowledge retrieval with Ragas."""
import argparse
import asyncio
import json
import math
import os
import sys
from pathlib import Path

EVAL_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(EVAL_ROOT))

from evaluate import EvaluationError, add_backend_args, connect, report_results, require


def unit_interval(value):
    number = float(value)
    if not 0 <= number <= 1:
        raise argparse.ArgumentTypeError("请输入 0 到 1 之间的数值")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_backend_args(parser, model_selection=False)
    parser.add_argument("--rag-space", default=os.getenv("TIAN_EVAL_SPACE_ID"), help="已索引评测文档的空间 ID")
    parser.add_argument("--top-k", type=int, choices=range(1, 21), default=5, metavar="1..20")
    parser.add_argument("--min-recall", type=unit_interval, default=1.0)
    parser.add_argument("--judge-model", default=os.getenv("TIAN_EVAL_JUDGE_MODEL"), help="启用 Faithfulness 的裁判模型")
    parser.add_argument("--judge-base-url", default=os.getenv("TIAN_EVAL_JUDGE_BASE_URL") or "https://api.openai.com/v1")
    parser.add_argument("--min-faithfulness", type=unit_interval, default=0.8)
    args = parser.parse_args()
    if not args.rag_space:
        parser.error("请指定 --rag-space 或 TIAN_EVAL_SPACE_ID")
    judge_key = os.getenv("TIAN_EVAL_JUDGE_API_KEY", "").strip()
    if args.judge_model and not judge_key:
        parser.error("启用 Faithfulness 时请配置 TIAN_EVAL_JUDGE_API_KEY")
    backend = connect(parser, args)

    os.environ.setdefault("RAGAS_DO_NOT_TRACK", "true")
    try:
        from ragas import SingleTurnSample
        from ragas.metrics import IDBasedContextPrecision, IDBasedContextRecall
    except ImportError as error:
        parser.exit(2, f"无法导入 Ragas，请安装 ragas/requirements.txt（{error}）\n")

    precision_metric = IDBasedContextPrecision()
    recall_metric = IDBasedContextRecall()
    dataset = json.loads((EVAL_ROOT / "tests/rag.json").read_text(encoding="utf-8"))

    async def score_retrieval(case):
        sources = backend.retrieve_sources(case["question"], args.rag_space, args.top_k)
        ids = [row.get("fileName") or row.get("title") or row.get("documentId") or row.get("docId") for row in sources]
        require(all(isinstance(key, str) and key for key in ids), "检索片段缺少文档标识")
        expected = list(dict.fromkeys(item["fileName"] for item in case["expectedEvidence"]))
        sample = SingleTurnSample(retrieved_context_ids=list(dict.fromkeys(ids)), reference_context_ids=expected)
        precision = await precision_metric.single_turn_ascore(sample) if ids else 0.0
        recall = await recall_metric.single_turn_ascore(sample) if ids else 0.0
        require(math.isfinite(precision) and math.isfinite(recall), "Ragas 未返回有效检索分数")
        ranks = {key: ids.index(key) + 1 for key in expected if key in ids}
        return {"scores": {f"文档精确率@{args.top_k}": precision, f"文档召回率@{args.top_k}": recall},
                "matchedRanks": ranks, "passed": recall >= args.min_recall,
                **({"reason": f"文档召回率低于 {args.min_recall:.2f}"} if recall < args.min_recall else {})}

    async def score_faithfulness(case):
        from openai import AsyncOpenAI
        from ragas.llms import llm_factory
        from ragas.metrics.collections import Faithfulness

        payload = json.loads(backend.request("knowledge-base/query-with-sources", {
            "spaceId": args.rag_space, "question": case["question"], "topK": args.top_k,
        }))
        require(isinstance(payload, dict) and isinstance(payload.get("answer"), str)
                and isinstance(payload.get("sources"), list), "知识库回答缺少 answer 或 sources")
        contexts = [text for row in payload["sources"] if isinstance(row, dict)
                    and isinstance(text := (row.get("text") or row.get("snippet") or row.get("excerpt")), str)
                    and text.strip()]
        require(payload["answer"].strip() and contexts, "没有实际回答或可用于评分的引用证据")
        try:
            async with AsyncOpenAI(api_key=judge_key, base_url=args.judge_base_url, timeout=args.timeout) as client:
                metric = Faithfulness(llm=llm_factory(args.judge_model, client=client))
                result = await metric.ascore(user_input=case["question"], response=payload["answer"],
                                             retrieved_contexts=contexts)
        except Exception as error:
            raise EvaluationError(f"Faithfulness 裁判调用失败（{type(error).__name__}）") from None
        require(math.isfinite(result.value), "Ragas 未返回有效 Faithfulness 分数")
        return {"scores": {"Faithfulness": result.value}, "passed": result.value >= args.min_faithfulness,
                **({"reason": f"Faithfulness 低于 {args.min_faithfulness:.2f}"}
                   if result.value < args.min_faithfulness else {})}

    for row in dataset:
        backend.run(row["description"], lambda row=row: asyncio.run(score_retrieval(row["vars"])))
        if args.judge_model:
            backend.run(row["description"] + " · Faithfulness",
                        lambda row=row: asyncio.run(score_faithfulness(row["vars"])))
    return report_results(backend, args, "Tian · Ragas", group="ragas")


if __name__ == "__main__":
    sys.exit(main())
