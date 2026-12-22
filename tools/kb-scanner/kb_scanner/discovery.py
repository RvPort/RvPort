"""单次、可剪枝的扫描目标发现；被剪枝的子树数量不作推测。"""
from __future__ import annotations

import os
from pathlib import Path
from typing import Callable

from .core import CompletionStatus, Diagnostic, DiagnosticSeverity, ScanContext, StageResult, WorkspaceSnapshot
from .exclusion import ExclusionPolicy


def discover(context: ScanContext, supported: Callable[[str], bool]) -> StageResult[WorkspaceSnapshot]:
    source = context.input_root
    try:
        policy = ExclusionPolicy(context.excludes, context.exclude_paths)
    except ValueError as exc:
        return _failed("workspace.exclusion-invalid", str(exc))
    if not source.exists():
        return _failed("workspace.input-missing", "Input path does not exist")
    single = source.is_file()
    root = source.parent.resolve() if single else source.resolve()
    if single and not supported(source.name):
        return StageResult(None, CompletionStatus.UNAVAILABLE, (_diagnostic("workspace.unsupported-input", "Unsupported input file", error=True),))
    files: list[str] = []
    diagnostics: list[Diagnostic] = []
    stats = {"version": "kb-exclusion-v1", "effectiveRulesDigest": policy.digest(),
             "visitedDirectoryCount": 0, "encounteredFileCount": 0, "prunedDirectoryCount": 0,
             "excludedFileCount": 0, "authorizedFileCount": 0, "excludedDescendantFileCount": None,
             "denominatorKnown": False, "analyzedFileCount": None, "analysisCountKnown": False,
             "limitation": "排除子树未遍历，子树文件数及实际解析文件数未知。",
             "limitation_en": "Excluded subtrees were not traversed; descendant and parsed file counts are unknown."}
    pruned: list[str] = []
    observed: set[str] = set()

    def excluded(relative, *, directory=False):
        matched = policy.matched_rules(relative, directory=directory)
        observed.update(matched)
        return bool(matched)

    def admit(path: Path, relative: str) -> None:
        stats["encounteredFileCount"] += 1
        if excluded(relative):
            stats["excludedFileCount"] += 1
            return
        if not supported(relative):
            return
        try:
            resolved = path.resolve(strict=True)
            if not resolved.is_relative_to(root):
                diagnostics.append(_diagnostic("workspace.path-escape", f"Skipped path outside project: {relative}"))
            elif excluded(resolved.relative_to(root).as_posix()):
                stats["excludedFileCount"] += 1
            else:
                files.append(relative)
        except (OSError, RuntimeError):
            diagnostics.append(_diagnostic("workspace.path-unreadable", f"Skipped unreadable path: {relative}"))

    if single:
        admit(source, source.name)
    else:
        pending = [root]
        while pending:
            directory = pending.pop()
            try:
                with os.scandir(directory) as stream:
                    entries = sorted(stream, key=lambda entry: entry.name)
                stats["visitedDirectoryCount"] += 1
            except OSError as exc:
                if directory == root:
                    return _failed("workspace.discovery-failed", f"Workspace discovery failed: {type(exc).__name__}")
                diagnostics.append(_diagnostic("workspace.discovery-failed", "Skipped unreadable directory"))
                continue
            for entry in entries:
                path = directory / entry.name
                relative = path.relative_to(root).as_posix()
                try:
                    if entry.is_dir(follow_symlinks=False):
                        if excluded(relative, directory=True):
                            stats["prunedDirectoryCount"] += 1
                            if len(pruned) < 16:
                                pruned.append(relative[:512])
                        else:
                            pending.append(path)
                    elif entry.is_file(follow_symlinks=True):
                        admit(path, relative)
                    elif entry.is_symlink() and not excluded(relative, directory=True):
                        diagnostics.append(_diagnostic("workspace.path-unreadable", f"Directory or broken link is not traversed: {relative}"))
                except OSError:
                    diagnostics.append(_diagnostic("workspace.path-unreadable", f"Skipped unreadable path: {relative}"))
    stats["authorizedFileCount"] = len(files)
    stats["reasonCodes"] = [] if files else ["EMPTY_SCAN_SCOPE"]
    stats["dependencyReadFileCount"] = None
    stats["prunedDirectoryExamples"] = sorted(pruned)
    stats["discoveryComplete"] = not diagnostics
    rules = {"name:" + name for name in policy.names} | {"path:" + path for path in policy.paths}
    stats["directoryNameRuleCount"] = len(policy.names)
    stats["relativePathRuleCount"] = len(policy.paths)
    stats["unobservedRuleCount"] = len(rules - observed)
    stats["prunedExamplesOmittedCount"] = stats["prunedDirectoryCount"] - len(pruned)
    manifest = None
    if getattr(context, "schema_version", None) == "3.0":
        from .source_manifest import SourceManifest
        manifest = SourceManifest(root, files)
    return StageResult(WorkspaceSnapshot(root, tuple(sorted(set(files))), stats, manifest),
                       CompletionStatus.PARTIAL if diagnostics else CompletionStatus.COMPLETE, tuple(diagnostics))


def _diagnostic(code: str, message: str, *, error: bool = False) -> Diagnostic:
    return Diagnostic(code, "workspace", DiagnosticSeverity.ERROR if error else DiagnosticSeverity.WARNING,
                      message, producer="workspace-collector", affects_exit_code=error)


def _failed(code: str, message: str) -> StageResult[WorkspaceSnapshot]:
    return StageResult(None, CompletionStatus.FAILED, (_diagnostic(code, message, error=True),))
