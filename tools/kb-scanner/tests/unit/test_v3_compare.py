from io import StringIO
import json
import unittest
from pathlib import Path
from unittest.mock import patch

from tests.performance.v3_compare import compare, Cursor, evaluate, main

ROOT = Path(__file__).resolve().parents[1] / "fixtures/schema-v3"


class CompareTests(unittest.TestCase):
    def test_semantics(self):
        with patch("builtins.print") as output:
            main([ROOT/"v2.json", ROOT/"v3.json"])
        seen = json.loads(output.call_args.args[0])
        self.assertEqual((14, 11), (seen["steps"], seen["unique_steps"]))
        for change in (
            lambda v: v["findings"].pop(),
            lambda v: v["findings"][0]["evidenceChain"]["stepRefs"].append("s:bad"),
            lambda v: v["steps"].reverse(),
            lambda v: v["steps"][0]["value"].update(id="changed"),
            lambda v: v.update(schemaVersion="4.0"),
            lambda v: v["scan"].update(sourceManifestSha256="bad"),
            lambda v: v["summary"].update(findings=0),
        ):
            v = json.loads((ROOT/"v3.json").read_text())
            change(v)
            with self.assertRaises(ValueError), (ROOT/"v2.json").open() as old:
                compare(old, StringIO(json.dumps(v)))
        with self.assertRaises(ValueError), (ROOT/"v3.json").open() as wrong, (ROOT/"v3.json").open() as new:
            compare(wrong, new)

    def test_stream(self):
        big = "字" * 150000
        self.assertEqual([("x", big)], list(Cursor(StringIO(json.dumps({"x":big}))).fields()))
        for value in ('{"x":1,"x":2}', '{"x":{"y":1,"y":0}}', '{}x', '{;', '[]', '{"a":'):
            with self.assertRaises(ValueError):
                list(Cursor(StringIO(value)).fields())

    def test_diagnostic(self):
        def refs(items):
            raw = json.dumps({"diagnostics":[{"code":"x","refs":items,"findingIds":[]}]})
            return list(Cursor(StringIO(raw)).fields())[0][1]["refs"]
        self.assertEqual(refs([{"x":1,"y":2}]), refs([{"y":2,"x":1}]))
        self.assertNotEqual(refs(["a","b"]), refs(["b","a"]))
        self.assertEqual(40000, refs(["多字节"]*40000)[0])
        with self.assertRaises(ValueError):
            list(Cursor(StringIO('{"diagnostics":[{"refs":[],"refs":[]}]}')).fields())

    def test_gate(self):
        a = dict(rss=123,limit=2**31,total=80,projection=40,size=500000000)
        b = dict(a,projection=28,size=350000000)
        evaluate([(a,b)]*3)
        for pairs in ([], *([(a, dict(b, **x))]*3 for x in
                       ({"limit":None},{"projection":29},{"total":81},{"size":350000001}))):
            with self.assertRaises(ValueError):
                evaluate(pairs)
