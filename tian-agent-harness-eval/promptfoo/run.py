"""Run one Promptfoo suite and register its results in the overview."""
import argparse
import json
import math
import os
import shutil
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

DIRECTORY = Path(__file__).resolve().parent
sys.path.insert(0, str(DIRECTORY.parent))

from evaluate import render_html
from overview import archive

CONFIGS = {
    "chat": ("promptfooconfig.yaml", "普通对话"),
    "agent": ("promptfoo.agent.yaml", "Agent 路由"),
    "rag": ("promptfoo.rag.yaml", "知识库问答"),
}


def read_report(path, title):
    result = json.loads(path.read_text(encoding="utf-8"))["results"]
    rows = []
    for index, row in enumerate(result["results"], start=1):
        test = row.get("testCase") or {}
        variables = row.get("vars") or test.get("vars") or {}
        grading = row.get("gradingResult") or {}
        reason = row.get("error") or (row.get("response") or {}).get("error") or grading.get("reason")
        passed = row.get("success") is True
        latency = row.get("latencyMs")
        scores = {name: score for name, score in (row.get("namedScores") or {}).items()
                  if isinstance(score, (int, float)) and math.isfinite(score)}
        item = {
            "case": str(test.get("description") or variables.get("caseId") or f"用例 {index}"),
            "passed": passed,
            "elapsedMs": round(latency) if isinstance(latency, (int, float)) and math.isfinite(latency) and latency >= 0 else 0,
            "scores": scores,
        }
        if not passed and reason:
            item["reason"] = str(reason)
        rows.append(item)
    scores = {}
    for row in rows:
        for name, score in row["scores"].items():
            scores.setdefault(name, []).append(score)
    return {
        "suite": "Promptfoo · " + title,
        "total": len(rows),
        "passed": sum(row["passed"] for row in rows),
        "cases": rows,
        "scores": {key: {"mean": sum(values) / len(values), "scored": len(values)}
                   for key, values in scores.items()},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", choices=CONFIGS)
    args = parser.parse_args()
    cli = shutil.which("npx.cmd" if os.name == "nt" else "npx")
    if cli is None:
        parser.error("请安装 Node.js 和 npm")
    config, title = CONFIGS[args.suite]
    try:
        with TemporaryDirectory(prefix="tian-promptfoo-") as directory:
            output = Path(directory) / "result.json"
            result = subprocess.run([cli, "--yes", "promptfoo", "eval", "-c", config,
                                     "--no-cache", "--max-concurrency", "1", "-o", str(output)],
                                    cwd=DIRECTORY)
            if not output.is_file():
                return result.returncode or 1
            report = read_report(output, title)
        print(f"本轮报告 {archive('promptfoo', report, render_html(report))}")
        return result.returncode or int(report["passed"] != report["total"] or not report["total"])
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f"无法归档 Promptfoo 结果：{error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
