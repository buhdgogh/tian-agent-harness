"""Evaluate Tian over HTTP with Python's standard library."""
import argparse
import json
import os
import sys
import time
from datetime import datetime
from html import escape
from pathlib import Path
from statistics import median
from string import Template
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import uuid4

from overview import archive


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class EvaluationError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise EvaluationError(message)


def sse_result(payload):
    events, data, kind = [], [], ""
    for line in payload.splitlines() + [""]:
        if line.startswith("event:"):
            kind = line[6:].strip()
        elif line.startswith("data:"):
            data.append(line[5:].removeprefix(" "))
        elif not line:
            if kind and data:
                events.append((kind, json.loads("\n".join(data))))
            data, kind = [], ""
    run_id = next((row.get("runId") for event, row in events if event == "run"), None)
    require(any(event == "done" for event, _ in events), f"SSE 未完成，runId={run_id}")
    require(not any(event == "error" or (event == "done" and row.get("status") == "FAILED")
                    for event, row in events), f"Agent 执行失败，runId={run_id}")
    require(run_id and any(event == "route" for event, _ in events), "SSE 缺少运行标识或路由")
    return run_id, "".join(row["text"] for event, row in events if event == "delta").strip()


class Evaluation:
    def __init__(self, base, token, timeout, model_id):
        self.base, self.token, self.timeout, self.model_id = base, token, timeout, model_id
        self.opener = build_opener(NoRedirect())
        self.results = []

    def request(self, path, payload=None, *, authenticated=True, accept="application/json", expected=(200,)):
        headers = {"Accept": accept}
        if authenticated:
            headers["Authorization"] = f"Bearer {self.token}"
        data = None
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode()
            headers["Content-Type"] = "application/json"
        try:
            with self.opener.open(Request(f"{self.base}/{path}", data=data, headers=headers),
                                  timeout=self.timeout) as response:
                status = response.status
                content = response.read(4_000_001)
                require(len(content) <= 4_000_000, "响应超过 4 MB")
        except HTTPError as error:
            status, content = error.code, b""
            error.close()
        require(status in expected, f"{path} 返回 HTTP {status}，预期 {expected}")
        return content.decode("utf-8")

    def run(self, case, action):
        started = time.monotonic()
        try:
            details = action() or {}
            result = {"case": case, "passed": True, **details}
        except (ValueError, URLError, TimeoutError, KeyError, TypeError) as error:
            result = {"case": case, "passed": False, "reason": str(error)}
        self.results.append({**result, "elapsedMs": round((time.monotonic() - started) * 1000)})

    def health(self):
        result = self.request("health", authenticated=False, accept="text/plain")
        require(result.strip() == "ok", "健康检查没有返回 ok")

    def unauthorized(self):
        self.request("knowledge-base/spaces", authenticated=False, expected=(401, 403))

    def spaces(self):
        rows = json.loads(self.request("knowledge-base/spaces"))
        require(isinstance(rows, list), "空间列表应为数组")
        require(all(isinstance(row, dict) and isinstance(row.get("id"), str) for row in rows),
                "空间列表缺少 ID")
        return {"spaceCount": len(rows)}

    def agent_reply(self, prompt):
        body = {"chatId": "eval-" + uuid4().hex, "message": prompt}
        if self.model_id:
            body["modelProviderId"] = self.model_id
        run_id, answer = sse_result(self.request("ai/dispatch/stream", body, accept="text/event-stream"))
        trace = json.loads(self.request(f"agent-runs/{run_id}"))
        require(trace.get("summary", {}).get("id") == run_id
                and any(row.get("kind") == "MODEL" for row in trace.get("events", [])),
                f"Trace 缺少对应运行或模型事件，runId={run_id}")
        return run_id, answer

    def dispatch(self, prompt, expected, *, as_json=False):
        run_id, answer = self.agent_reply(prompt)
        if as_json:
            try:
                answer = json.dumps(json.loads(answer), sort_keys=True)
                expected = json.dumps(expected, sort_keys=True)
            except ValueError:
                raise EvaluationError(f"回答不是合法 JSON，runId={run_id}") from None
        require(answer == expected, f"未按要求返回内容，runId={run_id}")
        return {"runId": run_id}

    def retrieve_sources(self, question, space_id, top_k):
        result = json.loads(self.request("knowledge-base/retrieve", {
            "spaceId": space_id, "question": question, "topK": top_k,
        }))
        sources = result.get("sources")
        require(isinstance(sources, list) and all(isinstance(row, dict) for row in sources),
                "检索响应缺少有效的 sources")
        return sources

    def retrieve(self, case, space_id, top_k):
        sources = self.retrieve_sources(case["question"], space_id, top_k)
        ranks = {}
        for index, row in enumerate(sources, 1):
            name = row.get("fileName") or row.get("title")
            text = row.get("text") or ""
            for expected in case["expectedEvidence"]:
                if name == expected["fileName"] and expected["fact"] in text:
                    ranks.setdefault(name, index)
        recall = len(ranks) / len(case["expectedEvidence"])
        return {"passed": recall == 1, "recallAtK": recall,
                "reciprocalRank": 1 / min(ranks.values()) if ranks else 0, "matchedRanks": ranks}


