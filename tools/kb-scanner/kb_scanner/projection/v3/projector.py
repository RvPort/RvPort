"""从同一冻结快照直接投影 V3，绝不读取或生成中间 V2 制品。"""
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from tempfile import TemporaryDirectory

from ...core import CompletionStatus, Diagnostic, DiagnosticSeverity, StageResult
from ...core.candidate_contract import validate_candidates
from ...intermediate import CURRENT, IntermediateStore, database_errors
from ...source_manifest import SourceManifest
from ...working_set import MemoryBudget, ResourceFailure
from ..publisher import AtomicArtifactPublisher
from ..v2.candidate_usage import CandidateUsageProjection
from ..v2.chain import EvidenceChainBuilder
from ..v2.diagnostics import V2DiagnosticProjector
from ..v2.families import FamilyProjection
from ..v2.index import SnapshotIndex
from ..v2.mapper import V2FindingMapper
from ..v2.models import KnowledgeSourceView, Project, Scan, Scope, Summary, Tool, stable_view_id
from ..v2.multiversion import MultiversionProjection
from ..v2.pages import FindingPages, _json, coalesce
from ..v2.projector import _domain
from ..v2.renderers import render_html_chunks, log_chunks
from ..v2.summary import V2SummaryReducer
from .dictionary import Dictionary, array, compact, view
from .location import LocationProjector, ReferenceValidator


@contextmanager
def _storage():
    existing = CURRENT.get()
    if existing is not None:
        yield existing
    else:
        with TemporaryDirectory() as temp, IntermediateStore(Path(temp), MemoryBudget(2**31)) as store:
            yield store


@dataclass(frozen=True)
class Header:
    scan: Scan
    project: Project
    summary: Summary
    diagnostics: tuple
    extensions: dict


def _extension(value):
    if isinstance(value, dict):
        if "file" in value and "span" in value and "context" in value:
            yield _json(compact(dict(value)))
            return
        yield b"{"
        for number, key in enumerate(sorted(value)):
            if number:
                yield b","
            yield _json(key) + b":"
            yield from _extension(value[key])
        yield b"}"
    elif isinstance(value, (list, tuple)):
        yield b"["
        for number, item in enumerate(value):
            if number:
                yield b","
            yield from _extension(item)
        yield b"]"
    else:
        yield _json(value)


def _diagnostic(item):
    # 保持原字段排序，不为大型聚合诊断再复制整组引用和正文。
    fields = view(item, "refs", "findingIds")
    yield b"{"
    for number, key in enumerate(sorted((*fields, "refs", "findingIds"))):
        if number:
            yield b","
        yield _json(key) + b":"
        if key == "refs":
            yield from array(_json(view(ref)) for ref in item.refs)
        elif key == "findingIds":
            yield from array(map(_json, item.findingIds))
        else:
            yield _json(fields[key])
    yield b"}"


def chunks(header, manifest, definitions, pages):
    scan = view(header.scan)
    scan["sourceManifestSha256"] = manifest.verify()
    yield b'{"schemaVersion":"3.0","scan":' + _json(scan)
    yield b',"project":' + _json(view(header.project))
    yield b',"summary":' + _json(view(header.summary))
    yield b',"files":'
    yield from array(map(_json, manifest.rows()))
    for kind in ("step", "edge"):
        yield b"," + _json(kind + "s") + b":"
        yield from array(definitions.rows(kind))
    yield b',"findings":['
    yield from pages.json_chunks()
    yield b'],"diagnostics":'
    yield b"["
    for index, item in enumerate(header.diagnostics):
        if index:
            yield b","
        yield from _diagnostic(item)
    yield b"]"
    if header.extensions:
        yield b',"extensions":'
        yield from _extension(header.extensions)
    yield b"}\n"


class SchemaV3ReportProjector:
    def __init__(self, publisher=None):
        self.publisher = publisher or AtomicArtifactPublisher()

    def project(self, context, *snapshots):
        try:
            with _storage() as store, database_errors():
                return self._project(store, context, *snapshots)
        except (MemoryError, ResourceFailure):
            raise
        except Exception as exc:
            diagnostic = Diagnostic("projection.v3-failed", "projector", DiagnosticSeverity.ERROR,
                f"位置或证据投影失败 / V3 projection failed ({type(exc).__name__})",
                producer="schema-v3-report-projector", affects_exit_code=True)
            return StageResult(None, CompletionStatus.FAILED, (diagnostic,))

    def _project(self, store, context, workspace, knowledge, frontend, facts, analysis,
                 detections, classifications, assessments, diagnostics):
        validate_candidates(detections, classifications)
        manifest = workspace.source_manifest or SourceManifest(workspace.root, workspace.files)
        locations = LocationProjector(manifest)
        index = SnapshotIndex.build(knowledge, frontend, facts, analysis, detections, classifications, assessments)
        chain = EvidenceChainBuilder(index, knowledge, locations, architecture_family=context.source_arch)
        usage = CandidateUsageProjection(index, locations)
        mapper = V2FindingMapper(index, chain, locations, usage, architecture_family=context.source_arch)
        definitions = Dictionary(store)
        pages = FindingPages(store, mapper.iter_findings(classifications, store=store),
                             validator=ReferenceValidator(manifest), encode=definitions.encode)
        projected = V2DiagnosticProjector(locations).project(tuple(diagnostics))
        summary = V2SummaryReducer(architecture_family=context.source_arch).reduce(
            workspace, pages, assessments, input_complete=not any(d.affects_exit_code for d in diagnostics))
        sources = tuple(KnowledgeSourceView(id=item.source_id,
            kind="curated" if "curated" in item.kind else "collected" if "collected" in item.kind else "compiler-derived",
            sha256=item.sha256) for item in sorted(knowledge.sources, key=lambda s: s.source_id))
        header = Header(
            Scan(id=stable_view_id("scan", context.knowledge_id, workspace.files, context.target_arch),
                 tool=Tool(version=context.scanner_version),
                 scope=Scope(domain=_domain(context), targetArchitecture=context.target_arch), knowledgeSources=sources),
            Project(id=stable_view_id("project", context.input_root.name), name=context.input_root.name or "project",
                    filesAnalyzed=len(workspace.files), status=summary.status, reasonCodes=summary.reasonCodes),
            summary, projected, {**(FamilyProjection(analysis.entities).report() or {}),
                **MultiversionProjection(analysis.entities, detections.observations, locations).report(),
                **usage.report()})
        return StageResult(self.publisher.publish(context.output_dir, {
            "scan-result.json": coalesce(chunks(header, manifest, definitions, pages)),
            "scan-report.html": render_html_chunks(header, pages, version="3"),
            "scan.log": log_chunks(header, pages, version="3.0"),
        }))
