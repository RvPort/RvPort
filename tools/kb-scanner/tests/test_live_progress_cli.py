"""CLI contract, exercised separately from module coverage gates."""
import json
import os
import signal
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ATTEMPT = "00000000-0000-4000-8000-000000000001"


def records(data):
    return [json.loads(line.split(b" ",1)[1]) for line in data.splitlines()
            if line.startswith(b"RVPORT_KB_PROGRESS ")]


class CliContract(unittest.TestCase):
    def test_outputs(self):
        with tempfile.TemporaryDirectory() as root:
            source = Path(root, "src")
            source.mkdir()
            (source/"a.cpp").write_text("#include <immintrin.h>\nint main(){return 0;}\n")
            (source/"a.py").write_text("print(1)\n")
            output = Path(root, "out")
            for schema in ("2.0", "3.0"):
                cmd = [sys.executable,"-m","kb_scanner","scan","--input",str(source),"--output",str(output),
                       "--rules","rulesets/riscv-porting","--schema-version",schema,"--language","c,cpp,python",
                       "--format","json,html"]
                env = dict(os.environ, KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID=ATTEMPT)
                before = subprocess.run(cmd,env=env,capture_output=True,timeout=90)
                self.assertEqual(before.returncode,0,before.stderr)
                self.assertFalse(records(before.stderr))
                files = {p.name:p.read_bytes() for p in output.iterdir()}
                after = subprocess.run(cmd,env=dict(env,KB_SCANNER_PROGRESS_VERSION="1"),capture_output=True,timeout=90)
                self.assertEqual((after.returncode,after.stdout),(0,before.stdout),after.stderr)
                self.assertEqual([x for x in after.stderr.splitlines() if not x.startswith(b"RVPORT_KB_PROGRESS ")],
                                 before.stderr.splitlines())
                for name, data in files.items():
                    self.assertTrue(data==(output/name).read_bytes(),name)
                events = records(after.stderr)
                starts = [e.get("substage", e["stage"]) for e in events if e["kind"]=="start"]
                self.assertEqual(starts, ("workspace knowledge frontend normalizer analyzer evidence_graph "
                    "entity_index relations proof_paths build_selection test_assets test_content test_selection "
                    "architecture_family function_multiversion candidate_usage detector classifier assessor "
                    "projector output").split())
                finishes = [e.get("substage", e["stage"]) for e in events if e["kind"] == "finish"]
                self.assertEqual(finishes, [s for s in starts if s not in ("analyzer", "evidence_graph")])
                self.assertEqual(events[-1]["kind"],"finish")
                self.assertEqual(next(e["processed"] for e in events if e["stage"]=="frontend" and "processed" in e),2)
                self.assertEqual(events[-1]["processed"], sum(map(len,files.values())))
                print(schema, len(events), "events", list(files))

    def test_signal(self):
        code = """from kb_scanner.scratch import scratch
import time
with scratch([],print) as d:
 print(d,flush=True)
 time.sleep(60)
"""
        with tempfile.TemporaryDirectory() as root:
            children = []
            try:
                for i in range(2):
                    path = Path(root,str(i))
                    path.mkdir(mode=0o700)
                    proc = subprocess.Popen([sys.executable,"-c",code],stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                                            env=dict(os.environ,KB_SCANNER_SCRATCH_PARENT=str(path)))
                    children.append(proc)
                    folder = Path(proc.stdout.readline().decode().strip())
                    self.assertTrue(folder.is_relative_to(path))
                children[0].terminate()
                children[0].communicate(timeout=5)
                self.assertFalse(list(Path(root,"0").glob("*/run-*")))
                self.assertTrue(folder.exists())
                children[1].kill()
                children[1].communicate(timeout=5)
                self.assertEqual(children[1].returncode,-signal.SIGKILL)
                self.assertTrue((folder/".owner").exists())
            finally:
                for child in children:
                    child.kill()
                    child.communicate()