def render_html(report):
    cases = report["cases"]
    maximum = max((row["elapsedMs"] for row in cases), default=0)
    durations = [row["elapsedMs"] for row in cases]
    rate = report["passed"] / report["total"] if report["total"] else 0
    rows = []
    retrieval = report.get("retrieval")
    top_k = retrieval["topK"] if retrieval else 0

    for case in cases:
        passed = case["passed"]
        details = []
        if case.get("reason"):
            details.append(f'<p class="failure">{escape(case["reason"])}</p>')
        if case.get("runId"):
            details.append(f'<p>运行 ID <code>{escape(case["runId"])}</code></p>')
        if "spaceCount" in case:
            details.append(f'<p>可见空间 {case["spaceCount"]} 个</p>')
        if "recallAtK" in case:
            details.append(f'<p>Recall@{top_k} {case["recallAtK"]:.2f} · RR {case["reciprocalRank"]:.2f}</p>')
        if "matchedRanks" in case:
            ranks = sorted(case["matchedRanks"].items(), key=lambda item: item[1])
            if ranks:
                files = "".join(f'<li><strong>#{rank}</strong> {escape(name)}</li>' for name, rank in ranks)
                details.append(f'<ul class="ranks">{files}</ul>')
            else:
                details.append('<p>没有命中预期证据。</p>')
        for name, score in case.get("scores", {}).items():
            details.append(f'<p>{escape(name)} <strong>{score:.3f}</strong></p>')
        evidence = "".join(details)
        label = '<span class="status pass">通过</span>' if passed else '<span class="status fail">失败</span>'
        duration = case["elapsedMs"]
        rows.append(f"""<tr>
          <th scope="row">{escape(case["case"])}</th>
          <td>{label}</td>
          <td><div class="duration"><meter min="0" max="{max(1, maximum)}" value="{duration}"
              aria-label="用例耗时，最长 {maximum} 毫秒">{duration} 毫秒</meter><span>{duration} ms</span></div></td>
          <td>{evidence or '<span class="muted">—</span>'}</td>
        </tr>""")

    metrics = ""
    if retrieval:
        count = sum(row["case"].startswith("RAG-") for row in cases)
        metrics = f"""<section class="panel retrieval" aria-labelledby="retrieval-heading">
          <div class="section-heading"><h2 id="retrieval-heading">知识库检索</h2><span>{count} 条样例</span></div>
          <div class="metrics">
            <div><span>平均 Recall@{top_k}</span><strong>{retrieval["meanRecallAtK"]:.3f}</strong>
                <p>每条问题召回的预期证据比例，再对样例取平均。</p></div>
            <div><span>MRR@{top_k}</span><strong>{retrieval["mrrAtK"]:.3f}</strong>
                <p>首个命中证据排名的倒数，再对样例取平均。</p></div>
          </div>
        </section>"""
    score_cards = "".join(
        f'<div><span>{escape(name)}</span><strong>{stats["mean"]:.3f}</strong><p>{stats["scored"]} 条样例有评分</p></div>'
        for name, stats in report.get("scores", {}).items()
    )
    if score_cards:
        metrics += ('<section class="panel" aria-labelledby="score-heading"><div class="section-heading">'
                    '<h2 id="score-heading">框架评分</h2></div><div class="metrics">' + score_cards + '</div></section>')
    template = Template(Path(__file__).with_name("report.html").read_text(encoding="utf-8"))
    return template.substitute(
        suite=escape(report.get("suite", "Tian Agent Harness")),
        timestamp=datetime.now().astimezone().strftime("%Y-%m-%d %H:%M:%S %z"),
        passed=report["passed"], failed=report["total"] - report["passed"], total=report["total"],
        rate=f"{rate:.1%}", rate_value=f"{rate * 100:.1f}",
        median=f"{median(durations):g}" if durations else "—",
        maximum=maximum, metrics=metrics, rows="\n".join(rows),
    )


