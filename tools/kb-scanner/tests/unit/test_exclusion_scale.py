import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from tools import test_exclusion_scale as scale


class ExclusionScaleTests(unittest.TestCase):
    def test_fixture_is_deterministic_and_observer_rejects_wrong_scope(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw) / "fixture"
            first = scale.generate(root, 201, 3)
            second = scale.generate(Path(raw) / "same", 201, 3)
            self.assertEqual(first, second)
            self.assertEqual(204, sum(1 for path in root.rglob("*.c")))
            observed = scale.inspect(root, 3)
            self.assertEqual(3, observed["files"])
            self.assertEqual([".", "src"], observed["visits"])
            with self.assertRaises(AssertionError): scale.inspect(root, 4)
            for target, excluded, authorized in [(root, 1, 1), (Path(raw) / "invalid", -1, 1), (Path(raw) / "invalid", 1, 0)]:
                with self.assertRaises(ValueError): scale.generate(target, excluded, authorized)
            with patch("kb_scanner.adapters.cli.StagedContextFactory.build", return_value=SimpleNamespace(value=None)):
                with self.assertRaises(AssertionError): scale.inspect(root)
            def unsafe(context):
                list(scale.os.scandir(root / "drivers"))
            with patch("kb_scanner.frontends.build.ProjectWorkspaceCollector.collect", side_effect=unsafe):
                with self.assertRaises(AssertionError): scale.inspect(root)

    def test_measure_requires_success_and_artifact_and_collects_metrics(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            def run(command, **kwargs):
                output = Path(command[command.index("--output") + 1])
                (output / "scan-result.json").write_text(json.dumps({"summary": {"files": 1000}, "findings": []}))
                return SimpleNamespace(returncode=0)
            with patch.object(scale.subprocess, "run", side_effect=run), patch.object(scale.time, "monotonic", side_effect=[1, 3]):
                result = scale.measure(root, root / "success", root)
            self.assertEqual(2, result["elapsedSeconds"])
            self.assertEqual({"files": 1000}, result["summary"])
            self.assertEqual(64, len(result["findingsSha256"]))
            for code in (0, 1):
                with patch.object(scale.subprocess, "run", return_value=SimpleNamespace(returncode=code)):
                    with self.assertRaises(AssertionError): scale.measure(root, root / f"bad{code}", root)

    def test_cli_modes_and_missing_output(self):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            for mode, function in [("generate", "generate"), ("inspect", "inspect"), ("measure", "measure")]:
                with patch.object(scale, function, return_value={}) as called:
                    self.assertEqual(0, scale.main([mode, "/test", "--output", "/out"]))
                    called.assert_called_once()
            with self.assertRaises(SystemExit): scale.main(["measure", "/test"])
