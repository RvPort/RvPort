import importlib.util
from pathlib import Path
from unittest.mock import patch
import pytest
import io
from types import SimpleNamespace

spec = importlib.util.spec_from_file_location("kb_exclusion_acceptance", Path(__file__).parents[1] / "fixtures/kb_exclusion_acceptance.py")
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)


class FakeClient:
    def __init__(self, imported=False):
        self.index = -1
        self.imported = imported
        self.invalid = False
        self.history = {}
        self.http = SimpleNamespace(open=lambda *args, **kwargs: io.BytesIO(b'id: 1\nevent: task\ndata: {}\n\nid: 6\n'))
    def request(self, path, body=None, **kwargs):
        if path == "/api/projects": return {"id": "project"}
        if path.endswith("/kb-scans/latest"):
            result = {"result": {"id": str(self.index), "summary": {"coverage": {"scanScope": {
                "prunedDirectoryCount": [1, 3, 4][self.index], "excludedDescendantFileCount": None,
                "analyzedFileCount": None, "denominatorKnown": False, "reasonCodes": ["EMPTY_SCAN_SCOPE"]}}}}}
            self.history[str(self.index)] = result["result"]
            result["currentResult"] = result["result"]
            return result
        if "/api/kb-scans/" in path:
            scan = path.split("/")[3]
            if "/findings" in path:
                paths = [["src/keep.c", "lib/drivers/kept.c", "dpdk/drivers/wrapped.c"], ["src/keep.c"], []][self.index]
                return {"items": [{"filePath": p} for p in paths], "total": len(paths)}
            return self.history[scan]
        if path.endswith("/download?format=json"):
            return {"sources": [{"type": "KB_FINDING", "coverage": self.history[str(self.index)]["summary"]["coverage"]}]}
        if path.endswith("/overview"): return {"latestTaskEventId": 6}
        if path.endswith("/tasks"):
            return {"total": 6}
        if path.endswith("/kb-scans"):
            if kwargs.get("expected") == 400:
                self.invalid = True
            else:
                assert "excludeDirectoryNames" not in body
                self.index += 1
            return {"id": "scan-task"}
        if path.endswith("/readiness"):
            return {"canGenerateStandard": True, "sourceRevisionId": "source", "selectionToken": "fixed"}
        if path.endswith("/evaluation"):
            assert kwargs["headers"]["Idempotency-Key"]
            return {"id": "report-task", "reportId": "report"}
        return {}
    def archive(self, project, files):
        assert "drivers/CMakeLists.txt" in files
        return {"taskId": "import"} if self.imported else {}
    def task(self, task):
        return {"status": "SUCCEEDED"}


def test_complete_flow_and_old_api_only(tmp_path):
    for imported in (False, True):
        client = FakeClient(imported)
        with patch.object(fixture, "Path", return_value=tmp_path / "private-password"):
            result = fixture.run(client)
        assert set(result["cases"]) == {"exact", "selected", "empty"}
        assert result["projectId"] == "project" and client.invalid
    assert fixture.client_type().__name__ == "Client"


def test_summary_shapes_fail_closed_and_assert_real_counts():
    for value in ({"summary": {}}, {"data": {"summary": {}}}, {"result": {"summary": {}}}, {"currentResult": {"summary": {}}}):
        assert fixture.summary_of(value) == {}
    with pytest.raises(KeyError): fixture.summary_of({})
    for field, bad in (("prunedDirectoryCount", 9), ("excludedDescendantFileCount", 0), ("analyzedFileCount", 1), ("denominatorKnown", True)):
        scope = {"prunedDirectoryCount": 1, "excludedDescendantFileCount": None, "analyzedFileCount": None, "denominatorKnown": False}
        scope[field] = bad
        with pytest.raises(AssertionError): fixture.assert_scope({"coverage": {"scanScope": scope}}, 1)


def test_main_emits_only_result_file(tmp_path):
    output = tmp_path / "result.json"
    with patch.object(fixture, "client_type", return_value=lambda name: FakeClient()), patch.object(fixture, "Path", return_value=output):
        fixture.main()
    assert '"projectId": "project"' in output.read_text()

def test_sse_requires_bounded_events_and_requested_cursor():
    for data in (b"", b"id: 2\n", b"x" * 8193, b"event: heartbeat\n" * 4096):
        client = SimpleNamespace(http=SimpleNamespace(open=lambda *args, **kwargs: io.BytesIO(data)))
        with pytest.raises(AssertionError): fixture.verify_events(client, "project", 6)
