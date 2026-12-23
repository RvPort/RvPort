import json
import os
import stat
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch, Mock

from kb_scanner import progress as p, scratch
from kb_scanner.failure_diagnostics import DiagnosticSession
from kb_scanner.working_set import ResourceFailure

FIXTURE = json.loads((Path(__file__).parents[1] / "fixtures/kb-progress-v1.json").read_text())


class LiveProgress(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, KB_SCANNER_PROGRESS_VERSION="1",
                                    KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID=FIXTURE["attemptId"]))
        self.clock = self.enterContext(patch.object(p.time, "monotonic_ns", return_value=0))
        self.enterContext(patch.object(p, "resident", return_value=(100, None)))
        self.addCleanup(p.CURRENT.reset, p.begin(DiagnosticSession().attempt))

    def test_protocol(self):
        with patch.object(p, "send") as send:
            p.advance("files")
            p.step("frontend")
            p.advance("files")
            self.clock.return_value = 30_000_000_000
            p.advance("files")
            p.step("analyzer", "relations")
            with patch.object(p, "resident", return_value=(None, None)):
                p.step()
            records = [json.loads(call.args[0].removeprefix(p.PREFIX)) for call in send.call_args_list]
            self.assertEqual(records[1], FIXTURE)
            self.assertEqual([v["seq"] for v in records], list(range(1, 6)))
            self.assertEqual([v["kind"] for v in records], ["start","pulse","finish","start","finish"])
            self.assertNotIn("rssBytes", records[-1])
            self.assertNotIn("processed", records[-1])
            self.assertEqual(records[-1]["substage"], "relations")

    def test_nested_steps_never_finish_an_active_parent(self):
        with patch.object(p, "send") as send:
            p.step("analyzer")
            p.step("analyzer", "evidence_graph")
            p.step("analyzer", "entity_index")
            events = [json.loads(c.args[0].removeprefix(p.PREFIX)) for c in send.call_args_list]
            self.assertEqual([e["kind"] for e in events], ["start"] * 3)
            # 异常中断时不调用结束观测。粗粒度实现则可以正常完成。
        with patch.object(p, "send") as send:
            p.step("analyzer", "evidence_graph")
            p.step("analyzer", "build_selection")
            last = json.loads(send.call_args_list[-2].args[0].removeprefix(p.PREFIX))
            self.assertEqual((last["kind"], last["substage"]), ("finish", "evidence_graph"))

    def test_disabled_and_faults(self):
        for version, attempt in (("0", FIXTURE["attemptId"]), ("1", "bad")):
            with patch.dict(os.environ, KB_SCANNER_PROGRESS_VERSION=version, KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID=attempt):
                token = p.begin(DiagnosticSession().attempt)
                p.step("workspace")
                p.advance("files")
                self.assertIsNone(p.CURRENT.get())
                p.CURRENT.reset(token)
        session = DiagnosticSession()
        with patch.object(p, "send", side_effect=[BrokenPipeError(), None, MemoryError()]):
            p.step("workspace")
            self.assertIsNone(p.CURRENT.get().step)
            p.step("frontend")
            self.clock.return_value = 31_000_000_000
            p.advance("files")
            self.assertEqual(session.count, 0)
            self.assertIn("FATAL", session.emergency)

    def test_filtered_counts(self):
        with patch.object(p, "send") as send:
            p.step("analyzer", "entity_index")
            p.advance("relations", only="relations")
            p.advance("entities", only="entity_index")
            p.step("analyzer", "relations")
            self.assertEqual(json.loads(send.call_args_list[1].args[0][len(p.PREFIX):])["processed"], 1)

    def test_nonblocking(self):
        with patch.object(os, "fstat") as info, patch.object(os,"open",return_value=111) as op, \
             patch.object(os, "write",return_value=1) as write, patch.object(os,"close") as close:
            for mode in (stat.S_IFIFO, stat.S_IFREG, stat.S_IFSOCK):
                info.return_value = SimpleNamespace(st_mode=mode)
                p.send(b"x\n")
            p.send(b"x"*2049)
            self.assertEqual(write.call_count, 2)
            self.assertTrue(op.call_args.args[1] & os.O_NONBLOCK)
            close.assert_called_once_with(111)
            info.return_value = SimpleNamespace(st_mode=stat.S_IFIFO)
            write.side_effect = BlockingIOError
            p.step("workspace")
            self.assertEqual(close.call_count, 2)

    def test_owned_directory(self):
        with tempfile.TemporaryDirectory() as d:
            base = Path(d)
            path = base / "private"
            path.mkdir(mode=0o700)
            link = base / "link"
            link.symlink_to(path)
            for invalid in (link, base/"missing", "relative", ""):
                with patch.dict(os.environ, KB_SCANNER_SCRATCH_PARENT=str(invalid)):
                    with self.assertRaises(ResourceFailure), scratch.scratch([], Mock()):
                        self.fail()
            with patch.dict(os.environ, KB_SCANNER_SCRATCH_PARENT=str(path)):
                with scratch.scratch([], Mock()) as run:
                    self.assertTrue(run.is_relative_to(path))
                    self.assertTrue((run/".owner").exists())
                self.assertFalse(run.exists())
                with self.assertRaises(ResourceFailure), scratch.scratch([path/"src"], Mock()):
                    self.fail()
                with patch.object(os, "getuid",return_value=-1):
                    with self.assertRaises(ResourceFailure), scratch.scratch([], Mock()):
                        self.fail()
                path.chmod(0o755)
                with self.assertRaises(ResourceFailure), scratch.scratch([], Mock()):
                    self.fail()
