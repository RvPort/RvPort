"""仅供独立 Compose 验收；复用现有本地 HTTP 测试客户端，不连接 SSH。"""
import importlib.util
import json
import secrets
import uuid
import urllib.request
from pathlib import Path


def client_type():
    path = Path(__file__).parent / "optional_source_analysis/compose-acceptance.py"
    spec = importlib.util.spec_from_file_location("exclusion_http", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.Client


def summary_of(latest):
    result = latest.get("currentResult") or latest.get("result") or latest.get("data") or latest
    return result["summary"]


def assert_scope(summary, expected_pruned):
    scope = summary["coverage"]["scanScope"]
    assert scope["prunedDirectoryCount"] == expected_pruned, scope
    assert scope["excludedDescendantFileCount"] is None, scope
    assert scope["analyzedFileCount"] is None, scope
    assert scope["denominatorKnown"] is False, scope
    return scope


def verify_events(client, project, cursor):
    request = urllib.request.Request(f"http://backend:8080/api/projects/{project}/task-events?afterEventId=0",
                                     headers={"Accept": "text/event-stream"})
    observed = []
    with client.http.open(request, timeout=15) as stream:
        for _ in range(4096):
            line = stream.readline(8193)
            assert line and len(line) <= 8192, "Missing or oversized SSE event"
            if line.startswith(b"id:"):
                observed.append(int(line[3:].strip()))
                if observed[-1] >= cursor:
                    break
    assert observed and max(observed) >= cursor, "SSE cursor not reached"
    return {"eventCount": len(observed), "latestEventId": max(observed)}


def run(client):
    client.request("/api/auth/login", {"username": "admin", "password": "admin123"})
    password = "Local!" + secrets.token_hex(4)
    client.request("/api/auth/change-password", {"currentPassword": "admin123", "newPassword": password})
    credential = Path("/tmp/kb-exclusion-local-password")
    credential.touch(mode=0o600)
    credential.write_text(password)
    project = client.request("/api/projects", {"name": "kb-exclusion-acceptance", "sourceArch": "x86", "targetArch": "riscv64"})["id"]
    avx = "#include <immintrin.h>\n__m256 add(__m256 a, __m256 b){return _mm256_add_ps(a,b);}\n"
    files = {name: avx for name in ("src/keep.c", "drivers/excluded.c", "lib/drivers/kept.c", "dpdk/drivers/wrapped.c")}
    files["drivers/CMakeLists.txt"] = "add_compile_options(-mavx2)\n"
    archive = client.archive(project, files)
    if archive.get("taskId"):
        assert client.task(archive["taskId"])["status"] == "SUCCEEDED"
    results = {"projectId": project, "cases": {}}
    historical = []
    for name, body, pruned in (
        ("exact", {"excludePaths": ["drivers"]}, 1),
        ("selected", {"scanScope": {"mode": "PATHS", "paths": ["src/keep.c"]}}, 3),
        ("empty", {"excludePaths": ["src", "drivers", "lib", "dpdk"]}, 4),
    ):
        task = client.request(f"/api/projects/{project}/kb-scans", body)
        done = client.task(task["id"])
        assert done["status"] == "SUCCEEDED", (name, done.get("errorCode"))
        latest = client.request(f"/api/projects/{project}/kb-scans/latest")
        summary = summary_of(latest)
        scan_id = latest["currentResult"]["id"]
        findings = client.request(f"/api/kb-scans/{scan_id}/findings?pageSize=100")
        actual_paths = {item["filePath"] for item in findings["items"]}
        expected_paths = {"src/keep.c", "lib/drivers/kept.c", "dpdk/drivers/wrapped.c"} if name == "exact" else {"src/keep.c"} if name == "selected" else set()
        assert actual_paths == expected_paths, (name, actual_paths)
        assert findings["total"] == len(findings["items"]), findings["total"]
        historical.append((scan_id, summary["coverage"]))
        results["cases"][name] = {"taskId": task["id"], "scanId": scan_id, "findingCount": findings["total"], "scope": assert_scope(summary, pruned)}
        if name == "empty":
            assert "EMPTY_SCAN_SCOPE" in summary["coverage"]["scanScope"]["reasonCodes"]
        ready = client.request(f"/api/projects/{project}/reports/evaluation/readiness")
        assert ready["canGenerateStandard"], ready
        report = client.request(f"/api/projects/{project}/reports/evaluation", {
            "sourceRevisionId": ready["sourceRevisionId"], "mode": "STANDARD", "selectionToken": ready["selectionToken"],
            "baseReportId": ready.get("regenerationBaseReportId"), "expectedDraftVersion": ready.get("regenerationBaseDraftVersion")
        }, headers={"Idempotency-Key": str(uuid.uuid4())})
        assert client.task(report["id"])["status"] == "SUCCEEDED"
        results["cases"][name]["reportId"] = report["reportId"]
        document = client.request(f"/api/reports/{report['reportId']}/download?format=json")
        # 全排除没有逐条 report_inputs；范围证据始终保留在报告来源快照。
        source = next(source for source in document["sources"] if source["type"] == "KB_FINDING")
        assert source["coverage"]["scanScope"] == summary["coverage"]["scanScope"], "Report lost source coverage"
        client.request(f"/api/projects/{project}/overview")
    before = client.request(f"/api/projects/{project}/tasks")["total"]
    client.request(f"/api/projects/{project}/kb-scans", {"excludePaths": ["../bad"]}, expected=400)
    assert client.request(f"/api/projects/{project}/tasks")["total"] == before
    for scan_id, coverage in historical:
        assert client.request(f"/api/kb-scans/{scan_id}")["summary"]["coverage"] == coverage
    cursor = client.request(f"/api/projects/{project}/overview")["latestTaskEventId"]
    results["sse"] = verify_events(client, project, cursor)
    return results


def main():
    result = run(client_type()("kb-exclusion-admin"))
    Path("/out/compose-results.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
    print("KB exclusion Compose acceptance passed")


if __name__ == "__main__":
    main()
