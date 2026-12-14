"""排除策略与发现器隔离单元：文件系统边界可观测，不调用第三方解析器。"""
import json
import hashlib
import os
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, patch

from kb_scanner.core import CompletionStatus, ScanRequest
from kb_scanner.exclusion import ExclusionPolicy, compilation_entry_allowed
from kb_scanner.discovery import discover
from kb_scanner.adapters.cli import StagedContextFactory
from kb_scanner.frontends.build import ProjectWorkspaceCollector, BuildFrontend
from kb_scanner.frontends.build.adapters import parse_machine_json
from kb_scanner.frontends.cpp.compilation_database import CompilationDatabaseReader
from tests.unit.frontends.cpp.support import make_context


ROOT = Path(__file__).resolve().parents[2]


class ExclusionScopeTests(unittest.TestCase):
    def test_shared_vectors(self):
        data = (ROOT / "tests/fixtures/exclusion-scope/contract-vectors.json").read_bytes()
        self.assertEqual("7f2d7383a75b045d62d2aa8a8d579d3bb0107a3cf6e060f542deec576a15be9f", hashlib.sha256(data).hexdigest())
        vectors = json.loads(data)
        for case in vectors["cases"]:
            with self.subTest(case=case["id"]):
                if case.get("invalid"):
                    with self.assertRaises(ValueError):
                        ExclusionPolicy(case["names"], case["paths"])
                else:
                    policy = ExclusionPolicy(case["names"], case["paths"])
                    self.assertEqual(case["excluded"], policy.matches(case["candidate"], directory=case["kind"] == "directory"))
                    self.assertEqual(case.get("normalizedNames", sorted(set(case["names"]))), list(policy.names))
                    self.assertEqual(case.get("normalizedPaths", sorted(set(case["paths"]))), list(policy.paths))
        self.assertEqual(ExclusionPolicy(("b", "a", "a"), ("./src/",)).digest(), ExclusionPolicy(("a", "b"), ("src",)).digest())
        self.assertNotEqual(ExclusionPolicy(("src",)).digest(), ExclusionPolicy(paths=("src",)).digest())

    def test_types_limits_and_context_reject_before_io(self):
        for names, paths in [("abc", ()), ((), "abc"), ((1,), ()), (("x" * 256,), ()), ((), ("a" * 4097,)),
                             ((), ["x"] * 4097), ((), [str(n) + "x" * 200 for n in range(1000)]), (("\x7f",), ())]:
            with self.subTest(names=type(names).__name__), self.assertRaises(ValueError):
                ExclusionPolicy(names, paths)
        database = Mock()
        result = StagedContextFactory(database).build(ScanRequest("missing", "rules", "out", exclude_paths=("../bad",)))
        self.assertEqual("context.exclusion-invalid", result.diagnostics[0].code)
        database.read.assert_not_called()

    def test_single_pass_prunes_sources_and_build_files(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            for relative in ("drivers/a.c", "drivers/CMakeLists.txt", "src/main.c", "src/CMakeLists.txt", "src/drivers/a.c", "drivers_extra/b.c"):
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("")
            original = os.scandir
            visited = []
            def walk(path):
                visited.append(Path(path).relative_to(root).as_posix())
                if Path(path).name == "drivers":
                    self.fail("Excluded subtree entered")
                return original(path)
            with patch("kb_scanner.discovery.os.scandir", walk):
                result = ProjectWorkspaceCollector().collect(make_context(root, excludes=("drivers",), exclude_paths=("./drivers/",)))
            self.assertEqual(("drivers_extra/b.c", "src/CMakeLists.txt", "src/main.c"), result.value.files)
            self.assertEqual(len(visited), len(set(visited)))
            self.assertEqual(3, result.value.scan_scope["visitedDirectoryCount"])
            self.assertEqual(2, result.value.scan_scope["prunedDirectoryCount"])
            self.assertEqual(CompletionStatus.COMPLETE, result.status)
            self.assertIsNone(result.value.scan_scope["analyzedFileCount"])
            self.assertFalse(result.value.scan_scope["denominatorKnown"])
            exact = ProjectWorkspaceCollector().collect(make_context(root, excludes=(), exclude_paths=("./drivers/",)))
            self.assertIn("src/drivers/a.c", exact.value.files)
            self.assertNotIn("drivers/CMakeLists.txt", exact.value.files)
            single = ProjectWorkspaceCollector().collect(make_context(root / "src/main.c", excludes=(), exclude_paths=("main.c",)))
            self.assertEqual((), single.value.files)
            invalid = ProjectWorkspaceCollector().collect(make_context(root, exclude_paths=("*",)))
            self.assertEqual(CompletionStatus.FAILED, invalid.status)

    def test_links_cannot_reintroduce_excluded_targets_and_unreadable_directory_is_partial(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "skip").mkdir()
            (root / "skip/a.c").write_text("")
            (root / "alias.c").symlink_to(root / "skip/a.c")
            (root / "loop").symlink_to(root, target_is_directory=True)
            (root / "broken.c").symlink_to(root / "gone")
            (root / "unreadable").mkdir()
            (root / "fifo").touch()
            os.unlink(root / "fifo")
            os.mkfifo(root / "fifo")
            original = os.scandir
            def walk(path):
                if Path(path).name == "unreadable":
                    raise PermissionError("denied")
                return original(path)
            with patch("kb_scanner.discovery.os.scandir", walk):
                result = ProjectWorkspaceCollector().collect(make_context(root, excludes=("skip",)))
            self.assertEqual((), result.value.files)
            self.assertEqual(CompletionStatus.PARTIAL, result.status)
            self.assertEqual(1, result.value.scan_scope["excludedFileCount"])
            self.assertEqual(3, len(result.diagnostics))

    def test_stats_examples_are_bounded_and_shadowed_rules_unobserved(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            for index in range(40):
                (root / str(index)).mkdir()
            result = discover(make_context(root, excludes=(), exclude_paths=tuple(str(n) for n in range(40)) + ("0/shadowed",)), lambda _: True)
            scope = result.value.scan_scope
            self.assertEqual(40, scope["prunedDirectoryCount"])
            self.assertEqual(16, len(scope["prunedDirectoryExamples"]))
            self.assertEqual(24, scope["prunedExamplesOmittedCount"])
            self.assertEqual(1, scope["unobservedRuleCount"])
            self.assertEqual(0, scope["authorizedFileCount"])

    def test_compilation_entries_use_lexical_resolved_and_authorized_paths(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            db = root / "compile_commands.json"
            (root / "skip").mkdir()
            (root / "skip/a.c").write_text("")
            (root / "alias.c").symlink_to(root / "skip/a.c")
            policy = ExclusionPolicy(paths=("skip",))
            rows = [{"file": "skip/a.c", "directory": str(root), "command": "clang -mavx -DLEAK=1 -c skip/a.c"},
                    {"file": "main.c", "directory": ".", "arguments": ["clang", "-c", "main.c"]}]
            db.write_text(json.dumps(rows))
            contexts = CompilationDatabaseReader().read(db, root, policy)
            self.assertEqual((root / "main.c",), tuple(unit.path for unit in contexts.value))
            self.assertFalse(any(unit.defines for unit in contexts.value))
            self.assertFalse(compilation_entry_allowed({"file": "alias.c"}, db, root, policy))
            self.assertFalse(compilation_entry_allowed({"file": "/outside/a.c"}, db, root, policy))
            self.assertFalse(compilation_entry_allowed({"file": "main.c"}, db, root, policy, {"another.c"}))
            self.assertTrue(compilation_entry_allowed(None, db, root, policy))
            (root / "build").mkdir()
            self.assertTrue(compilation_entry_allowed({"directory": "build", "file": "../main.c"}, db, root, policy, {"main.c"}))
            self.assertFalse(compilation_entry_allowed({"directory": "build", "file": "../excluded/main.c"}, db, root, ExclusionPolicy(paths=("excluded",)), {"excluded/main.c"}))
            result = parse_machine_json(db.read_text(), "compile_commands.json", "compilation-database", "riscv64",
                                        include_entry=lambda item: compilation_entry_allowed(item, db, root, policy))
            self.assertFalse(any(record.value == "-mavx" for record in result.records))
            self.assertTrue(any(record.metadata["jsonPointer"] == "/1" for record in result.records))
            empty = parse_machine_json(db.read_text(), "compile_commands.json", "compilation-database", "riscv64", include_entry=lambda _: False)
            self.assertEqual((), empty.records)
            (root / "main.c").write_text("")
            workspace = ProjectWorkspaceCollector().collect(make_context(root, excludes=(), exclude_paths=("skip", "alias.c"))).value
            frontend = BuildFrontend().analyze(make_context(root, excludes=(), exclude_paths=("skip",)), workspace)
            self.assertFalse(any(item.value == "-mavx" for item in frontend.value.evidence))

    def test_excluded_translation_unit_does_not_invoke_parser_or_clang(self):
        from kb_scanner.core import CompilationUnitContext, StageResult
        from kb_scanner.frontends.cpp.frontend import CppFrontend
        from tests.unit.frontends.cpp.test_frontend import FakeTree, FakeClang
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "keep.c").write_text("#include \"vendor/header.h\"\n")
            (root / "vendor").mkdir()
            (root / "vendor/header.h").write_text("#define VALUE 1\n")
            units = (CompilationUnitContext(root / "keep.c"), CompilationUnitContext(root / "vendor/header.h"))
            context = make_context(root, excludes=("vendor",), compile_contexts=units)
            workspace = ProjectWorkspaceCollector().collect(context).value
            tree, clang = FakeTree([StageResult(())]), FakeClang([StageResult(())])
            result = CppFrontend(tree, clang).analyze(context, workspace)
            self.assertEqual(CompletionStatus.COMPLETE, result.status)
            self.assertEqual(["keep.c"], [call[2] for call in tree.calls])
            self.assertEqual([root / "keep.c"], [call[2].path for call in clang.calls])
            self.assertEqual(["keep.c"], [entity.name for entity in result.value.entities if entity.kind == "source_file"])
            self.assertIsNone(workspace.scan_scope["dependencyReadFileCount"])

    def test_scope_metadata_is_optional_and_empty_does_not_mean_safe(self):
        from kb_scanner.core import AssessmentSnapshot, WorkspaceSnapshot
        from kb_scanner.exclusion import SCOPE_EXTENSION
        from kb_scanner.projection.v2.summary import V2SummaryReducer
        with tempfile.TemporaryDirectory() as raw:
            workspace = ProjectWorkspaceCollector().collect(make_context(Path(raw))).value
            summary = V2SummaryReducer().reduce(workspace, (), AssessmentSnapshot(), input_complete=True)
            self.assertEqual("unknown", summary.readiness)
            self.assertEqual(["EMPTY_SCAN_SCOPE"], summary.extensions[SCOPE_EXTENSION]["reasonCodes"])
            self.assertTrue(summary.extensions[SCOPE_EXTENSION]["limitation_en"])
            legacy = V2SummaryReducer().reduce(WorkspaceSnapshot(Path(raw), ()), (), AssessmentSnapshot(), input_complete=True)
            self.assertNotIn(SCOPE_EXTENSION, legacy.extensions)
            from kb_scanner.projection.mapper import CompatibilityMapper
            from tests.unit.compatible_cutover.support import graph
            arguments = list(graph(Path(raw)))
            old = CompatibilityMapper().map(*arguments)
            arguments[1] = replace(arguments[1], scan_scope=workspace.scan_scope)
            new = CompatibilityMapper().map(*arguments)
            self.assertEqual(old["findings"], new["findings"])
            self.assertEqual(workspace.scan_scope, new["summary"]["extensions"][SCOPE_EXTENSION])
            arguments[1] = workspace
            empty = CompatibilityMapper().map(*arguments)
            self.assertEqual("unknown", empty["summary"]["readiness"]["state"])


if __name__ == "__main__":
    unittest.main()
