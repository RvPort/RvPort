"""真实 CLI 范围回归；与隔离单元覆盖率分开执行。"""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


class ExclusionScopeComponentTests(unittest.TestCase):
    def test_cli_targets_compile_database_dependency_and_v1_v2(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw) / "project"
            content = {
                "src/main.c": '#include "vendor/defs.h"\nint f(void){return PROJECT_VALUE;}\n',
                "vendor/defs.h": '#define PROJECT_VALUE 1\n',
                "drivers/excluded.c": '#include <immintrin.h>\n__m256 excluded(__m256 a,__m256 b){return _mm256_add_ps(a,b);}\n',
                "drivers/CMakeLists.txt": 'add_compile_options(-mavx2)\n',
                "lib/drivers/kept.c": 'int kept(void){return 1;}\n',
                "package/drivers/wrapped.c": 'int wrapped(void){return 1;}\n',
                "src/other.rs": 'pub fn other() -> i32 {1}\n',
                "src/other.go": 'package other\nfunc F() int {return 1}\n',
                "src/Other.java": 'class Other { int f(){return 1;} }\n',
                "src/other.py": 'def f():\n    return 1\n',
                "src/other.S": 'nop\n',
            }
            for name, text in content.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
            database = root / "compile_commands.json"
            database.write_text(json.dumps([
                {"directory": str(root), "file": "drivers/excluded.c", "arguments": ["clang", "-mavx2", "-DLEAK=1", "-c", "drivers/excluded.c"]},
                {"directory": str(root), "file": "src/main.c", "arguments": ["clang", "-I.", "-c", "src/main.c"]},
            ]))
            for schema, enhanced in (("2.0", True), ("1.0", False)):
                output = Path(raw) / schema
                command = [sys.executable, "-m", "kb_scanner", "scan", "--input", str(root), "--rules", str(ROOT / "rulesets/riscv-porting"),
                           "--output", str(output), "--exclude", "", "--exclude-path", "./drivers/", "--exclude-path", "vendor",
                           "--language", "c,cpp,rust,go,java,python,asm", "--schema-version", schema]
                if enhanced:
                    command += ["--compile-commands", str(database)]
                else:
                    database.unlink()
                process = subprocess.run(command, capture_output=True, text=True, timeout=90)
                self.assertEqual(0, process.returncode, process.stderr[-3000:])
                payload = json.loads((output / "scan-result.json").read_text())
                scope = payload["summary"]["extensions"]["org.rvport.kb-scanner.scan-scope"]
                self.assertEqual(2, scope["prunedDirectoryCount"])
                self.assertEqual(9 if enhanced else 8, scope["authorizedFileCount"])
                for finding in payload["findings"]:
                    serialized = json.dumps(finding)
                    self.assertNotIn("drivers/excluded.c", serialized)
                    self.assertNotIn("-DLEAK=1", serialized)
                self.assertTrue((output / "scan-report.html").is_file())
                self.assertTrue((output / "scan.log").is_file())

    def test_invalid_explicit_rule_has_bounded_diagnostic_and_no_success_artifact(self):
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            output = root / "out"
            command = [sys.executable, "-m", "kb_scanner", "scan", "--input", str(root), "--rules", str(ROOT / "rulesets/riscv-porting"),
                       "--output", str(output), "--exclude-path", "../secret-token"]
            process = subprocess.run(command, capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, process.returncode)
            records = [json.loads(line.removeprefix("RVPORT_KB_DIAGNOSTIC ")) for line in process.stderr.splitlines() if line.startswith("RVPORT_KB_DIAGNOSTIC ")]
            self.assertTrue(any(item["code"] == "input-invalid" and item["severity"] == "FATAL" for item in records))
            self.assertNotIn("secret-token", json.dumps(records))
            self.assertFalse((output / "scan-result.json").exists())
