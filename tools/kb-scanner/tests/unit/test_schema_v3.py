import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import Mock, patch
import jsonschema

from kb_scanner.core import SourceLocation, SourceSpan, CompletionStatus
from kb_scanner.intermediate import IntermediateStore
from kb_scanner.working_set import MemoryBudget, ResourceFailure
from kb_scanner.source_manifest import SourceManifest
from kb_scanner.projection.versioned import VersionedReportProjector
from kb_scanner.projection.v3.canonical import canonical, reference
from kb_scanner.projection.v3.location import LocationState, LocationProjector, ReferenceValidator
from kb_scanner.projection.v3.dictionary import Dictionary, compact
from kb_scanner.projection.v3.projector import SchemaV3ReportProjector, _extension
from kb_scanner.projection.v2.memo import ProjectionMemo
from kb_scanner.projection.publisher import AtomicArtifactPublisher
from tests.unit.schema_v2_projection.support import context, graph_with_source, report, ROOT


class V3Tests(TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "a.c"
        self.path.write_bytes("中😀z\r\n\r\nx".encode())

    def test_vectors(self):
        nums = [0., -0., -1.5, 1e-6, 1e-7, 1e20, 1e21, 1., 1.23e16, 1.5e-5]
        self.assertEqual(b'[0,0,-1.5,0.000001,1e-7,100000000000000000000,1e+21,1,12300000000000000,0.000015]', canonical(nums))
        self.assertEqual('{"😀":null,"\ue000":true}', canonical({"\ue000":True,"😀":None}).decode())
        for invalid in (2**53, float("nan"), "\ud800"):
            with self.assertRaises(ValueError):
                canonical(invalid)
        with self.assertRaises(ValueError):
            reference("node", b"")
        self.assertNotEqual(reference("step", b"{}"),reference("edge", b"{}"))

    def test_large_diagnostic_keeps_bytes_and_streams_refs(self):
        from kb_scanner.projection.v2.models import TypedRef, V2Diagnostic
        from kb_scanner.projection.v2.pages import _json
        from kb_scanner.projection.v3.dictionary import view
        from kb_scanner.projection.v3.projector import _diagnostic
        item = V2Diagnostic(id="d", code="graph.unresolved-macro", stage="analyzer",
                            severity="medium", status="complete", count=2000,
                            refs=(TypedRef(kind="relation", id="中文", producer="macro"),)*2000,
                            findingIds=("a","b"))
        self.assertLess(max(map(len, _diagnostic(item))), 128)
        self.assertEqual(_json(view(item)),b"".join(_diagnostic(item)))

    def test_files(self):
        m = SourceManifest(self.root, ["a.c"])
        self.assertEqual(64, len(m.verify()))
        for invalid in ("", "../x", "C:/x", "f\\z", "/x", "y/./a", "a\0q"):
            with self.assertRaises(ValueError):
                m.include(invalid)
        (self.root / "é").touch()
        m.include("é")
        with self.assertRaises(ValueError):
            m.include("e\u0301")
        (self.root / "sym").symlink_to(self.path)
        with self.assertRaises(ValueError):
            m.include("sym")
        self.path.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            m.verify()
        with self.assertRaises(ValueError):
            m.read(self.path)

    def test_bounds(self):
        m = SourceManifest(self.root, [])
        def locate(filename, line, start, end, last=None, **kwargs):
            if filename not in m.entries:
                (self.root / filename).write_bytes(self.path.read_bytes())
            p = LocationProjector(m, **kwargs)
            span = SourceSpan(SourceLocation(filename,line,start),SourceLocation(filename,last or line,end))
            return p.project(span)
        self.assertEqual(8, locate("Makefile",1,1,3).span.end.column)
        self.assertEqual(9, locate("a.s",1,1,3).span.end.column)
        self.assertEqual(9, locate("a.pyx",1,1,3).span.end.column)
        self.assertEqual(3, locate("z.pyx",11,1,2).span.start.line)
        self.assertEqual("unavailable", locate("z.pyx",90,1,2).context.status)
        self.assertEqual("partial", locate("Makefile",1,20,23).context.status)
        self.assertEqual(2, locate("a.c",1,1,1,2).span.end.line)
        self.assertEqual("partial", locate("a.c",1,1,1,3).context.status)
        self.assertEqual("unavailable", locate("a.c",99,1,3).context.status)
        self.assertEqual("complete", locate("a.c",1,1,8).context.status)
        self.assertEqual(("context_budget_exceeded",),locate("a.c",1,1,2,max_lines=1).context.reasonCodes)
        self.path.write_bytes(b"\xff")
        self.assertEqual("unavailable", locate("x.c",1,1,2).context.status)
        with self.assertRaises(ValueError):
            ReferenceValidator(m)._source(report().findings[0].fact.primaryLocation)
        with self.assertRaises(ValueError):
            LocationState(status="partial", budget=LocationProjector(m)._budget(False))

    def test_pages(self):
        m = SourceManifest(self.root, ["a.c"])
        with IntermediateStore(self.root, MemoryBudget(2**31), batch_rows=1) as store:
            p = LocationProjector(m)
            span = SourceSpan(SourceLocation("a.c",1,1),SourceLocation("a.c",1,4))
            first = p.project(span)
            with patch.object(p, "_reader", side_effect=AssertionError):
                same_file = p.project(SourceSpan(SourceLocation("a.c",3,1),SourceLocation("a.c",3,2)))
                self.assertEqual(3, same_file.span.start.line)
            p.release_batch()
            self.assertIs(first,p.project(span))
            d, memo = Dictionary(store), ProjectionMemo()
            with self.assertRaises(ValueError):
                list(d.rows("step"))
            item = report().findings[0].evidenceChain.steps[0].model_copy(update={"extensions":None})
            variant = item.model_copy(update={"extensions":{"org.rvport.kb-scanner.source-chain":{"incoming":[1]}}})
            with store.write():
                key = d.intern("step",item,memo)
                self.assertEqual(key,d.intern("step",item,memo))
                self.assertNotEqual(key,d.intern("step",variant,memo))
                store.budget.cache.trim()
                self.assertEqual(key,d.intern("step",item,memo))
                with self.assertRaises(ValueError), patch("kb_scanner.projection.v3.dictionary.reference",return_value=key):
                    d.intern("step",variant,memo)
            self.assertEqual(2,len(list(d.rows("step"))))
            store.db.execute(f"UPDATE {d.table} SET payload=X'00'")
            with self.assertRaises(ValueError):
                list(d.rows("step"))
            self.assertGreater(store.commits, 1)

    def test_contract_and_projector(self):
        args = graph_with_source(self.root)
        ctx = context(self.root, version="3.0")
        v3 = Mock()
        VersionedReportProjector(v3=v3).project(ctx,1)
        v3.project.assert_called_once_with(ctx,1)
        selector = VersionedReportProjector(v2=Mock(side_effect=AssertionError))
        with patch("kb_scanner.projection.v2.projector.SchemaV2ReportProjector.project",side_effect=AssertionError):
            result = selector.project(ctx,*args[1:])
            self.assertEqual(CompletionStatus.COMPLETE,result.status,result.diagnostics)
        payload = json.loads((ctx.output_dir/"scan-result.json").read_text())
        schema = json.loads((ROOT/"schemas/scan-result-v3.schema.json").read_text())
        jsonschema.validate(payload,schema)
        self.assertEqual(1,len(payload["findings"]))
        self.assertNotIn("highlights",json.dumps(payload))
        fixture = json.loads((ROOT/"tests/fixtures/schema-v3/v3.json").read_text())
        jsonschema.validate(fixture,schema)
        source = fixture["findings"][0]["fact"]["primaryLocation"]
        extension = {"x":[source,{"extra":[1,2]}]}
        self.assertEqual(extension,json.loads(b"".join(_extension(extension))))
        self.assertEqual(extension,compact(extension))
        with IntermediateStore(self.root, MemoryBudget(2**31)):
            self.assertEqual(CompletionStatus.COMPLETE,selector.project(ctx,*args[1:]).status)
        with patch.object(SchemaV3ReportProjector,"_project",side_effect=ValueError("private path")):
            failed = selector.project(ctx,*args[1:])
            self.assertEqual(CompletionStatus.FAILED,failed.status)
            self.assertNotIn("private path",str(failed.diagnostics))
        with self.assertRaises(MemoryError),patch.object(SchemaV3ReportProjector,"_project",side_effect=MemoryError):
            selector.project(ctx,*args[1:])

    def test_multiple_diagnostic_items_keep_their_order(self):
        from kb_scanner.core import Diagnostic, DiagnosticSeverity
        args = graph_with_source(self.root)
        ctx = context(self.root, version="3.0")
        diags = [Diagnostic(code, "analyzer", DiagnosticSeverity.WARNING, "warning")
                 for code in ("analysis.last","analysis.first")]
        result = SchemaV3ReportProjector().project(ctx,*args[1:-1],diags)
        self.assertEqual(CompletionStatus.COMPLETE,result.status,result.diagnostics)
        data = json.loads((ctx.output_dir/"scan-result.json").read_text())
        self.assertEqual(["analysis.first","analysis.last"],[d["code"] for d in data["diagnostics"]])

    def test_atomic_interrupt(self):
        target = self.root / "old"
        target.write_bytes(b"prior")
        def stop():
            yield b"chunk"
            raise KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            AtomicArtifactPublisher().publish(self.root,{"old":stop()})
        self.assertEqual(b"prior",target.read_bytes())
        with self.assertRaises(OSError),patch.object(Path,"open") as stream:
            stream.return_value.__enter__.return_value.write.return_value=0
            AtomicArtifactPublisher().publish(self.root,{"old":b"new"})
        self.assertEqual({"a.c","old"}, {p.name for p in self.root.iterdir()})
