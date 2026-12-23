"""在独立 Compose 上通过旧版业务 API 构造可迁移数据。"""
import hashlib
import json
from pathlib import Path
import secrets
import time
import uuid
from kb_exclusion_acceptance import client_type


def keyed():
    return {"Idempotency-Key": str(uuid.uuid4())}


def run(client, name):
    root = "/api/projects"
    pid = client.request(root, {"name": name, "sourceArch": "x86", "targetArch": "riscv64"})["id"]
    base = root + "/" + pid
    source = client.archive(pid, {"src/keep.c": "#include <immintrin.h>\n__m256 f(__m256 a){return _mm256_add_ps(a,a);}\n"})
    if source.get("taskId"):
        assert client.task(source["taskId"])["status"] == "SUCCEEDED"
    start = time.monotonic()
    task = client.request(base + "/kb-scans", {})
    done = client.task(task["id"])
    assert done["status"] == "SUCCEEDED", done.get("errorCode")
    elapsed = time.monotonic() - start
    scan = client.request(base + "/kb-scans/latest")["currentResult"]["id"]
    url = "/api/kb-scans/" + scan + "/findings?pageSize=10"
    start = time.monotonic()
    with client.http.open("http://backend:8080" + url, timeout=60) as response:
        body = response.read()
    result = {"project": pid, "scan": scan, "scanSeconds": elapsed, "listBytes": len(body),
              "listSeconds": time.monotonic()-start, "candidates": json.loads(body)["data"]["total"]}
    print(json.dumps(result), flush=True)
    report = base + "/reports/evaluation"
    start = time.monotonic()
    ready = client.request(report + "/readiness")
    job = client.request(report, {"sourceRevisionId": ready["sourceRevisionId"], "mode": "STANDARD",
                                  "selectionToken": ready["selectionToken"]}, headers=keyed())
    assert client.task(job["id"])["status"] == "SUCCEEDED"
    result.update(report=job["reportId"], reportSeconds=time.monotonic()-start)
    work = "/api/reports/" + job["reportId"]
    start = time.monotonic()
    for _ in range(2):
        page = client.request(work + "/review-items?pageSize=50")
        if not page["items"]:
            break
        version = page["draftVersion"]
        changes = [{"id": row["id"], "action": "INCLUDE"} for row in page["items"]]
        updated = client.request(work + "/review-items", {"expectedVersion": version, "items": changes},
                                 "PATCH", keyed())
        version = updated["draftSummary"]["version"]
        if updated["draftSummary"]["pendingReviewCount"]:
            break
        confirmation = client.request(work + "/fix-list-confirmations", {"expectedVersion": version}, headers=keyed())
        result.setdefault("confirmations", []).append(confirmation["itemCount"])
        if len(result["confirmations"]) == 1:
            client.request(work + "/review-items", {"expectedVersion": version, "items": [
                {"id": changes[0]["id"], "action": "EXCLUDE", "reason": "复核演练", "reasonEn": "Review test"}]},
                "PATCH", keyed())
    result["confirmSeconds"] = time.monotonic()-start
    with client.http.open("http://backend:8080" + work + "/download?format=json", timeout=90) as response:
        result["reportSha256"] = hashlib.file_digest(response, "sha256").hexdigest()
    return result


def main(secret):
    session = client_type()("kbr-" + secrets.token_hex(4))
    session.request("/api/auth/login", {"username": "admin", "password": secret.read_text() if secret.exists() else "admin123"})
    if not secret.exists():
        password = "Local!7" + secrets.token_hex(4)
        session.request("/api/auth/change-password", {"currentPassword": "admin123", "newPassword": password})
        secret.touch(mode=0o600)
        secret.write_text(password)
    print(json.dumps(run(session, "storage-" + secrets.token_hex(3))))


if __name__ == "__main__":
    main(Path("/tmp/kbr-local"))
