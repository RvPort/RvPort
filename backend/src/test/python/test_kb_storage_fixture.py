import hashlib
import io
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "fixtures"))
import kb_storage_fixture as fixture
import kb_storage_history as history


class StorageFixtureTests(unittest.TestCase):
    def test_login_and_resume(self):
        import tempfile
        with tempfile.TemporaryDirectory() as folder, patch.object(history, "client_type") as factory, \
                patch.object(history, "run", return_value={}) as generate:
            secret = Path(folder) / "test"
            client = factory.return_value.return_value
            history.main(secret)
            self.assertEqual(client.request.call_args.args[0], "/api/auth/change-password")
            self.assertEqual(secret.read_text(), client.request.call_args.args[1]["newPassword"])
            history.main(secret)
            self.assertEqual(client.request.call_args.args[0], "/api/auth/login")
            self.assertEqual(client.request.call_args.args[1]["password"], secret.read_text())
            self.assertEqual(generate.call_count, 2)

    def test_history(self):
        from unittest.mock import Mock
        for rows, pending, expected in [([], 0, None), ([{"id": "a"}], 5, None), ([{"id": "a"}], 0, [1, 1])]:
            client = Mock()
            client.archive.return_value = {"taskId": "upload"} if rows else {}
            client.task.return_value = {"status": "SUCCEEDED"}
            client.request.return_value = {"id": "sample", "currentResult": {"id": "run"},
                "sourceRevisionId": "revision", "selectionToken": "token", "reportId": "report",
                "items": rows, "draftVersion": 1, "draftSummary": {"version": 2, "pendingReviewCount": pending},
                "itemCount": 1}
            client.http.open.side_effect = [io.BytesIO(b'{"data":{"total":1}}'), io.BytesIO(b"report")]
            result = history.run(client, "example")
            self.assertEqual(result.get("confirmations"), expected)
            self.assertEqual(result["reportSha256"], hashlib.sha256(b"report").hexdigest())
        self.assertNotEqual(history.keyed(), history.keyed())

    def test_dimensions(self):
        for count, positions, target in [(0, 0, 0), (10, 27, 0), (1, 3, 131072)]:
            buf = io.BytesIO()
            digest = fixture.generate(buf, count, positions, target)
            self.assertEqual(hashlib.sha256(buf.getvalue()).hexdigest(), digest)
            result = json.loads(buf.getvalue())
            items = result["findings"]
            self.assertEqual(len(items), count)
            self.assertEqual(sum(len(i["occurrences"]) for i in items), positions)
            self.assertEqual(sum(i["conclusion"]["actionable"] for i in items), result["summary"]["issues"])
            if target:
                self.assertLess(abs(buf.tell()-target), 4)
            for item in items:
                self.assertEqual(item["occurrences"][0]["id"], item["primaryOccurrenceId"])
                self.assertEqual(item["evidenceChain"]["edges"][0]["toStepId"], "b")

    def test_bad_dimensions(self):
        for dims in [(-1, 0), (0, 1), (2, 1), (1, 1, -1)]:
            with self.assertRaises(ValueError):
                fixture.generate(io.BytesIO(), *dims)

    def test_output(self):
        import tempfile
        with tempfile.TemporaryDirectory() as folder, patch.object(Path, "read_text", return_value="10 25"):
            fixture.main(["--output", folder])
            self.assertEqual(json.loads((Path(folder) / "scan-result.json").read_bytes())["summary"]["findings"], 10)
