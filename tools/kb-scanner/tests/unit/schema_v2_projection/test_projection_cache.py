"""报告只读索引及跨批复用的语义、预算和错误边界。"""
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
import unittest
from unittest.mock import patch

from kb_scanner.core import Relation, stable_id
from kb_scanner.graph.catalog import Nodes, Edges, Layer
from kb_scanner.intermediate import IntermediateStore
from kb_scanner.projection.v2.chain import EvidenceChainBuilder
from kb_scanner.projection.v2.context import SourceContextProjector
from kb_scanner.projection.v2.endpoints import indexed_relations
from kb_scanner.projection.v2.index import SnapshotIndex
from kb_scanner.projection.v2.memo import ProjectionMemo
from kb_scanner.projection.v2.pages import _encoded, _json
from kb_scanner.projection.v2.source_chain import Arc, SourceChainIndex, _StoredArcs, _endpoint
from kb_scanner.projection.v2.validation import V2ReferentialIntegrityValidator, V2ValidationError
from kb_scanner.spool import put, RecordIndex, Records
from kb_scanner.working_set import ResourceFailure
from tests.unit.evidence_graph.support import file, evidence
from tests.unit.test_memory_bounded import budget
from .support import graph_with_source


class ProjectionCacheTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.store = self.enterContext(IntermediateStore(self.root, budget()))
        self.budget = self.store.budget

    def test_epoch_pressure_oversized_and_unavailable_cache(self):
        memo = ProjectionMemo()
        memo.put("x", 1, 64)
        self.assertEqual(1, memo.get("x"))
        self.assertIsNone(ProjectionMemo().get("x"))
        self.budget.pressure = True
        self.assertIsNone(memo.get("x"))
        memo.put("z", 1, 64)
        self.budget.pressure = False
        self.assertIsNone(memo.get("z"))
        memo.put("large", 1, self.budget.cache.capacity)
        self.assertIsNone(memo.get("large"))
        with patch.object(self.budget.cache, "borrow", side_effect=ResourceFailure("working-set-exhausted")):
            memo.put("pinned", 1, 64)
        self.assertIsNone(memo.get("pinned"))
        with patch.object(self.budget.cache, "borrow", side_effect=ResourceFailure("scratch-invalid")):
            with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
                memo.put("invalid", 1, 64)

    def test_raw_adjacency_replays_each_filter_and_keeps_direction_order_and_empty_rows(self):
        table = _StoredArcs(self.store)
        for i, (branch, owner) in enumerate(((None, None), (None, "m"), ("x", None), ("m", "z"))):
            table.add(Arc("a", "b", "calls", (str(i),)), branch, owner)
        table.seal()
        def read(anchor, inv=None, incoming=False, node="a"):
            return [a.relation_ids[0] for a in table.adjacent(node, incoming, anchor, inv)]
        sql = []
        self.store.db.set_trace_callback(sql.append)
        self.assertEqual(["0", "1", "2"], read("x"))
        self.assertEqual(["0", "1", "3"], read("y", "m"))
        self.assertEqual(["0"], read("y", "z"))
        self.assertEqual([], read("x", incoming=True))
        self.assertEqual([], read("y", incoming=True))
        self.assertEqual(["0", "1", "2", "3"], read("x", "m", True, "b"))
        self.assertEqual(3, sum("SELECT src,dst" in s for s in sql))
        self.budget.cache.trim()
        self.assertEqual(["0", "1", "3"], read("y", "m"))
        self.budget.pressure = True
        self.assertEqual(["0", "1", "3"], read("y", "m"))
        self.budget.pressure = False
        self.budget.cache.trim()
        self.budget.cache.capacity = 2048
        self.assertEqual(["0"], read("y", "z"))
        self.assertEqual(0, self.budget.cache.used)

    def test_fanout_rolls_back_to_stream(self):
        table = _StoredArcs(self.store)
        for i in range(513):
            table.add(Arc("a", "b", "calls", (str(i),)), None, None)
        table.seal()
        self.assertEqual([str(i) for i in range(513)],
                         [a.relation_ids[0] for a in table.adjacent("a", False, "e", None)])
        self.assertEqual(0, self.budget.cache.used)

    def test_immutable_steps_and_source_are_reused_but_content_and_context_are_checked(self):
        ctx, _, knowledge, frontend, facts, analysis, detections, classes, assessments, _ = graph_with_source(self.root)
        source = SourceContextProjector(ctx.input_root)
        index = SnapshotIndex.build(knowledge, frontend, facts, analysis, detections, classes, assessments)
        builder = EvidenceChainBuilder(index, knowledge, source)
        item = frontend.evidence[0]
        first = builder._evidence_step(item)
        builder.release_batch()
        source.release_batch()
        self.assertIs(first, builder._evidence_step(item))
        self.assertIs(first.source, source.project(item.location))
        validator = V2ReferentialIntegrityValidator()
        validator._source(first.source)
        validator._source(first.source)
        with self.assertRaises(V2ValidationError):
            validator._source(first.source.model_copy(update={"file": "../escape"}))
        wire = ProjectionMemo()
        self.assertEqual(_json(first.model_dump(mode="json", exclude_none=True)), _encoded(first, wire))
        with patch("kb_scanner.projection.v2.pages._json", side_effect=AssertionError):
            self.assertTrue(_encoded(first, wire))
        dynamic = first.model_copy(update={"extensions": {"org.rvport.kb-scanner.test": {"path": 1}}})
        before = _encoded(dynamic, wire)
        dynamic.extensions["org.rvport.kb-scanner.test"]["path"] = 2
        self.assertNotEqual(before, _encoded(dynamic, wire))
        self.assertNotEqual(_encoded(first, wire), _encoded(dynamic, wire))
        self.budget.cache.trim()
        self.assertEqual(_encoded(first, None), _encoded(first, wire))
        source.release_batch()
        builder.release_batch()
        (ctx.input_root / "src/main.c").write_text("modified", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "source changed"):
            builder._evidence_step(item)

    def test_physical_index_batches_respect_latest_layer_facts_and_corruption(self):
        base = file("main.c")
        a = evidence(base, "call_expression", "foo", 1)
        b = evidence(base, "inline_asm", "bar", 2)
        with self.store.write() as gen:
            put(self.store, gen, a)
        records = RecordIndex(Records(self.store, gen, extra=(b,)))
        nodes = Nodes(self.store)
        nodes[base.id] = replace(base, properties={"sourceEvidenceId": a.id})
        other = replace(file("other.c"), properties={"factId": "fact"})
        nodes[other.id] = other
        nodes.seal()
        layer = Layer(nodes)
        layer[base.id] = replace(base, properties={"sourceEvidenceId": b.id})
        layer.seal()
        edges = Edges(self.store)
        for i in range(3):
            edge = Relation(stable_id("e", i), "calls", base.id, other.id, (a.id,))
            edges[edge.id] = edge
        edges.seal()
        snapshot = NS(entities=layer, relations=edges, evidence=records,
                      facts={"fact": NS(evidence_ids=(a.id,))})
        self.budget.batch = 128
        rows = list(indexed_relations(snapshot, {"calls"}))
        self.assertEqual(sorted(edges), [r.id for r, _ in rows])
        self.assertEqual(3, len({id(d) for _, d in rows}))
        for _, mapping in rows:
            self.assertEqual({key: _endpoint(snapshot, key) for key in layer}, mapping)
        self.assertEqual(3, len(tuple(SourceChainIndex(snapshot).stored.adjacent("e:" + a.id, True, a.id, None))))
        snapshot.facts = {}
        self.assertNotIn(other.id, next(indexed_relations(snapshot, {"calls"}))[1])
        self.assertEqual({}, next(indexed_relations(snapshot, set()))[1])
        self.store.db.execute(f"UPDATE {layer.delta.name} SET digest=x'00'")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            list(indexed_relations(snapshot, {"calls"}))
