"""Archive evaluation runs and build the offline overview."""
import json
from datetime import datetime, timezone
from html import escape
from pathlib import Path
from tempfile import NamedTemporaryFile
from time import sleep
from uuid import uuid4

ROOT = Path(__file__).resolve().parent
SUITES = {
    "http": ("Python HTTP", "健康检查、鉴权、SSE、Trace 和知识库检索"),
    "promptfoo": ("Promptfoo", "普通对话、Agent 路由、知识库回答与引用"),
    "ragas": ("Ragas", "文档精确率、召回率及可选的 Faithfulness"),
    "deepeval": ("DeepEval", "精确文本、JSON 结构与字段值、模型 Trace"),
}
LEGACY = {
    "http": ("report.html", "http.html"),
    "ragas": ("ragas.html", "ragas-judge-smoke.html"),
    "deepeval": ("deepeval.html",),
}


def archive(group, report, html, exported=None):
    now = datetime.now(timezone.utc)
    run = ROOT / "results/history" / f"{now:%Y%m%dT%H%M%S%fZ}-{group}-{uuid4().hex[:8]}"
    run.mkdir(parents=True)
    (run / "report.html").write_text(html, encoding="utf-8")
    manifest = {
        "group": group,
        "finishedAt": now.isoformat(),
        **report,
    }
    if exported is not None:
        exported = exported.resolve()
        if exported.is_relative_to(ROOT):
            manifest["exported"] = exported.relative_to(ROOT).as_posix()
    atomic_write(run / "report.json", json.dumps(manifest, ensure_ascii=False, indent=2))
    refresh()
    return run / "report.html"


def refresh():
    history = ROOT / "results/history"
    paths = set(history.glob("*/report.json"))
    while True:
        atomic_write(ROOT / "index.html", render_overview(paths))
        latest = set(history.glob("*/report.json"))
        if latest == paths:
            return
        paths = latest


def render_overview(paths):
    groups = {key: [] for key in SUITES}
    for metadata in paths:
        detail = metadata.with_name("report.html")
        if not detail.is_file():
            continue
        try:
            row = json.loads(metadata.read_text(encoding="utf-8"))
            if row["group"] in groups:
                finished = datetime.fromisoformat(row["finishedAt"]).astimezone()
                groups[row["group"]].append((finished, row, detail))
        except (OSError, ValueError, KeyError, TypeError):
            # A report may be getting written by another process.
            continue
    exports = {row.get("exported") for entries in groups.values() for _, row, _ in entries}
    for key, names in LEGACY.items():
        for name in names:
            path = ROOT / "results" / name
            if path.is_file() and path.relative_to(ROOT).as_posix() not in exports:
                finished = datetime.fromtimestamp(path.stat().st_mtime).astimezone()
                groups[key].append((finished, {"suite": name, "legacy": True}, path))

    panels = []
    for key, (title, description) in SUITES.items():
        rows = []
        for finished, row, detail in sorted(groups[key], key=lambda item: item[0], reverse=True):
            href = escape(detail.relative_to(ROOT).as_posix())
            timestamp = finished.strftime("%Y-%m-%d %H:%M:%S %z")
            if row.get("legacy"):
                summary = "旧报告 · 时间取自文件"
                metrics = ""
                data_link = ""
            else:
                passed, total = row["passed"], row["total"]
                summary = f"{passed}/{total} 通过 · {passed / total:.1%}" if total else "无已评分用例"
                scores = {name: value["mean"] for name, value in row.get("scores", {}).items()}
                retrieval = row.get("retrieval")
                if retrieval:
                    k = retrieval["topK"]
                    scores.update({f"Recall@{k}": retrieval["meanRecallAtK"], f"MRR@{k}": retrieval["mrrAtK"]})
                metrics = " · ".join(f"{escape(name)} {score:.3f}" for name, score in scores.items())
                data_link = f' <a href="{href.removesuffix(".html")}.json" aria-label="下载此轮 JSON">JSON</a>'
            rows.append(f"""<tr><td><time datetime="{finished.isoformat()}">{timestamp}</time></td>
              <th scope="row">{escape(row["suite"])}</th><td>{summary}</td>
              <td>{metrics or "—"}</td><td><a href="{href}">查看报告</a>{data_link}</td></tr>""")
        table = ('<div class="scroll"><table><thead><tr><th>评测时间</th><th>评测</th><th>结果</th>'
                 '<th>指标</th><th>详情</th></tr></thead><tbody>' + "".join(rows) + '</tbody></table></div>'
                 if rows else "<p>暂无已归档结果。</p>")
        panels.append(f'<section id="{key}"><h2>{title}</h2><p>{description}</p>{table}</section>')
    navigation = "".join(f'<a href="#{key}">{title}</a>' for key, (title, _) in SUITES.items())
    page = f"""<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Tian Agent Harness · 评测总览</title>
<style>
* {{box-sizing:border-box}}
body {{margin:0;background:#f2f6f5;color:#15332f;font:15px/1.6 "Segoe UI","Microsoft YaHei",sans-serif}}
main {{max-width:1200px;margin:auto;padding:clamp(16px,4vw,48px)}}
header {{background:#173c37;color:#fff;border-radius:18px;padding:24px 30px}}
h1,h2,p {{margin:0}} h1 {{font-size:clamp(26px,4vw,38px)}} h2 {{font-size:20px}}
nav {{display:flex;flex-wrap:wrap;gap:14px;margin-top:12px}} nav a {{color:#c2f1de}}
section {{background:#fff;border:1px solid #dae8e3;border-radius:14px;margin-top:14px;padding:20px}}
section p {{color:#516b64;margin-bottom:10px}} a {{color:#17654f}}
.scroll {{overflow:auto}} table {{width:100%;min-width:700px;border-collapse:collapse;text-align:left}}
th,td {{padding:10px;border-bottom:1px solid #e2ebe8;vertical-align:top}} thead {{background:#f3f8f6}}
tbody th {{font-weight:600}} time {{white-space:nowrap}} td:last-child {{white-space:nowrap}}
</style>
<main><header><h1>评测总览</h1><nav aria-label="评测框架">{navigation}</nav></header>{"".join(panels)}</main>
</html>"""
    return page


def atomic_write(path, content):
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, prefix=".overview-", delete=False) as target:
        target.write(content)
    temporary = Path(target.name)
    try:
        for attempt in range(6):
            try:
                temporary.replace(path)
                break
            except PermissionError:
                # Concurrent replacements can briefly lock the destination on Windows.
                if attempt == 5:
                    raise
                sleep(0.02 * (attempt + 1))
    finally:
        temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    refresh()
    print(ROOT / "index.html")
