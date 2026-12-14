from __future__ import annotations

from ...exclusion import SCOPE_EXTENSION
from ...core import AssessmentSnapshot, WorkspaceSnapshot
from .models import Finding, Summary
from ..candidates import counts, EXTENSION


class V2SummaryReducer:
    def __init__(self, architecture_family: str = "x86") -> None:
        # 源架构族：决定 source_only 就绪态的命名（x86_only / arm64_only）。
        self._family = architecture_family

    def reduce(self, workspace: WorkspaceSnapshot, findings: tuple[Finding, ...], assessments: AssessmentSnapshot, *, input_complete: bool) -> Summary:
        selected = counts(item.conclusion.model_dump() for item in findings)
        readiness = _readiness(assessments, findings, input_complete, self._family)
        status = "complete" if input_complete else "partial"
        reasons = () if input_complete else ("missing_input",)
        if workspace.scan_scope is not None and not workspace.files:
            readiness = "unknown"
        gaps = sum(
            bool((item.conclusion.extensions or {}).get("org.rvport.kb-scanner.classification", {}).get("portabilityGap"))
            for item in findings
        ) if input_complete else None
        return Summary(
            files=len(workspace.files), findings=len(findings), issues=selected['candidates'], hints=selected['hints'],
            blocking=selected['blocking'], portabilityGaps=gaps, inactiveOrGuarded=selected['excluded'],
            referenceSources=0, references=0, readiness=readiness, status=status, reasonCodes=reasons,
            extensions={EXTENSION: selected, **({SCOPE_EXTENSION: workspace.scan_scope} if workspace.scan_scope is not None else {})},
        )


def _readiness(assessments, findings, complete, family="x86"):
    projects = [item for item in assessments.assessments if item.kind == "project_migration_state"]
    if not complete:
        return "unknown"
    if projects:
        state = projects[0].state
        if state in {"riscv_blocked", "x86_only"}:
            return f"{family}_only"
        if state in {"ready", "riscv_ready"}:
            return "ready"
        return "provisional"
    return "provisional" if findings else "unknown"
