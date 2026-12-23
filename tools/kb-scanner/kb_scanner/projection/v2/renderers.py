from __future__ import annotations

import html
import json

from .models import SchemaV2Report
from .families import render_family_summary
from .multiversion import render_multiversion_summary
from .candidate_usage import render_usage_summary
from .test_content import render_test_content
from ..candidates import category, VIEWS, LABELS
from ..input_scope import render_scope, scope_lines


def render_json(report: SchemaV2Report) -> bytes:
    return b"".join(render_json_chunks(report))


def render_json_chunks(report: SchemaV2Report, pages=None):
    # finding 自包含上下文可能很大；逐项序列化，避免一次复制整份模型为字典。
    payload = report.model_dump(mode="json", exclude_none=True, exclude={"findings"})
    payload["findings"] = report.findings
    encode = lambda value: json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    yield b"{"
    for ordinal, key in enumerate(sorted(payload)):
        if ordinal:
            yield b","
        yield encode(key) + b":"
        if key == "findings":
            yield b"["
            if pages is not None:
                yield from pages.json_chunks()
            else:
                for number, finding in enumerate(report.findings):
                    if number:
                        yield b","
                    yield encode(finding.model_dump(mode="json", exclude_none=True))
            yield b"]"
        else:
            yield encode(payload[key])
    yield b"}\n"


def render_html(report: SchemaV2Report) -> bytes:
    return b"".join(render_html_chunks(report))


def render_html_chunks(report: SchemaV2Report, pages=None, *, version="2"):
    yield (
        f"<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>KB Scanner V{version}</title></head><body>"
        f"<h1>KB Scanner V{version}</h1><p>原始记录 / Raw findings: {report.summary.findings}; "
        f"问题候选 / Candidates: {report.summary.issues}; readiness: {_e(report.summary.readiness)}</p><section>"
    ).encode("utf-8")
    current = None
    if pages is None:
        ordered = sorted(report.findings, key=lambda item: VIEWS.index(category(item.conclusion.model_dump())))
        articles = ((category(item.conclusion.model_dump()), (b"".join(article_chunks(item)),)) for item in ordered)
    else:
        articles = pages.articles()
    for view, chunks in articles:
        if view != current:
            if current is not None:
                yield b'</details>'
            yield (f'<details data-view="{view}"' + (' open' if view == 'CANDIDATES' else '')
                   + f'><summary>{_e(LABELS[view])}</summary>').encode('utf-8')
            current = view
        yield from chunks
    if current is not None:
        yield b'</details>'
    diagnostics = "".join(f"<li>{_e(item.severity)} {_e(item.code)} ({item.count})</li>" for item in report.diagnostics)
    yield (
        f"</section>{render_family_summary(report.extensions)}{render_multiversion_summary(report.extensions)}{render_usage_summary(report.extensions)}<h2>Diagnostics</h2><ul>{diagnostics}</ul></body></html>"
    ).encode("utf-8")


def article_chunks(finding):
    source = finding.fact.primaryLocation
    path = " → ".join(finding.evidenceChain.primaryPath)
    yield (
        f"<article><h2>{_e(finding.conclusion.title)}</h2>"
        f"<p>{_e(source.file)}:{source.span.start.line} · {_e(finding.conclusion.severity)} · {_e(finding.conclusion.status)}</p>"
        f"<p>{_e(finding.conclusion.reason)}</p><p>{_e(finding.conclusion.suggestion)}</p>"
        f"<p>Primary path: {_e(path)}</p><ul>"
    ).encode("utf-8")
    for item in finding.occurrences:
        yield f"<li>{_e(item.location.file)}:{item.location.span.start.line}</li>".encode()
    yield b"</ul><ul>"
    for item in finding.evidenceChain.breaks:
        yield f"<li>{_e(item.stage)}: {_e(item.reasonCode)}</li>".encode()
    yield (f"</ul>{render_usage_summary(finding.fact.extensions)}{render_test_content(finding.fact.extensions)}"
           f"{render_scope(finding.fact.extensions)}</article>").encode()


def render_log(report: SchemaV2Report) -> bytes:
    return b"".join(log_chunks(report))


def finding_line(item):
    return f"finding {item.id} {item.conclusion.status} {item.fact.primaryLocation.file}:{item.fact.primaryLocation.span.start.line}"


def log_chunks(report, pages=None, *, version="2.0"):
    lines = [
        f"schema={version} files={report.summary.files} findings={report.summary.findings} readiness={report.summary.readiness}",
        f"candidates={report.summary.issues} excluded={report.summary.inactiveOrGuarded} hints={report.summary.hints}",
        "scope staticAnalysisOnly=true compiled=false linked=false testsExecuted=false",
    ]
    yield ("\n".join(lines) + "\n").encode()
    if pages is not None:
        yield from pages.log_chunks()
    else:
        for item in report.findings:
            yield (finding_line(item) + "\n").encode()
        for item in report.findings:
            for line in scope_lines(item.fact.extensions):
                yield (line + "\n").encode()
    for item in report.diagnostics:
        yield f"diagnostic {item.severity} {item.code} stage={item.stage} count={item.count} reasons={','.join(item.reasonCodes)}\n".encode()


def _e(value: object) -> str:
    return html.escape(str(value), quote=True)
