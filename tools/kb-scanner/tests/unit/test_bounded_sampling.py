"""隔离进程测量、门禁及报告产生流程。"""
from contextlib import ExitStack
import io
import json
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from tests.performance import measure_bounded as m


def history():
    return [dict(stage=str(i), event=event, peakKiB=2, limit=4096, elapsedSeconds=0.2,
                 timestamp=i+delay, rss=1200)
            for i in range(9) for event,delay in (("start",0),("end",0.2))]


class SamplingTests(unittest.TestCase):
    def test_process_tree(self):
        def read(p):
            if p.name == "children":
                return "2 3 1" if p.parent.name == "1" else ""
            if p.parent.name == "3":
                return "Name: exited"
            return "Name: python\nVmRSS: 2 kB\nVmSize: 4 kB"
        self.assertEqual(m.sample(1,read),dict(rss=4096,vsz=8192,processes=3))

    def test_deadline_and_disappearance(self):
        proc = Mock(pid=10,returncode=0)
        out = io.StringIO()
        proc.poll.side_effect = [None,None,0]
        measure = Mock(side_effect=[dict(rss=0),dict(rss=2)])
        m.monitor(proc,out,2,iter([1,1.2,2]).__next__,measure,Mock())
        self.assertEqual(dict(rss=2,timestamp=2),json.loads(out.getvalue()))
        proc.poll.side_effect = [None]
        with self.assertRaises(TimeoutError):
            m.monitor(proc,out,0)
        for end in (None,0):
            proc.poll.side_effect = [None,end]
            if end is None:
                with self.assertRaises(FileNotFoundError):
                    m.monitor(proc,out,1,measure=Mock(side_effect=FileNotFoundError))
            else:
                m.monitor(proc,out,1,measure=Mock(side_effect=FileNotFoundError))
        proc.poll.side_effect = [3]
        proc.returncode = 3
        with self.assertRaises(RuntimeError):
            m.monitor(proc,out,1)

    def test_plateau_and_missing_metrics(self):
        rows = [dict(timestamp=0.13,rss=2100)]
        summary = m.summarize(history(),rows)
        self.assertEqual(2100,summary["stages"]["0"]["p95"])
        m.compare(summary,summary)
        for change in (dict(limit=10),dict(stages={})):
            with self.assertRaises(ValueError):
                m.compare(summary,dict(summary,**change))
        larger = m.summarize(history(),[dict(timestamp=0.13,rss=2700)])
        with self.assertRaisesRegex(ValueError,"稳定"):
            m.compare(summary,larger)
        for change in (dict(elapsedSeconds=5),dict(peakKiB=5),dict(limit=4097),dict(stage="bad")):
            events = history()
            events[-1].update(change)
            with self.assertRaises(ValueError):
                m.summarize(events,rows)
        with self.assertRaises(ValueError):
            m.summarize(history(),[])
        with self.assertRaises(ValueError):
            m.summarize(history()[1:],rows)

    def test_fresh_entry_and_failure_cleanup(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        example = root/"baseline"
        example.mkdir()
        (example/"metrics.json").write_text(json.dumps(m.summarize(history(),[dict(timestamp=0.1,rss=9)])))
        for name in ("ok","timeout"):
            path = root/name
            with ExitStack() as stack:
                stack.enter_context(patch.dict(sys.modules))
                stack.enter_context(patch.dict("os.environ", RVPORT_KB_SCANNER_TEST_CPUS="1.5"))
                sys.modules.pop(m.__name__,None)
                stack.enter_context(patch.object(sys,"argv",["measure",str(path),"1","1","--compare",str(example)]))
                stack.enter_context(patch("tests.performance.bounded_scale.check"))
                def create(*args):
                    (path/"report").mkdir()
                    (path/"report"/"scan-result.json").write_text("{}")
                    return {}
                stack.enter_context(patch("tests.performance.bounded_scale.create",side_effect=create))
                opener = stack.enter_context(patch("subprocess.Popen"))
                proc = opener.return_value.__enter__.return_value
                def poll():
                    if name=="timeout":
                        return None
                    (path/"events").write_text("\n".join(map(json.dumps,history())))
                    (path/"samples").write_text(json.dumps(dict(timestamp=0.1,rss=9)))
                    return 0
                proc.poll.side_effect = poll
                proc.returncode = 0
                if name=="timeout":
                    sys.argv.extend(["--timeout","0"])
                    with self.assertRaises(TimeoutError):
                        runpy.run_module(m.__name__,run_name="__main__")
                    proc.kill.assert_called_once()
                    self.assertFalse((path/"metrics.json").exists())
                else:
                    runpy.run_module(m.__name__,run_name="__main__")
                    self.assertTrue((path/"metrics.json").exists())
                    self.assertEqual(1.5, json.loads((path/"metrics.json").read_text())["limits"]["cpu"])
                self.assertEqual("environment", json.loads((path/"limits.json").read_text())["cpuSource"])
                if name == "ok":
                    with self.assertRaises(FileExistsError):
                        runpy.run_module(m.__name__,run_name="__main__")
