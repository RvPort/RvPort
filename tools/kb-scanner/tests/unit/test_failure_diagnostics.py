"""诊断协议的隔离单测：不依赖真实解析器、模型或系统资源耗尽。"""
import io
import json
import os
import resource
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from kb_scanner import cli
from kb_scanner.core import Diagnostic, DiagnosticSeverity
from kb_scanner.failure_diagnostics import ACTIVE, DiagnosticSession, PREFIX, observe, classify


def records(stream):
    return [json.loads(line.removeprefix(PREFIX)) for line in stream.getvalue().splitlines()]


class DiagnosticTests(unittest.TestCase):
    def test_shared_protocol_fixture_matches_tool_templates_and_limits(self):
        from kb_scanner.failure_diagnostics import MESSAGES, MAX_RECORD
        value = json.loads((Path(__file__).parents[1] / "fixtures/failure-diagnostics/protocol.json").read_text())
        self.assertEqual(tuple(value[k] for k in ("message", "message_en")), MESSAGES[value["code"]])
        encoded = DiagnosticSession._encode(value)
        self.assertLessEqual(len(encoded.encode()), MAX_RECORD)
        self.assertEqual(value, json.loads(encoded.removeprefix(PREFIX)))
    def test_safe_identity_observations_and_templates(self):
        stream = io.StringIO()
        with patch.dict(os.environ, {"KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID": "00000000-0000-4000-8000-000000000003"}):
            session = DiagnosticSession(stream, clock=lambda: 10)
        token = ACTIVE.set(session)
        try:
            observe("frontend", "src/vector.c", 3, 1000)
            session.emit("pipeline.memory-budget-exceeded", fatal=True, exception_type="MemoryError")
        finally:
            ACTIVE.reset(token)
        event = records(stream)[0]
        self.assertEqual("src/vector.c", event["lastObservedFile"])
        self.assertEqual(3, event["processedFiles"])
        self.assertEqual(1000, event["totalFiles"])
        self.assertEqual("MemoryError", event["exceptionType"])
        self.assertEqual("frontend", event["stage"])
        self.assertEqual(0, event["elapsedMs"])
        self.assertTrue(event["message"] and event["message_en"])
        self.assertEqual("00000000-0000-4000-8000-000000000003", event["attemptId"])
        observe("frontend")  # 独立函数调用不应残留上一执行上下文。

    def test_untrusted_paths_types_and_unknown_codes_are_not_echoed(self):
        stream = io.StringIO()
        with patch.dict(os.environ, {"KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID": "token=secret"}):
            session = DiagnosticSession(stream)
        token = ACTIVE.set(session)
        try:
            for path in (None, "/host/secret", "../secret", "https://user:key@host", "x\nsource", "a" * 513):
                observe("malicious stage", path, -1, True)
                session.emit("token=secret", fatal=True, exception_type="arbitrary secret")
        finally:
            ACTIVE.reset(token)
        for item in records(stream):
            self.assertNotIn("lastObservedFile", item)
            self.assertNotIn("processedFiles", item)
            self.assertNotIn("totalFiles", item)
            self.assertEqual("unknown", item["stage"])
            self.assertEqual("OTHER", item["exceptionType"])
            self.assertIsNone(item["attemptId"])
        self.assertNotIn("secret", stream.getvalue())

    def test_limits_reserve_terminal_and_control_encoding_failures(self):
        stream = io.StringIO()
        session = DiagnosticSession(stream)
        for _ in range(100):
            session.emit("memory-budget-unapplied")
        session.emit("internal-error", fatal=True)
        self.assertEqual(32, len(records(stream)))
        self.assertTrue(records(stream)[-1]["truncated"])
        self.assertLessEqual(len(stream.getvalue().encode()), 65536)
        before = stream.getvalue()
        session.emit("internal-error", fatal=True)
        self.assertEqual(before, stream.getvalue())
        for length in (17000, 16000):
            large = DiagnosticSession(io.StringIO())
            with patch.object(large, "_encode", return_value="x" * length):
                for _ in range(5):
                    large.emit("scan-started")
            self.assertTrue(large.truncated)
        for code in ("pipeline.memory-budget-exceeded", "internal-error"):
            target = io.StringIO()
            broken = DiagnosticSession(target)
            with patch.object(broken, "_encode", side_effect=MemoryError("SECRET")):
                broken.emit(code, fatal=True)
            self.assertEqual(code, records(target)[0]["code"])
            self.assertTrue(records(target)[0]["diagnosticIncomplete"])
            self.assertNotIn("SECRET", target.getvalue())
        dead = Mock()
        dead.write.side_effect = BrokenPipeError()
        broken = DiagnosticSession(dead)
        broken.emit("internal-error", fatal=True)
        self.assertEqual(1, dead.write.call_count)
        dead.reset_mock()
        broken.emit("scan-started")
        self.assertEqual(1, dead.write.call_count)
        with patch.object(broken, "_encode", side_effect=MemoryError()):
            broken.emit("internal-error", fatal=True)  # 预建回退的写入也失败，只尝试一次。
        self.assertEqual(2, dead.write.call_count)
        for count, size in ((32, 0), (0, 65536)):
            limited = DiagnosticSession(io.StringIO()); limited.count, limited.size = count, size
            with patch.object(limited, "_encode", side_effect=MemoryError()):
                limited.emit("internal-error", fatal=True)
            self.assertTrue(limited.truncated)
            self.assertEqual("", limited.stream.getvalue())

    def test_result_selection_and_code_classification(self):
        cases = (("projection.x", "projector", "output-write-failed"),
                 ("x", "frontend.clang", "frontend-failed"), ("bundle.x", "context", "rules-invalid"),
                 ("x", "knowledge", "rules-invalid"), ("x", "cli", "input-invalid"),
                 ("x", "detector", "internal-error"), ("context.bundle-invalid", "context", "rules-invalid"))
        for code, stage, expected in cases:
            self.assertEqual(expected, classify(code, stage))
        for code, stage, expected in (*cases, ("pipeline.memory-budget-exceeded", "orchestrator", "pipeline.memory-budget-exceeded")):
            stream = io.StringIO()
            session = DiagnosticSession(stream)
            warning = Diagnostic("warning", "context", DiagnosticSeverity.WARNING, "SECRET")
            failure = Diagnostic(code, stage, DiagnosticSeverity.ERROR, "SECRET")
            session.result(SimpleNamespace(exit_code=2, diagnostics=(warning, failure)))
            self.assertEqual(expected, records(stream)[0]["code"])
            self.assertNotIn("SECRET", stream.getvalue())
        stream = io.StringIO()
        session = DiagnosticSession(stream)
        session.result(SimpleNamespace(exit_code=0))
        self.assertEqual("", stream.getvalue())
        session.result(SimpleNamespace(exit_code=2, diagnostics=()))
        self.assertEqual("input-invalid", records(stream)[0]["code"])

    def test_cli_exceptions_and_failed_results_without_artifacts(self):
        for error, expected in ((MemoryError("SECRET"), "pipeline.memory-budget-exceeded"),
                                (ValueError("SECRET"), "input-invalid")):
            stream = io.StringIO()
            with patch("kb_scanner.cli._apply_memory_budget", return_value=("memory-budget-unapplied",)), \
                 patch("kb_scanner.cli.scan_request_from_namespace", side_effect=error), \
                 patch("sys.stderr", stream):
                self.assertEqual(2, cli.run_scan(SimpleNamespace()))
            self.assertEqual(expected, records(stream)[-1]["code"])
            self.assertNotIn("SECRET", stream.getvalue())
            self.assertIsNone(ACTIVE.get())
        for budget in ("memory-budget-applied", "memory-budget-disabled"):
            stream = io.StringIO()
            application = Mock()
            application.run.return_value = SimpleNamespace(exit_code=0)
            with patch("kb_scanner.cli._apply_memory_budget", return_value=(budget,)), \
                 patch("kb_scanner.cli.scan_request_from_namespace"), \
                 patch("kb_scanner.cli.create_default_application", return_value=application), patch("sys.stderr", stream):
                self.assertEqual(0, cli.run_scan(SimpleNamespace()))
            self.assertEqual("scan-started", records(stream)[0]["code"])

    def test_budget_application_parent_limit_and_failures(self):
        for configured, limits, effective in (("2048", (-1, -1), 2147483648), ("100", (50, 80), 80)):
            session = DiagnosticSession(io.StringIO())
            token = ACTIVE.set(session)
            try:
                with patch.dict(os.environ, {"KB_SCANNER_MEMORY_LIMIT_MIB": configured}), \
                     patch.object(resource, "getrlimit", return_value=limits), patch.object(resource, "setrlimit") as setter:
                    self.assertEqual("memory-budget-applied", cli._apply_memory_budget()[0])
                    setter.assert_called_once_with(resource.RLIMIT_AS, (effective, limits[1]))
                self.assertEqual(effective, session.memory["effectiveAddressSpaceLimitBytes"])
                for invalid in ("bad", "-1"):
                    with patch.dict(os.environ, {"KB_SCANNER_MEMORY_LIMIT_MIB": invalid}), self.assertRaises(ValueError):
                        cli._apply_memory_budget()
                with patch.dict(os.environ, {"KB_SCANNER_MEMORY_LIMIT_MIB": "0"}):
                    self.assertEqual(("memory-budget-disabled",), cli._apply_memory_budget())
                with patch.dict(os.environ, {"KB_SCANNER_MEMORY_LIMIT_MIB": "2048"}), patch.object(resource, "getrlimit", side_effect=OSError()):
                    self.assertEqual(("memory-budget-unapplied",), cli._apply_memory_budget())
                self.assertFalse(session.memory["applied"])
            finally:
                ACTIVE.reset(token)

    def test_frontend_memory_errors_not_disguised(self):
        from kb_scanner.frontends.cpp.tree_sitter_adapter import TreeSitterCppAdapter
        from kb_scanner.frontends.cpp.compilation_database import CompilationDatabaseReader
        from kb_scanner.frontends.cpp.vocabulary import make_source_file_entity
        from tests.unit.frontends.cpp.support import make_context
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "a.cpp").write_text("int main() {}")
            context = make_context(root)
            with patch.object(TreeSitterCppAdapter, "_parse_candidate", side_effect=MemoryError()), self.assertRaises(MemoryError):
                TreeSitterCppAdapter().analyze_file(context, root, "a.cpp", make_source_file_entity("a.cpp", ("cpp",), "test"))
            with patch.object(Path, "read_text", side_effect=MemoryError()), self.assertRaises(MemoryError):
                CompilationDatabaseReader().read(root / "a.cpp", root)

    def test_clang_and_both_projectors_preserve_memory_failure(self):
        from kb_scanner.frontends.cpp.clang_adapter import ClangCppAdapter
        from kb_scanner.projection.projector import CompatibleReportProjector
        from kb_scanner.projection.v2.projector import SchemaV2ReportProjector
        from kb_scanner.core import CompilationUnitContext, WorkspaceSnapshot
        root = Path("/tmp/kb-unit-diagnostic")
        with self.assertRaises(MemoryError):
            ClangCppAdapter(cindex_loader=Mock(side_effect=MemoryError())).enrich(None,
                WorkspaceSnapshot(root, ("a.c",)), CompilationUnitContext(root / "a.c"), {})
        for module, projector in (("kb_scanner.projection.projector", CompatibleReportProjector()),
                                  ("kb_scanner.projection.v2.projector", SchemaV2ReportProjector())):
            with patch(module + ".validate_candidates", side_effect=MemoryError()), self.assertRaises(MemoryError):
                projector.project(*([None] * 10))

    def test_budget_unsupported_and_unbound_session(self):
        import builtins
        original_import = builtins.__import__
        def unsupported(name, *args, **kwargs):
            if name == "resource":
                raise ImportError("not supported")
            return original_import(name, *args, **kwargs)
        for bound in (False, True):
            session = DiagnosticSession(io.StringIO())
            token = ACTIVE.set(session if bound else None)
            try:
                with patch("builtins.__import__", side_effect=unsupported):
                    self.assertEqual(("memory-budget-unapplied",), cli._apply_memory_budget())
                if bound:
                    self.assertFalse(session.memory["applied"])
                with patch.dict(os.environ, {"KB_SCANNER_MEMORY_LIMIT_MIB": "0"}):
                    self.assertEqual(("memory-budget-disabled",), cli._apply_memory_budget())
                with patch.object(resource, "getrlimit", side_effect=ValueError()):
                    self.assertEqual(("memory-budget-unapplied",), cli._apply_memory_budget())
            finally:
                ACTIVE.reset(token)