def add_backend_args(parser, *, model_selection=True):
    parser.add_argument("--base-url", default=os.getenv("TIAN_EVAL_BASE_URL", "http://127.0.0.1:8123/api"))
    if model_selection:
        parser.add_argument("--model-id", default=os.getenv("TIAN_EVAL_MODEL_ID"))
    parser.add_argument("--timeout", type=float, default=90)
    parser.add_argument("--html", type=Path, metavar="PATH", help="同时生成可离线打开的 HTML 报告")


def connect(parser, args):
    base = args.base_url.rstrip("/")
    parts = urlsplit(base)
    if (parts.scheme not in ("http", "https") or not parts.hostname or parts.username is not None
            or parts.password is not None or parts.query or parts.fragment or not parts.path.endswith("/api")):
        parser.error("--base-url 必须是包含 /api 的 HTTP(S) 地址")
    token = os.getenv("TIAN_EVAL_TOKEN", "").strip()
    if not token:
        parser.error("请通过 TIAN_EVAL_TOKEN 提供后端访问令牌")
    if args.timeout <= 0:
        parser.error("--timeout 必须大于 0")
    return Evaluation(base, token, args.timeout, getattr(args, "model_id", None))


def report_results(evaluator, args, suite, retrieval=None, *, group="http"):
    passed = sum(row["passed"] for row in evaluator.results)
    report = {"suite": suite, "passed": passed, "total": len(evaluator.results), "cases": evaluator.results}
    if retrieval:
        report["retrieval"] = retrieval
    scores = {}
    for row in evaluator.results:
        for name, score in row.get("scores", {}).items():
            scores.setdefault(name, []).append(score)
    if scores:
        report["scores"] = {name: {"mean": sum(values) / len(values), "scored": len(values)}
                            for name, values in scores.items()}
    try:
        html = render_html(report)
        if args.html:
            args.html.parent.mkdir(parents=True, exist_ok=True)
            args.html.write_text(html, encoding="utf-8")
        archive(group, report, html, exported=args.html)
    except OSError as error:
        print(f"无法写入评测报告：{error}", file=sys.stderr)
        return 1
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if passed == len(evaluator.results) else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_backend_args(parser)
    parser.add_argument("--model-tests", action="store_true", help="运行真实模型的对话、JSON 和 Trace 评测")
    parser.add_argument("--rag-space", default=os.getenv("TIAN_EVAL_SPACE_ID"), help="已导入两份评测文档的空间 ID")
    parser.add_argument("--top-k", type=int, default=5, choices=range(1, 21), metavar="1..20")
    args = parser.parse_args()
    evaluator = connect(parser, args)
    evaluator.run("API-01 健康检查", evaluator.health)
    evaluator.run("API-02 拒绝未认证访问", evaluator.unauthorized)
    evaluator.run("API-03 认证后读取空间", evaluator.spaces)

    if args.model_tests:
        nonce = "TIAN-" + uuid4().hex[:10]
        evaluator.run("AGENT-01 精确响应与 Trace", lambda: evaluator.dispatch(f"只回复 {nonce}。", nonce))
        evaluator.run("AGENT-02 JSON 结构与 Trace", lambda: evaluator.dispatch(
            '只返回 JSON 对象 {"result":42,"ok":true}，不要 Markdown。', {"result":42, "ok":True}, as_json=True))
    if args.rag_space:
        fixtures = Path(__file__).with_name("tests") / "rag.json"
        for row in json.loads(fixtures.read_text(encoding="utf-8")):
            evaluator.run(row["description"], lambda case=row["vars"]: evaluator.retrieve(case, args.rag_space, args.top_k))

    retrieval = [row for row in evaluator.results if row["case"].startswith("RAG-")]
    metrics = None
    if retrieval:
        metrics = {
            "topK": args.top_k,
            "meanRecallAtK": sum(row.get("recallAtK", 0) for row in retrieval) / len(retrieval),
            "mrrAtK": sum(row.get("reciprocalRank", 0) for row in retrieval) / len(retrieval),
        }
    return report_results(evaluator, args, "Tian Agent Harness", metrics)


if __name__ == "__main__":
    sys.exit(main())
