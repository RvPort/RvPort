"""独立 Docker 内的确定性排除规模夹具及单次真实 CLI 测量入口。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import resource
import subprocess
import sys
import time
from unittest.mock import patch


SOURCE = "int normal_function(void) { return 0; }\n"
AVX = "#include <immintrin.h>\n__m256 add(__m256 a, __m256 b) { return _mm256_add_ps(a,b); }\n"


def generate(root, excluded, authorized=1000):
    if root.exists() or excluded < 0 or authorized < 1:
        raise ValueError("Fixture root must be new and counts valid")
    (root / "src").mkdir(parents=True)
    for index in range(authorized):
        (root / "src" / f"unit{index:04}.c").write_text(AVX if index == 0 else SOURCE)
    for index in range(excluded):
        directory = root / "drivers" / f"group{index // 100:04}"
        directory.mkdir(exist_ok=True, parents=True)
        (directory / f"excluded{index:06}.c").write_text(AVX)
    identity = hashlib.sha256(json.dumps(["exclusion-scale-v1", excluded, authorized, SOURCE, AVX], separators=(",", ":")).encode()).hexdigest()
    return {"version": "exclusion-scale-v1", "fixtureSha256": identity, "authorized": authorized, "excluded": excluded}


def inspect(root, expected=1000):
    from kb_scanner.core import ScanRequest
    from kb_scanner.adapters.cli import StagedContextFactory
    from kb_scanner.frontends.build import ProjectWorkspaceCollector
    rules = Path(__file__).resolve().parents[1] / "rulesets/riscv-porting"
    context = StagedContextFactory().build(ScanRequest(str(root), str(rules), "/tmp/unused-scope-output", excludes=("drivers",)))
    if context.value is None:
        raise AssertionError("Context unavailable")
    original = os.scandir
    visits = []
    def observe(path):
        relative = Path(path).relative_to(root).as_posix()
        if relative == "drivers" or relative.startswith("drivers/"):
            raise AssertionError("Pruned subtree traversed")
        visits.append(relative)
        return original(path)
    with patch("kb_scanner.discovery.os.scandir", observe):
        result = ProjectWorkspaceCollector().collect(context.value)
    if result.value is None or len(result.value.files) != expected or len(visits) != len(set(visits)):
        raise AssertionError("Scope or traversal mismatch")
    return {"files": len(result.value.files), "visits": visits, "scope": result.value.scan_scope,
            "manifestSha256": hashlib.sha256("\n".join(result.value.files).encode()).hexdigest()}


def measure(root, output, rules):
    output.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    command = [sys.executable, "-m", "kb_scanner", "scan", "--input", str(root), "--rules", str(rules),
               "--output", str(output), "--exclude", "drivers", "--format", "json"]
    with (output / "process.log").open("w") as log:
        process = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=False)
    elapsed = time.monotonic() - started
    result = output / "scan-result.json"
    if process.returncode != 0 or not result.is_file():
        raise AssertionError(f"CLI failed: exit={process.returncode}; see process.log")
    payload = json.loads(result.read_text())
    return {"elapsedSeconds": elapsed, "peakRssKiB": resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
            "exitCode": process.returncode, "summary": payload["summary"],
            "findingsSha256": hashlib.sha256(json.dumps(payload["findings"], sort_keys=True).encode()).hexdigest()}


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("generate", "inspect", "measure"))
    parser.add_argument("root", type=Path)
    parser.add_argument("--excluded", type=int, default=1000)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--rules", type=Path, default=Path("rulesets/riscv-porting"))
    args = parser.parse_args(argv)
    if args.mode == "generate":
        result = generate(args.root, args.excluded)
    elif args.mode == "inspect":
        result = inspect(args.root)
    else:
        if args.output is None:
            parser.error("measure requires --output")
        result = measure(args.root, args.output, args.rules)
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
