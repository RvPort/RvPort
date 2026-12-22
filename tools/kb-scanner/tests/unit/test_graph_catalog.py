"""图记录、封存、列投影、跨代次引用与磁盘路径的单元契约。"""
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from kb_scanner.analyzers.evidence_graph import EvidenceGraphAnalyzer, GraphEntityIndexer, RelationBuilder
from kb_scanner.core import AnalysisSnapshot, NormalizedSnapshot, NormalizedFact, Relation, stable_id
from kb_scanner.detectors.demand import FactProofDemand, matching_facts
from kb_scanner.detectors.matchers import KnowledgeIndex
from kb_scanner.graph.catalog import GraphRows, Nodes, Edges, encode, restore
from kb_scanner.graph import catalog
from kb_scanner.graph.disk import DiskGraph
from kb_scanner.intermediate import IntermediateStore
from kb_scanner.spool import put, Records, valid_links, record_index
from kb_scanner.working_set import ResourceFailure
from tests.unit.evidence_graph.test_evidence_graph_analyzer import macro_fixture
from tests.unit.evidence_graph.support import file, context, evidence, knowledge
from tests.unit.test_memory_bounded import budget


class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.store = self.enterContext(IntermediateStore(self.root, budget(), batch_rows=19))
        self.main = file("hello.c")
        self.a = evidence(self.main, "call_expression", "a", 4)
        self.b = evidence(self.main, "inline_asm", "cpuid", 7)
        self.fact = NormalizedFact("1"*64,"symbol", self.main.id,"a","unit",(self.a.id,))

    def write(self, items, fact=False):
        with self.store.write() as gen:
            for item in items:
                put(self.store, gen, item)
        return Records(self.store, gen, fact)

    def test_projected_calls_keep_configuration_order_and_do_not_pollute_body(self):
        from kb_scanner.analyzers.evidence_graph import _call_record
        from kb_scanner.spool import encode
        from hashlib import sha256
        args = {"arguments": [[{"value": "ARG_NEVER_NEEDED_FOR_GRAPH"}]]}
        call = replace(self.a, metadata={"compilationContextId": "A", "includeOrder": 7,
                                         "macroCall": args, "structureComplete": True})
        records = self.write((call,))
        graph = GraphEntityIndexer().index(context(self.root), NormalizedSnapshot((self.main,), records, ()),
                                          knowledge(), required_calls={call.id})
        eid, _, _, links, header = next(graph.evidence_entities.calls(records, projected=True))
        self.assertEqual({kind for kind, _ in links}, {"call_site", "symbol"})
        self.assertNotIn(b"ARG_NEVER_NEEDED_FOR_GRAPH", header)
        projected = _call_record(eid, header, self.fail)
        self.assertEqual(projected, replace(call, metadata={"compilationContextId": "A",
                                                            "includeOrder": 7, "structureComplete": True}))
        self.assertEqual(records.by_id(eid), call)
        self.assertEqual(_call_record(eid, None, records.by_id), call)
        other = encode(self.b)
        for bad in (header[:-1], sha256(other).digest() + other):
            with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
                _call_record(eid, bad, self.fail)
        with self.assertRaisesRegex(ValueError, "unknown source file"):
            GraphEntityIndexer().index(context(self.root), NormalizedSnapshot((), records, ()),
                                       knowledge(), required_calls=set())

    def test_projected_guard_does_not_drop_other_evidence_or_crossing_span(self):
        branch = replace(evidence(self.main, "preprocessor_condition", "FEATURE", 1, end_line=8,
                                  metadata={"nodeType": "preproc_if"}), confidence="medium")
        inside = evidence(self.main, "call_expression", "work", 2, end_line=4)
        outside = evidence(self.main, "call_expression", "work", 5, end_line=12)
        data = NormalizedSnapshot((self.main,), (branch, inside, outside), ())
        projected = replace(data, evidence=self.write(data.evidence))
        def guards(snapshot):
            ctx = context(self.root)
            index = GraphEntityIndexer().index(ctx, snapshot, knowledge(), required_calls={inside.id, outside.id})
            edges, _ = RelationBuilder(ctx, snapshot, knowledge(), index).build()
            return tuple(edge for edge in edges if edge.kind == "guarded_by")
        actual = guards(projected)
        self.assertEqual(guards(data), actual)
        self.assertTrue(any(inside.id in e.evidence_ids and e.status == "partial" for e in actual))
        self.assertFalse(any(outside.id in e.evidence_ids for e in actual))

    def test_usage_scopes_decode_only_requested_subject_and_preserve_conflict(self):
        from kb_scanner.analyzers.candidate_usage.session import UsageSession
        from kb_scanner.analyzers.candidate_usage.conflicts import ExecutionConflictIndex
        from kb_scanner.spool import decode
        from tests.unit.test_usage_conflicts import inputs
        facts, rules, root, session, resolution, scopes = inputs()
        other = replace(facts.facts[0], id=stable_id("skipped"), subject_id=self.main.id)
        disk = replace(facts, facts=self.write((*facts.facts, other), True), evidence=self.write(facts.evidence))
        with patch("kb_scanner.spool.decode", wraps=decode) as reads:
            selected = UsageSession(disk, (root,))
            self.assertEqual(selected.scopes, session.scopes)
            self.assertFalse(any(other.id.encode() in call.args[0] for call in reads.call_args_list))
        result = selected.resolve(root)
        self.assertEqual(resolution, result)
        actual = ExecutionConflictIndex(disk, rules, (root,))
        reference = ExecutionConflictIndex(facts, rules, (root,))
        self.assertTrue(actual.locations)
        self.assertEqual(actual.locations, reference.locations)
        self.assertEqual(actual.annotate(root, result, selected, scopes),
                         reference.annotate(root, resolution, session, scopes))
        hidden = replace(facts.facts[-1], context_ids=(stable_id("another-configuration"),))
        updated = replace(disk, facts=disk.facts.extend((hidden,)))
        self.assertFalse(ExecutionConflictIndex(updated, rules, (root,)).locations)

    def test_batched_links_handle_conflicts_and_missing_entities(self):
        nodes = Nodes(self.store)
        nodes.batching = True
        other = file("other.c")
        nodes[self.main.id] = self.main
        nodes[other.id] = other
        nodes[self.main.id] = replace(self.main, name="renamed.c")
        for idx in range(513):
            nodes.bind(str(idx), self.main if idx % 2 == 0 else other)
        self.assertEqual(len(nodes._bindings), 1)
        nodes.index_links()
        self.assertEqual(nodes.links.get("512")[0].name, "renamed.c")
        self.assertEqual(nodes.links.get("511")[0], other)
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            nodes.bind("bad", file("absent.c"))

    def test_batched_proof_check_includes_delta_missing_endpoint_and_middle_edge(self):
        from types import SimpleNamespace
        nodes, links = Nodes(self.store), Edges(self.store)
        for i in range(513):
            key = stable_id("ref", i)
            nodes[key] = replace(self.main, id=key)
            links[key] = Relation(key, "calls", key, key, (self.a.id,))
        nodes.seal()
        links.seal()
        ids = tuple(nodes)
        proof = SimpleNamespace(source_id=ids[0], target_id=ids[-1], relation_ids=ids)
        self.assertTrue(catalog.valid_proof_refs([proof], nodes, links))
        proof.relation_ids = (self.main.id,) + ids
        self.assertFalse(catalog.valid_proof_refs([proof], nodes, links))
        proof.relation_ids = ()
        proof.target_id = self.main.id
        self.assertFalse(catalog.valid_proof_refs([proof], nodes, links))
        self.assertTrue(catalog.valid_proof_refs([proof], catalog.fork(nodes.values(), (self.main,)), links))
        cases = [SimpleNamespace(source_id=key, target_id=self.main.id, relation_ids=()) for key in ids]
        self.assertFalse(catalog.valid_proof_refs(cases, nodes, links))
        self.assertTrue(catalog.valid_proof_refs(cases, catalog.fork(nodes.values(), (self.main,)), links))

    def test_proof_batches_query_physical_indexes_across_nested_layers(self):
        from types import SimpleNamespace
        nodes, edges = Nodes(self.store), Edges(self.store)
        nodes[self.main.id] = self.main
        nodes.seal()
        edges.seal()
        extra = file("late.c")
        parent = catalog.fork(nodes.values(), (extra,))
        parent.seal()
        current = catalog.fork(parent.values())
        current[extra.id] = replace(extra, name="new.c")
        link = Relation(stable_id("edge"), "calls", self.main.id, extra.id, (self.a.id,))
        relations = catalog.extend(edges.values(), {link.id: link}).table
        proof = SimpleNamespace(source_id=self.main.id, target_id=extra.id, relation_ids=(link.id,))
        queries = []
        self.store.db.set_trace_callback(queries.append)
        try:
            self.assertTrue(catalog.valid_proof_refs([proof], current, relations))
            self.assertFalse(catalog.valid_proof_refs([proof], nodes, relations))
            self.assertFalse(catalog.valid_proof_refs([proof], current, edges))
        finally:
            self.store.db.set_trace_callback(None)
        searches = [sql for sql in queries if "json_each" in sql]
        self.assertTrue(searches)
        for sql in searches:
            self.assertNotIn("FROM layer", sql)
            plan = [row[3] for row in self.store.db.execute("EXPLAIN QUERY PLAN " + sql)]
            self.assertTrue(any("SEARCH " in line and "id=?" in line for line in plan), plan)

    def test_event_promotion_is_bounded_and_isolated_by_generation(self):
        from kb_scanner.spool import EventWindow, _EVENT, decode
        items = [evidence(self.main, "call_expression", "MAC", i) for i in range(1, 7)]
        records = self.write(items)
        window = EventWindow(records, self.main.id, _EVENT, len(items))
        cache = self.store.budget.cache
        self.assertEqual(window[0], items[0])
        self.assertEqual(list(window), items)
        with patch("kb_scanner.spool.decode", wraps=decode) as reads:
            self.assertEqual(list(window), items)
            self.assertEqual(reads.call_count, 0)
        self.assertTrue(any(key[0] == "decoded-events" for key in cache.entries))
        changed = [replace(item, value="updated") for item in items]
        second = EventWindow(self.write(changed), self.main.id, _EVENT, len(changed))
        self.assertEqual(list(second), changed)
        cache.trim()
        self.assertEqual(window[0], items[0])
        # 页首主动采样，必须用高水位样本触发退让。
        with patch.object(self.store.budget, "sample", return_value=(180 << 20, 190 << 20)):
            self.assertEqual(window[0], items[0])
            self.assertTrue(self.store.budget.pressure)
        self.assertEqual(window[0], items[0])
        self.assertFalse(self.store.budget.pressure)
        self.assertLessEqual(cache.used, cache.capacity)
        self.store.db.execute(f"DELETE FROM {window.name} WHERE pos=1")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            window[0]

    def test_event_promotion_rejects_damaged_or_oversize_pages(self):
        from kb_scanner.spool import EventWindow, _EVENT
        rows = self.write((self.a,))
        win = EventWindow(rows, self.main.id, _EVENT, 1)
        self.assertEqual(win[0], self.a)
        self.store.budget.cache.capacity = 32768
        self.assertEqual(win[0], self.a)
        self.assertFalse(any(k[0] == "decoded-events" for k in self.store.budget.cache.entries))
        self.store.budget.cache.capacity = 1 << 20
        with patch.object(self.store.budget, "admit", side_effect=lambda _: setattr(self.store.budget, "pressure", True)):
            self.assertIsNone(win._promote(("cold",), 0, 1))
        self.store.budget.pressure = False
        self.store.db.execute(f"UPDATE records_{rows.generation} SET key='unexpected'")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            win[0]
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            list(rows.demanded_calls({"a"}, None))

    def test_negative_visibility_is_local_and_order_failures_are_not_cached(self):
        header = file("other.h")
        definition = evidence(header, "macro_definition", "a", 1, metadata={"definitionOrder": 3})
        data = NormalizedSnapshot((header, self.main), self.write((definition,self.a)), ())
        ctx = context(self.root)
        idx = GraphEntityIndexer().index(ctx, data, knowledge(), required_calls=set())
        builder = RelationBuilder(ctx, data, knowledge(), idx)
        budget, scope = self.store.budget, object()
        for _ in range(2):
            self.assertEqual(builder._visible_definitions(self.a, {}, budget, scope).definitions, ())
        target, scope = {self.main.id: {header.id}}, object()
        early = replace(self.a, metadata={"includeOrder": 1})
        late = replace(self.a, metadata={"includeOrder": 5})
        self.assertFalse(builder._visible_definitions(early, target, budget, scope).definitions)
        self.assertEqual(len(builder._visible_definitions(late, target, budget, scope).definitions), 1)
        budget.cache.trim()
        budget.cache.capacity = 8192
        self.assertFalse(builder._visible_definitions(late, {}, budget, object()).definitions)

    def test_macro_candidate_cache_is_not_a_visibility_decision(self):
        from types import SimpleNamespace
        from kb_scanner.analyzers.evidence_graph import _entity_from_evidence
        nodes = Nodes(self.store)
        definitions = catalog.Definitions(nodes)
        header = file("shared.h")
        original = evidence(header, "macro_definition", "M", 4)
        item = _entity_from_evidence("macro_definition", "M", original)
        self.assertNotIn("M", definitions)
        self.assertIsNone(definitions.get("M"))
        nodes[item.id] = item
        definitions.add(original, item)
        index = SimpleNamespace(definitions_by_name=definitions, definition_file=catalog.DefinitionFiles(definitions))
        owner = SimpleNamespace(_index=index, _evidence_by_id={original.id: original})
        includes = {self.main.id: {header.id}}
        read = RelationBuilder._visible_definitions
        with patch.object(nodes, "query", wraps=nodes.query) as queries, patch.object(catalog, "restore", wraps=restore) as loads:
            for line in range(1, 101):
                invocation = evidence(self.main, "call_expression", "M", line)
                self.assertEqual((item,), read(owner, invocation, includes).definitions)
            self.assertEqual((), read(owner, invocation, {}).definitions)
            self.assertEqual(2, queries.call_count)
            self.assertEqual(1, loads.call_count)
            self.assertIn("M", definitions)
            self.assertIn("M", definitions)
            self.assertIs(definitions.by_evidence(original.id), definitions.by_evidence(original.id))
            self.assertEqual(4, queries.call_count)
        duplicate = replace(original, id=stable_id("overlaid"), subject_id=self.main.id)
        definitions.add(duplicate, item)
        self.assertEqual([original.id, duplicate.id],
                         [v.properties['sourceEvidenceId'] for v in definitions.get("M")])
        self.assertEqual([(original.id, item.id, self.main.id), (duplicate.id, item.id, self.main.id)],
                         list(definitions.sources()))
        self.assertEqual(self.main.id, definitions[item.id])
        self.store.budget.cache.trim()
        self.store.budget.pressure = True
        self.assertEqual(2, len(definitions.get("M")))
        self.store.budget.pressure = False
        self.store.budget.cache.capacity = 1024
        self.assertEqual(2, len(definitions.get("M")))
        self.assertEqual(0, self.store.budget.cache.used)
        self.store.db.execute(f"UPDATE {nodes.name} SET digest=X'00'")
        with self.assertRaises(ResourceFailure):
            list(definitions.sources())

    def test_index_lookup_never_turns_damage_into_missing(self):
        from kb_scanner.spool import RecordIndex
        records = self.write((self.a,))
        index = RecordIndex(records)
        with patch.object(self.store, "contains", side_effect=AssertionError("不应先查存在性")):
            self.assertEqual(self.a, index[self.a.id])
            self.assertIn(self.a.id, index)
            self.assertIs(index.get(self.a.id), index[self.a.id])
            self.assertEqual("none", index.get("absent", "none"))
            with self.assertRaises(KeyError):
                index["absent"]
        changed = replace(self.a, value="other")
        overlay = RecordIndex(records.extend((changed,)))
        self.assertIn(changed.id, overlay)
        self.assertEqual(changed, overlay[changed.id])
        self.store.budget.cache.trim()
        self.store.db.execute(f"UPDATE records_{records.generation} SET digest=X'00'")
        with self.assertRaises(ResourceFailure):
            index.get(self.a.id)

    def test_attachments_cache_respects_generation_overrides_and_weight(self):
        from kb_scanner.spool import Attachments, decode
        kind = "macro_replacement_token"
        a, b = [evidence(self.main, kind, token, n+1, metadata={"ordinal": n, "macroDefinitionEvidenceId": "d"})
                for n, token in enumerate(("F", "("))]
        rows = self.write((b, a))
        cache = self.store.budget.cache
        with patch("kb_scanner.spool.decode", wraps=decode) as reads:
            for _ in range(4):
                values = Attachments(rows, kind)["d"]
                self.assertEqual([a, b], values)
                values.clear()
            self.assertEqual(4, reads.call_count)
        self.assertEqual([], Attachments(rows, "macro_parameter")["d"])
        changed = replace(a, value="G")
        self.assertEqual([changed, b], Attachments(rows.extend((changed,)), kind)["d"])
        self.assertEqual([changed], Attachments(self.write((changed,)), kind)["d"])
        cache.trim()
        self.store.budget.pressure = True
        self.assertEqual([a,b], Attachments(rows, kind)["d"])
        self.store.budget.pressure = False
        cache.capacity = 1024
        for _ in range(2):
            self.assertEqual([a,b], Attachments(rows, kind)["d"])
        self.assertEqual(0, cache.used)

    def test_proof_read_epoch_is_ended_by_add_replace_or_delete(self):
        edges = Edges(self.store)
        edge = Relation(stable_id("e"), "calls", self.main.id, self.main.id, (self.a.id,))
        edges[edge.id] = edge
        edges.read_epoch = object()
        with patch.object(catalog, "restore", wraps=restore) as loads:
            self.assertIs(edges[edge.id], edges[edge.id])
            self.assertIn(edge.id, edges)
            self.assertEqual(1, loads.call_count)
        new = replace(edge, evidence_ids=(self.b.id,))
        edges[edge.id] = new
        self.assertIsNone(edges.read_epoch)
        self.assertEqual(new, edges[edge.id])
        edges.read_epoch = object()
        self.assertEqual(new, edges[edge.id])
        del edges[edge.id]
        self.assertNotIn(edge.id, edges)
        with self.assertRaises(KeyError):
            edges[edge.id]

    def test_adjacency_only_publishes_complete_ordered_lists_in_a_read_epoch(self):
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        source, first, second = map(entity, ("src", "first", "second"))
        edges = Edges(self.store)
        items = [relation(source, first, "z"), relation(source, second, "a"),
                 relation(source, second, "a", "parallel")]
        for edge in items:
            edges[edge.id] = edge
        graph = DiskGraph(self.store, {}, edges.values())
        expected = [(e.target_id, e.id) for e in sorted(items, key=lambda e: (e.kind, e.target_id, e.id))]
        edges.read_epoch = object()
        with patch.object(graph, "_read_steps", wraps=graph._read_steps) as reads:
            one = graph._steps(source.id)
            self.assertEqual(next(one), expected[0])
            one.close()
            for _ in range(2):
                self.assertEqual(list(graph._steps(source.id)), expected)
                self.assertEqual(list(graph._steps(first.id)), [])
            self.assertEqual(reads.call_count, 3)
            self.store.budget.pressure = True
            self.assertEqual(list(graph._steps(source.id)), expected)
            self.assertEqual(reads.call_count, 4)
            self.store.budget.pressure = False
            del edges[items[0].id]
            self.assertEqual(list(graph._steps(source.id)), expected[:-1])
            inserted = relation(first, second)
            edges[inserted.id] = inserted
            edges.seal()
            for _ in range(2):
                self.assertEqual(list(graph._steps(first.id)), [(second.id, inserted.id)])
            self.assertEqual(reads.call_count, 6)
            self.store.budget.cache.trim()
            self.store.db.execute(f"UPDATE {edges.name} SET digest=X'00' WHERE id=?", (inserted.id,))
            for _ in range(2):
                with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
                    list(graph._steps(first.id))
            self.assertEqual(reads.call_count, 8)

    def test_budget_cutoff_releases_cursor_and_does_not_publish_partial_adjacency(self):
        from kb_scanner.graph import NetworkXGraphStore
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        source, first, second = map(entity, ("src", "first", "second"))
        edges = Edges(self.store)
        items = [relation(source, source, "a"), relation(source, first, "b"),
                 relation(source, second, "c")]
        for item in items:
            edges[item.id] = item
        edges.seal()
        graph = DiskGraph(self.store, {}, edges.values())
        with patch.object(graph, "_read_steps", wraps=graph._read_steps) as reads:
            result = NetworkXGraphStore._walk(source.id, (second.id,), graph._steps, 8, 1, 1)
            self.assertEqual(result[second.id].reason, "cycle,max-visited")
            self.assertEqual(reads.call_count, 1)
            for _ in range(2):
                self.assertEqual(list(graph._steps(source.id)), [(e.target_id, e.id) for e in items])
            self.assertEqual(reads.call_count, 2)
            NetworkXGraphStore._walk(source.id, (second.id,), graph._steps, 8, 1, 1)
            self.store.budget.cache.trim()
            self.assertEqual(self.store.budget.cache.used, 0)

    def test_high_degree_adjacency_streams_without_caching_a_prefix(self):
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        source, target = entity("a"), entity("b")
        edges = Edges(self.store)
        for i in range(15):
            edge = relation(source, target, suffix=str(i))
            edges[edge.id] = edge
        edges.seal()
        self.store.budget.cache.capacity = 32768
        graph = DiskGraph(self.store, {}, edges.values())
        expected = [(e.target_id, e.id) for e in edges.values()]
        self.assertEqual(len(expected), 15)
        for _ in range(2):
            self.assertEqual(list(graph._steps(source.id)), expected)
            self.assertEqual(self.store.budget.cache.used, 0)

    def test_layer_membership_and_selective_lookup_are_snapshot_local(self):
        nodes = Nodes(self.store)
        nodes[self.main.id] = self.main
        nodes.seal()
        overlay = catalog.Layer(nodes)
        other = file("other.c")
        self.assertNotIn(other.id, overlay)
        overlay[other.id] = other
        with patch.object(overlay, "query", wraps=overlay.query) as queries:
            for _ in range(3):
                self.assertIn(other.id, overlay)
            self.assertEqual(2, queries.call_count)
        self.store.budget.pressure = True
        self.assertIn(other.id, overlay)
        self.store.budget.pressure = False
        self.assertNotIn(other.id, nodes)
        frozen = catalog.freeze(overlay)
        self.assertEqual(other, catalog.named(frozen, other.name))
        self.assertIsNone(catalog.named(frozen, "absent"))
        self.assertEqual(other, catalog.named([other], other.name))
        self.assertIn(other.id, overlay)
        self.assertEqual(1, list(catalog.only(frozen, "source_file")).count(other))

    def test_edge_validation_reuses_only_proven_additive_parent(self):
        nodes, edges = Nodes(self.store), Edges(self.store)
        nodes[self.main.id] = self.main
        nodes.seal()
        edge = Relation(stable_id("e"), "calls", self.main.id, self.main.id, (self.a.id,))
        edges[edge.id] = edge
        edges.seal()
        rows = self.write((self.a,))
        validate = catalog.valid_edges
        self.assertTrue(validate(edges.values(), catalog.fork(nodes.values()), rows))
        grown = catalog.Layer(nodes)
        other = file("extra.c")
        grown[other.id] = other
        grown.seal()
        with patch.object(edges, "query", side_effect=AssertionError("重复扫描父图")):
            self.assertTrue(validate(edges.values(), grown, rows))
        for altered, valid in [(replace(edge, target_id=other.id), True),
                               (replace(edge, target_id=stable_id("missing")), False),
                               (replace(edge, evidence_ids=(self.b.id,)), False)]:
            updated = catalog.Layer(edges)
            updated[edge.id] = altered
            updated.seal()
            with patch.object(updated, "query", wraps=updated.query) as queries:
                self.assertEqual(valid, validate(updated.values(), grown, rows))
                self.assertIn("FROM " + updated.delta.name + " r", queries.call_args_list[0].args[0])
        self.assertFalse(validate(edges.values(), grown, self.write((self.b,))))
        unrelated = Nodes(self.store)
        unrelated.seal()
        self.assertFalse(validate(edges.values(), unrelated, rows))

    def test_nodes_grouping_cursor_and_corruption(self):
        table = Nodes(self.store)
        items = [file(f"src/{i}") for i in range(520)]
        for item in items:
            table[item.id] = item
        for item in items[:3]:
            table.bind(self.a.id, item)
        table.index_links()
        table.seal()
        ordered = sorted(items,key=lambda item:item.id)
        self.assertEqual(list(table),[item.id for item in ordered])
        self.assertEqual(len(table),len(items))
        self.assertEqual(list(table.values()),ordered)
        self.assertEqual(len(GraphRows(table,"source_file")),len(items))
        self.assertEqual(list(GraphRows(table,"unknown")),[])
        self.assertEqual(list(table.ids("source_file")),list(table))
        self.assertEqual(items[2],table[items[2].id])
        self.assertNotIn("missing",table)
        self.assertIsNone(table.links.get("missing"))
        expected = tuple(sorted(items[:3],key=lambda e:e.id))
        self.assertEqual(expected,table.links.get(self.a.id))
        self.assertEqual([(self.a.id,expected)],list(table.links.items()))
        with self.assertRaises(KeyError):
            table["missing"]
        with self.assertRaises(ResourceFailure):
            table[self.main.id] = self.main
        data, digest = encode(self.main)
        for row in (("other",data,digest),(self.main.id,data,b"")):
            with self.assertRaisesRegex(ResourceFailure,"scratch-invalid"):
                restore(row)

    def test_definition_and_projection_indexes_preserve_individual_bindings(self):
        from kb_scanner.projection.v2.index import _unique
        from kb_scanner.analyzers.evidence_graph import _entity_from_evidence
        nodes = Nodes(self.store)
        definitions = catalog.Definitions(nodes)
        files = catalog.DefinitionFiles(definitions)
        self.assertFalse(definitions)
        self.assertNotIn("M", definitions)
        self.assertEqual(files.get("absent", 0), 0)
        self.assertIsNone(definitions.by_evidence("missing"))
        original = evidence(self.main, "macro_definition", "M", 4)
        duplicate = replace(original, id="b" * 64)
        expected = []
        for source in (original, duplicate):
            item = _entity_from_evidence("macro_definition", "M", source)
            expected.append(item)
            nodes[item.id] = item
            definitions.add(source, item)
        self.assertTrue(definitions)
        self.assertIn("M", definitions)
        self.assertEqual(definitions.get("M"), tuple(expected))
        self.assertEqual(list(definitions.items()), [(original.id,expected[0]), (duplicate.id,expected[1])])
        self.assertEqual(definitions.by_evidence(original.id), expected[0])
        self.assertEqual(files[expected[0].id], self.main.id)
        self.assertEqual(files.get(expected[1].id), self.main.id)
        nodes.seal()
        self.assertIs(_unique(nodes.values()), nodes)
        self.assertEqual(_unique(nodes.values())[expected[0].id], expected[1])

    def test_batch_replays_only_collisions_and_preserves_evidence_and_order(self):
        src, dst = self.main.id, self.a.id
        a, b = self.a.id, self.b.id
        rows = [
            ("calls", src, dst, (a,), "complete", {}),
            ("calls", src, dst, (b,), "partial", {"reason": "unknown"}),
            ("calls", src, dst, (b,), "complete", {"other": True}),
            ("calls", src, dst, (b,), "complete", {}),
            ("calls", src, dst, (b, a), "complete", {}),
            ("calls", src, dst, (b,), "partial", {"reason": "unknown"}),
            ("defines", src, dst, (), "complete", {}),
            ("calls", dst, src, (a,), "complete", {}),
        ]
        # 重复项散布在多个提交批次，空关系、反向边及不同种类不能被折叠。
        rows.extend(("calls", src, stable_id("target", i), (a,), "complete", {}) for i in range(60))
        rows.extend(("calls", src, dst, (a,), "complete", {}) for _ in range(520))
        results = []
        for deferred in (False, True):
            builder = object.__new__(RelationBuilder)
            table = builder._relations = Edges(self.store, deferred=deferred)
            for row in rows:
                builder._insert(*row)
            with patch.object(RelationBuilder, "_insert", wraps=builder._insert) as replay:
                table.finish_batch(replay)
                self.assertEqual(525 if deferred else 0, replay.call_count)
            self.assertFalse(table.deferred)
            self.assertFalse(self.store.db.execute(
                "SELECT 1 FROM sqlite_master WHERE name=?", (table.name + "_replay",)).fetchone())
            merged = [table[key] for key in table.bucket("calls", src, dst, "complete")]
            self.assertEqual(2, len(merged))
            self.assertEqual(tuple(sorted((a, b))), next(edge.evidence_ids for edge in merged if not edge.metadata))
            self.assertEqual((b,), next(edge.evidence_ids for edge in merged if edge.metadata))
            self.assertEqual(1, len(table.bucket("calls", src, dst, "partial")))
            self.assertEqual(65, len(table))
            # 证明阶段的追加仍使用唯一 ID 覆盖和原有的邻接顺序。
            table[merged[0].id] = merged[0]
            table.seal()
            self.assertEqual(65, len(table))
            results.append(tuple(encode(edge) for edge in table.values()))
        self.assertEqual(*results)

    def test_batch_early_replay_checks_the_current_window_and_keeps_future_merges(self):
        builder = object.__new__(RelationBuilder)
        table = builder._relations = Edges(self.store, deferred=True)
        table._SAMPLE, table._INTERVAL = 4, 8
        a, b = self.a.id, self.b.id
        for i in range(8):
            builder._insert("calls", self.main.id, stable_id("dst", i), (a,), "complete", {})
        self.assertTrue(table.deferred)
        # 第二个窗口恰好 1/4 需要重放，前一窗口的唯一端点不影响该决定。
        for dst in (a, b, self.main.id, a):
            builder._insert("calls", self.main.id, dst, (a,), "complete", {})
        self.assertTrue(table.deferred)
        builder._insert("calls", self.main.id, a, (b,), "complete", {})
        self.assertFalse(table.deferred)
        table.finish_batch(self.fail)
        self.assertEqual(11, len(table))
        keys = table.bucket("calls", self.main.id, a, "complete")
        self.assertEqual(1, len(keys))
        self.assertEqual(tuple(sorted((a, b))), table[keys[0]].evidence_ids)

    def test_batch_empty_and_corrupt_collision(self):
        table = Edges(self.store, deferred=True)
        table.finish_batch(self.fail)
        self.assertEqual((), tuple(table.values()))
        table = Edges(self.store, deferred=True)
        item = Relation(stable_id("edge", 1), "calls", self.main.id, self.a.id, (self.b.id,))
        for _ in range(2):
            table[item.id] = item
        self.store.db.execute(f"UPDATE {table.name} SET digest=x'00' WHERE rowid=2")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            table.finish_batch(self.fail)
        self.assertFalse(table.sealed)

    def test_batch_database_failure_stops_before_replay(self):
        table = Edges(self.store, deferred=True)
        self.store.db.execute(f"DROP TABLE {table.name}")
        with self.assertRaisesRegex(ResourceFailure, "scratch-io"):
            table.finish_batch(self.fail)
        self.assertFalse(table.sealed)

    def test_edge_bucket_and_order(self):
        table = Edges(self.store)
        a, b = self.main.id, self.a.id
        for i, kind in enumerate(("defines","calls")):
            edge = Relation(stable_id("edge",i),kind,a,b,(self.b.id,),status="complete")
            table[edge.id] = edge
        self.assertEqual([edge.id],table.bucket("calls",a,b,"complete"))
        self.assertEqual(edge,table[edge.id])
        del table[edge.id]
        self.assertNotIn(edge.id,table)
        table[edge.id] = edge
        table.seal()
        graph = DiskGraph(self.store,{},table.values())
        self.assertEqual((edge,),graph.incoming(b,"calls"))
        self.assertEqual(tuple(table.values()),graph.outgoing(a))
        self.assertEqual([b],list(graph.plan_queries((a,), (b,), max_depth=4,
                                                  required_evidence_ids={self.b.id}).get(a)))
        self.assertEqual([a],list(graph.sources()))
        self.assertEqual([],list(graph.plan_queries((a,), (b,), max_depth=4,
                                                   required_evidence_ids=set()).sources()))
        self.assertEqual(list(graph.iter_outgoing(a)),list(graph.outgoing(a)))
        view = AnalysisSnapshot(relations=table.values())
        self.assertIsInstance(view.relations,GraphRows)
        self.assertEqual(["calls","defines"],[r.kind for r in view.relations])

    def test_point_cache_is_sealed_scoped_and_reclaimable(self):
        table = Nodes(self.store)
        a = self.main
        table[a.id] = a
        self.assertEqual(table[a.id], a)
        edited = replace(a, name="new.c", properties={"coverageRequired": False})
        table[a.id] = edited
        table.seal()
        cache = self.store.budget.cache
        with patch.object(catalog, "restore", wraps=restore) as reads:
            self.assertIs(table[a.id], table[a.id])
            self.assertEqual(reads.call_count, 1)
            self.assertGreater(cache.used, 0)
            layer = catalog.fork(table.values())
            layer[a.id] = a
            frozen = catalog.freeze(layer)
            self.assertEqual(layer[a.id], a)
            self.assertEqual(list(catalog.marked(frozen, "coverageRequired")), [])
            self.assertEqual(list(catalog.marked(table.values(), "coverageRequired")), [edited])
            self.assertEqual(table[a.id], edited)
            # 按标记筛选复用同一封存表的热实体，增量覆盖仍单独解码。
            self.assertEqual(reads.call_count, 2)
            cache.trim()
            self.assertEqual(cache.used, 0)
            self.store.budget.pressure = True
            self.assertEqual(table[a.id], edited)
            self.assertEqual(cache.used, 0)
            self.store.budget.pressure = False
            self.assertEqual(table[a.id], edited)
            self.assertEqual(reads.call_count, 4)

    def test_predicates_decode_only_matching_rows_without_reordering(self):
        edges = Edges(self.store)
        for i, kind in enumerate(("calls", "includes", "calls", "defines", "defines")):
            item = Relation(stable_id("edge", i), kind, self.main.id, self.a.id, (self.b.id,),
                            metadata=({"macroEffect": None} if i == 1 else {"issue": "bad"} if i == 3 else {}))
            edges[item.id] = item
        edges.seal()
        rows = catalog.by_identifier(edges)
        values = tuple(rows)
        with patch.object(catalog, "restore", wraps=restore) as reads:
            for query, args in ((catalog.marked, ("issue", "macroEffect")),
                                (catalog.kinds, ("includes", "calls"))):
                expected = list(query(values, *args))
                self.assertEqual(list(query(rows, *args)), expected)
                self.assertEqual(reads.call_count, len(expected))
                reads.reset_mock()
            self.assertEqual(list(catalog.marked(catalog.only(rows, "calls"), "issue")), [])
            self.assertEqual(reads.call_count, 0)
        with self.assertRaises(KeyError):
            catalog.marked(rows, "typo")

    def test_macro_projection_preserves_baseline_and_incremental_overrides(self):
        macro = evidence(self.main, "macro_definition", "A", 1)
        undef = replace(self.a, metadata={"macroUndefName": "A"}, parse_mode=macro.parse_mode)
        rows = self.write((macro, undef, replace(self.b, parse_mode=macro.parse_mode)))
        self.assertEqual({e.id for e in rows.macro_events(self.main.id, True)}, {macro.id, undef.id})
        self.assertEqual(len(list(rows.macro_events(self.main.id, False))), 3)
        marker = replace(self.b, location=None, parse_mode="tree_sitter_baseline")
        rows = self.write((replace(macro, parse_mode="other"), marker))
        self.assertEqual(list(rows.macro_events(self.main.id, True)), [])
        extended = rows.extend((macro,))
        self.assertEqual(set(e.id for e in extended.macro_events(self.main.id, False)), {macro.id, marker.id})

    def test_repeated_include_caches_only_successful_plain_edges_within_binding(self):
        from kb_scanner.analyzers.build_macro_binding import bind_build_macros
        from tests.unit.test_build_macro_binding import ev, facts
        from tests.unit.test_macro_effects import invocation, macro
        call, args = invocation()
        snap = facts((ev("cond", "preprocessor_condition", "defined(X)", 1, 2,
                         subject="header", nodeType="preproc_if"),
                      ev("first", "include", "h.h", 1), ev("again", "include", "h.h", 2),
                      *macro("OUTER", ("fn", "a"), ("fn", "(", "a", ")")), call, *args))
        expected = {}
        self.assertFalse(bind_build_macros(snap, {}, expected, max_relations=100))
        self.assertTrue(any("macroEffect" in edge.metadata for edge in expected.values()))
        parent = Edges(self.store)
        parent.seal()
        def run(limit, pressure=False):
            layer = catalog.Layer(parent)
            self.store.budget.sample = lambda: ((170 if pressure else 32) << 20, 185 << 20)
            self.store.budget.observe()
            with patch("kb_scanner.analyzers.build_macro_binding.stable_id", wraps=stable_id) as ids:
                limited = bind_build_macros(snap, {}, layer, max_relations=limit)
            return limited, dict(layer), ids.call_count
        cold = run(len(expected), True)
        warm = run(len(expected))
        self.assertEqual(cold[:2], (False, expected))
        self.assertEqual(warm[:2], cold[:2])
        self.assertLess(warm[2], cold[2])
        self.assertEqual(run(0)[:2], (True, {}))
        self.store.budget.cache.trim()
        self.store.budget.cache.capacity = 4096
        self.assertEqual(run(len(expected)), cold)

    def test_leaf_discovery_matches_exact_pairs_and_preserves_limits(self):
        from itertools import product
        from kb_scanner.analyzers.proof import ProofBudgets, ProofPathResolver
        from kb_scanner.graph.store import NetworkXGraphStore
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        nodes = {k: entity(k) for k in "abcdxyz"}
        memory = NetworkXGraphStore()
        for node in nodes.values():
            memory.add_entity(node)
        edges = Edges(self.store)
        for i, (a,b) in enumerate(("ab","ab","ba","ax","bx","by","bc","cy","dx")):
            edge = replace(relation(nodes[a], nodes[b], suffix=str(i)), evidence_ids=(str(i)*64,))
            memory.add_relation(edge)
            edges[edge.id] = edge
        edges.seal()
        graph = DiskGraph(self.store, {node.id:node for node in nodes.values()}, edges.values())
        origins = [nodes[k].id for k in "adxyz"] + ["missing"]
        targets = [nodes[k].id for k in "xyz"]
        for depth, visits, paths in product((1,2,5),(1,3,12,200),(1,4)):
            limits = ProofBudgets(depth, visits, paths)
            args = origins, targets, edges.values()
            self.assertEqual(ProofPathResolver(memory, limits).resolve(*args),
                             ProofPathResolver(graph, limits).resolve(*args), limits)
        self.assertEqual(self.store.budget.borrowed, 0)
        source = nodes["a"].id
        with patch.object(graph, "get", wraps=graph.get) as queries:
            proofs = ProofPathResolver(graph).resolve([source],targets,edges.values())
            queries.assert_called_once_with(source, probe=True)
        self.assertEqual({p.target_id for p in proofs}, set(targets[:2]))
        for required in ({"0"*64}, {"2"*64, "4"*64}, {"8"*64}):
            args = [source], targets, edges.values()
            self.assertEqual(ProofPathResolver(graph).resolve(*args, required_evidence_ids=required),
                             ProofPathResolver(memory).resolve(*args, required_evidence_ids=required))
        for fallback in (targets+[nodes["b"].id], targets+["missing"], targets[:1]):
            with patch.object(graph, "_discover", side_effect=AssertionError("unsafe discovery")):
                args = [source], fallback, edges.values()
                self.assertEqual(ProofPathResolver(memory).resolve(*args),ProofPathResolver(graph).resolve(*args))
        self.store.budget.sample = lambda: (170 << 20, 185 << 20)
        with patch.object(graph, "_discover", side_effect=AssertionError("pressure")):
            self.assertEqual(proofs,ProofPathResolver(graph).resolve([source],targets,edges.values()))

    def test_oversized_discovery_restarts_without_publishing_partial_results(self):
        from kb_scanner.graph.store import NetworkXGraphStore
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        src, x, y = map(entity, ("src", "x", "y"))
        edges = Edges(self.store)
        for end in (x,y):
            edge = relation(src,end)
            edges[edge.id] = edge
        edges.seal()
        graph = DiskGraph(self.store, {n.id:n for n in (src,x,y)}, edges.values())
        targets = frozenset((x.id, y.id))
        graph.plan_queries([src.id], targets, max_depth=2)
        limits = dict(max_depth=2, max_visited=10, max_paths=2)
        walk = NetworkXGraphStore._walk
        def small(*args, **kwargs):
            if "discover_limit" in kwargs:
                kwargs["discover_limit"] = 1
            return walk(*args, **kwargs)
        expected = list(graph.search_many(src.id, sorted(targets), **limits))
        with patch.object(NetworkXGraphStore, "_walk", side_effect=small), patch.object(graph,"get",wraps=graph.get) as calls:
            self.assertEqual(list(graph._discover(src.id,targets,limits)), expected)
            self.assertEqual(calls.call_count, 2)
        self.store.db.execute(f"DROP TABLE {edges.name}")
        with self.assertRaisesRegex(ResourceFailure, "scratch-io"):
            list(graph.proof_batches([src.id],**limits))
        self.assertEqual(self.store.budget.borrowed, 0)

    def test_leaf_set_admission_respects_read_epoch_and_available_space(self):
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        a, x, y = map(entity, ("a", "x", "y"))
        edges = Edges(self.store)
        for target in (x, y):
            item = relation(a, target)
            edges[item.id] = item
        graph = DiskGraph(self.store, {n.id:n for n in (a,x,y)}, edges.values())
        graph.plan_queries([a.id], [x.id,y.id], max_depth=3)
        self.assertEqual(graph._leaf_pool_weight(), 0)
        edges.read_epoch = object()
        self.assertGreater(graph._leaf_pool_weight(), 0)
        with patch.object(self.store.budget, "available", 8192):
            self.assertEqual(graph._leaf_pool_weight(), 0)
        with patch.object(self.store.budget, "sample", return_value=(170 << 20, 185 << 20)):
            self.assertEqual(graph._leaf_pool_weight(), 0)
            self.assertTrue(self.store.budget.pressure)
        self.store.budget.admit()
        extra = relation(y, a)
        edges[extra.id] = extra
        self.assertIsNone(edges.read_epoch)
        self.assertEqual(graph._leaf_pool_weight(), 0)

    def test_macro_name_filter_preserves_overlays_and_unprojected_arguments(self):
        from kb_scanner.analyzers.macro_effects import MacroEffectIndex
        from kb_scanner.spool import decode
        definition = evidence(self.main, "macro_definition", "WRAP", 1)
        call = evidence(self.main, "call_expression", "WRAP", 2,
                        metadata={"macroCall": {"arguments": (({"value": "_mm_add_ps"},),)}})
        opaque = replace(call, id=stable_id("unlocated"), location=None)
        shadowed = replace(call, id=stable_id("shadowed"))
        extra = replace(call, id=stable_id("extra"), subject_id=file("second.c").id)
        unrelated = [evidence(self.main, "call_expression", "INT8_C", i) for i in range(10, 110)]
        base = (definition, call, opaque, shadowed, *unrelated)
        overrides = (replace(shadowed, kind="build_configuration"),
                     replace(call, id=unrelated[0].id), extra)
        rows = self.write(base).extend(overrides)
        merged = tuple({item.id: item for item in (*base, *overrides)}.values())
        symbols = {"_mm_add_ps"}
        expected = MacroEffectIndex(merged, symbols).demanded_calls
        self.assertEqual(expected, {call.id, opaque.id, unrelated[0].id, extra.id})
        index = MacroEffectIndex(rows, symbols)
        self.assertEqual(index.demanded_calls, expected)
        self.assertEqual(index.demanded_files, {self.main.id, extra.subject_id})
        # 小项目的 record_index 主动解码全表。缩小缓存，覆盖大项目的按 ID 读取路径。
        self.store.budget.cache.capacity = 256 << 10
        with patch("kb_scanner.spool.decode", wraps=decode) as reads:
            self.assertEqual(MacroEffectIndex(rows, symbols).demanded_calls, expected)
            self.assertFalse(any(b'INT8_C' in args.args[0] for args in reads.call_args_list))
        renamed = rows.extend((replace(definition, value="OTHER"),))
        self.assertEqual(MacroEffectIndex(renamed, symbols).demanded_calls, set())

    def test_event_pages_keep_order_boundaries_and_partition_identity(self):
        from kb_scanner.spool import EventWindow, _EVENT, _PROJECT_MACRO
        other = file("other.h")
        values = tuple(evidence(self.main, "call_expression", "call", i)
                       for i in range(1, EventWindow.PAGE_SIZE + 3))
        macro = evidence(self.main, "macro_definition", "WRAP", 400)
        separate = evidence(other, "call_expression", "other", 1)
        rows = self.write((*reversed(values), macro, separate))
        window = EventWindow(rows, self.main.id, _EVENT, len(values) + 1)
        with patch.object(window, "_page", wraps=window._page) as pages:
            self.assertEqual(list(window[254:258]), list(values[254:258]))
            self.assertEqual(list(window[258:253:-1]), [macro, *reversed(values[254:])])
            self.assertEqual(window[0], values[0])
            self.assertEqual(pages.call_count, 2)
            self.assertEqual(EventWindow(rows, self.main.id, _PROJECT_MACRO, 1)[0], macro)
            self.assertEqual(EventWindow(rows, other.id, _EVENT, 1)[0], separate)
            newer = self.write((macro,))
            self.assertEqual(EventWindow(newer, self.main.id, _EVENT, 1)[0], macro)
            self.store.budget.pressure = True
            self.assertEqual(window[1], values[1])
            self.assertEqual(pages.call_count, 2)
            self.store.budget.pressure = False
            self.store.budget.cache.trim()
            self.assertEqual(window[1], values[1])
            self.assertEqual(pages.call_count, 3)
        self.store.budget.cache.trim()
        self.store.db.execute(f"DELETE FROM {window.name} WHERE pos=2")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            window[3]
        self.assertEqual(self.store.budget.cache.used, 0)

    def test_macro_window_orders_ties_reuses_rows_and_fails_on_missing_slot(self):
        from kb_scanner.analyzers.macro_session import MacroSession
        from kb_scanner.spool import EventWindow, decode
        values = tuple(replace(evidence(self.main, "call_expression", "f", i),
                               metadata={"sourceOrder": i % 4}) for i in range(1, 31))
        session = MacroSession(self.write(values), {})
        expected = sorted(values, key=lambda e: (e.metadata["sourceOrder"], e.id))
        with patch("kb_scanner.spool.decode", wraps=decode) as reads:
            self.assertEqual(session._events(self.main.id), expected)
            self.assertEqual(self.store.budget.cache.used, 0)
            self.assertEqual(session._events(self.main.id), expected)
            self.assertGreater(self.store.budget.cache.used, 0)
            self.assertEqual(session._events(self.main.id), expected)
            self.assertEqual(reads.call_count, 2 * len(values))
        cache = self.store.budget.cache
        cache.trim()
        cache.capacity = 32768
        window = session._events(self.main.id)
        self.assertIsInstance(window, EventWindow)
        self.assertEqual(len(window), len(values))
        self.assertEqual(list(window[3:12]), expected[3:12])
        self.assertEqual(list(session._events(self.main.id)), expected)
        self.assertGreater(cache.evictions, 0)
        self.assertLessEqual(cache.used, cache.capacity)
        self.store.db.execute(f"DELETE FROM {window.name} WHERE pos=2")
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            window[2]

    def test_streaming_unique_files_cannot_displace_hot_cached_headers(self):
        for i in range(1025):
            self.assertFalse(self.store.repeated_read(("events", 1, i, False)))
        self.assertEqual(len(self.store.recent_reads), 1024)
        self.assertFalse(self.store.repeated_read(("events", 1, 0, False)))
        self.assertFalse(self.store.repeated_read(("events", 2, 1024, False)))
        self.assertFalse(self.store.repeated_read(("events", 1, 1024, True)))
        self.assertTrue(self.store.repeated_read(("events", 1, 1024, False)))

    def test_cross_file_event_overlay_invalidates_both_subjects_only(self):
        from kb_scanner.analyzers.macro_session import MacroSession
        other, untouched = file("other.c"), file("third.c")
        third = evidence(untouched, "call_expression", "g", 3)
        rows = self.write((self.a, third)).extend((replace(self.a, subject_id=other.id),
            evidence(untouched, "comment", "not an event", 1)))
        session = MacroSession(rows, {})
        self.assertEqual(session.overlay_subjects, {self.main.id, other.id})
        self.assertEqual(session._events(self.main.id), [])
        self.assertEqual([e.id for e in session._events(other.id)], [self.a.id])
        self.assertEqual(session._events(untouched.id), [third])

    def test_indexed_calls_keep_order_overrides_and_unlocated_evidence(self):
        from kb_scanner.spool import CallSites, RecordIndex
        second = evidence(self.main, "call_expression", "b", 4)
        assertion = replace(self.a, metadata={"standardAssert": {"configuration": "debug"}})
        rows = self.write((assertion, second, replace(self.b, location=None)))
        point = self.main.id, 4, self.a.location.start.column
        sites = CallSites(rows)
        self.assertEqual(sites.get(point), max(self.a.id, second.id))
        self.assertIsNone(sites.get((self.main.id, 9, None)))
        self.assertEqual(rows.assertion_sites(self.main.id)[point[1:]], [
            {"configuration": "debug", "evidenceId": self.a.id}])
        idx = RecordIndex(rows)
        self.assertEqual(idx.located_kind(self.a.id), "call_expression")
        self.assertIsNone(idx.located_kind(self.b.id))
        self.assertIsNone(idx.located_kind("missing"))
        changed = rows.extend((replace(self.a, location=None), self.b, second))
        self.assertEqual(CallSites(changed).get(point), second.id)
        self.assertEqual(changed.assertion_sites(self.main.id), {})
        self.assertIsNone(RecordIndex(changed).located_kind(self.a.id))
        self.assertEqual(RecordIndex(changed).located_kind(self.b.id), self.b.kind)

    def test_plain_calls_retain_partial_and_guard_semantics(self):
        calls = tuple(replace(evidence(self.main, "call_expression", "f", i), confidence=confidence)
                      for i, confidence in ((2, "medium"), (3, "high"), (12, "medium")))
        branch = evidence(self.main, "preprocessor_condition", "__AVX2__", 1, end_line=9,
                          metadata={"nodeType": "preproc_if"})
        base = NormalizedSnapshot((self.main,), (*calls, branch, self.b), ())
        disk = replace(base, evidence=self.write(base.evidence), facts=self.write((), True))
        analyzer = EvidenceGraphAnalyzer()
        results = [analyzer.analyze(context(self.root), inputs, knowledge()) for inputs in (base, disk)]
        self.assertEqual(results[0].status, results[1].status)
        actual = tuple(results[1].value.relations)
        self.assertEqual(tuple(results[0].value.relations), actual)
        self.assertEqual(sorted(edge.status for edge in actual if edge.kind == "calls"),
                         ["complete", "partial", "partial"])
        self.assertTrue(any(edge.kind == "guarded_by" and calls[0].id in edge.evidence_ids for edge in actual))
        self.assertTrue(any(edge.kind == "guarded_by" and self.b.id in edge.evidence_ids for edge in actual))

    def test_layers_do_not_copy_parent_or_change_lookup(self):
        from kb_scanner.projection.v2.index import _unique
        first = Nodes(self.store)
        a, b = self.main, file("second.c")
        first[a.id] = a
        first.seal()
        layer = catalog.fork(first.values(), (a,b))
        layer[a.id] = replace(a,name="renamed.c")
        self.assertEqual(len(layer),2)
        self.assertEqual(len(first),1)
        with self.assertRaises(TypeError):
            del layer[a.id]
        result = catalog.freeze(layer,"kind,label,id")
        self.assertEqual(len(result),2)
        self.assertEqual(_unique(result)[a.id].name,"renamed.c")
        self.assertEqual(first[a.id],a)
        self.assertEqual(list(catalog.only(result,"source_file")), list(result))
        self.assertEqual(len(catalog.only(result,"source_file")),2)
        self.assertEqual(list(catalog.only([a,b],"source_file")),[a,b])
        self.assertEqual(list(catalog.by_identifier(layer)),sorted(result,key=lambda e:e.id))
        self.assertIs(catalog.extend(result,{}).table,layer)
        edge = Relation(stable_id("edge"),"calls",a.id,b.id,(self.a.id,))
        edges = Edges(self.store)
        edges.seal()
        second = catalog.extend(edges.values(),{edge.id:edge})
        self.assertEqual(list(second),[edge])
        self.assertEqual(list(edges.values()),[])

    def test_demand_omits_only_unreferenced_safe_call_and_retains_macro(self):
        from kb_scanner.spool import decode
        ctx = context(self.root)
        macro = evidence(self.main,"macro_definition","a",2)
        unused = replace(evidence(self.main,"call_expression","unused",6),confidence="high")
        kept = replace(evidence(self.main,"call_expression","kept",7),confidence="high")
        records = self.write((macro,self.a,unused,kept))
        snapshot = NormalizedSnapshot((self.main,),records,())
        with patch("kb_scanner.spool.decode",wraps=decode) as calls:
            index = GraphEntityIndexer().index(ctx,snapshot,knowledge(),required_calls={kept.id})
            self.assertTrue(all(unused.id.encode() not in call.args[0] for call in calls.call_args_list))
        projected = {eid: (name, links) for eid, name, high, links in index.evidence_entities.calls(records)}
        self.assertEqual(set(projected), {self.a.id, kept.id})
        self.assertEqual(projected[kept.id][0], "kept")
        self.assertEqual({kind for kind, _ in projected[kept.id][1]}, {"call_site", "symbol"})
        self.assertEqual({e.kind for e in index.evidence_entities.get(self.a.id)},
                         {"call_site","macro_invocation","symbol"})
        self.assertIsNone(index.evidence_entities.get(unused.id))

    def call(self, name, line, *tokens, confidence="medium"):
        signed = tokens and tokens[0] in ("+", "-")
        call = {"arguments": ((tuple({"value": value} for value in tokens),) if tokens else ()),
                "status": "unknown" if signed else "complete",
                "reason": "unsupported-call-arguments" if signed else None}
        item = evidence(self.main, "call_expression", name, line, metadata={"macroCall": call})
        return replace(item, parse_mode="tree_sitter_baseline", confidence=confidence)

    def projected(self, items, required=(), ctx=None):
        data = NormalizedSnapshot((self.main,), self.write(items), ())
        return GraphEntityIndexer().index(ctx or context(self.root), data, knowledge(),
                                          required_calls=frozenset(required))

    def test_constant_calls_are_deferred_without_discarding_records_or_partial(self):
        items = (self.call("INT8_C", 2, "-", "27"), self.call("UINT32_C", 3, "0x90"))
        records = self.write(items)
        snapshot = NormalizedSnapshot((self.main,), records, ())
        results = [EvidenceGraphAnalyzer(demand_selector=d).analyze(context(self.root), snapshot, knowledge())
                   for d in (None, lambda *_: frozenset())]
        self.assertEqual([r.status.value.lower() for r in results], ["partial", "partial"])
        self.assertEqual([sum(e.kind == "calls" for e in r.value.relations) for r in results], [2, 0])
        for item in items:
            self.assertEqual(records.by_id(item.id), item)
        kept = self.projected(items, {items[1].id})
        self.assertIsNone(kept.evidence_entities.get(items[0].id))
        self.assertTrue(kept.evidence_entities.get(items[1].id))

    def test_constant_context_macro_unknown_arguments_and_direct_guard_are_preserved(self):
        from kb_scanner.core.context import CompilationUnitContext
        literal = self.call("INT8_C", 3, "12")
        definition = evidence(self.main, "macro_definition", "INT8_C", 1)
        clear = evidence(self.main, "preprocessor_condition", "undef", 1, metadata={"macroUndefName": "INT8_C"})
        root = evidence(self.main, "preprocessor_condition", "__AVX__", 1, end_line=8,
                        metadata={"nodeType": "preproc_if"})
        unit = CompilationUnitContext(self.root / self.main.name, defines=(("INT8_C", "user"),))
        for graph in (self.projected((literal, definition)), self.projected((literal, clear)),
                      self.projected((literal, root), (root.id,)),
                      self.projected((literal,), ctx=replace(context(self.root), compile_contexts=(unit,)))):
            self.assertTrue(graph.evidence_entities.get(literal.id))
        outside = self.call("UINT32_C", 9, "10")
        graph = self.projected((literal, outside, root), {root.id})
        self.assertIsNone(graph.evidence_entities.get(outside.id))
        self.assertTrue(graph.evidence_entities.get(literal.id))
        items = (self.call("INT8_C", 2, "other"), self.call("UINT8_C", 4, "f", "(", ")"),
                 self.call("INT16_C", 5), replace(literal, parse_mode="clang"))
        graph = self.projected(items)
        for item in items:
            self.assertTrue(graph.evidence_entities.get(item.id))

    def test_plain_calls_use_actual_span_and_keep_required_arguments_and_enum_context(self):
        root = evidence(self.main, "preprocessor_condition", "FEATURE", 2, end_line=5,
                        metadata={"nodeType": "preproc_if"})
        unguarded = self.call("helper", 10, "var", confidence="high")
        passing = self.call("receive", 11, "avx_func")
        argument = evidence(self.main, "macro_argument_token", "avx_func", 11,
                            metadata={"callEvidenceId": passing.id})
        nested = self.call("nested", 12, "f", "(", ")")
        graph = self.projected((root, unguarded, nested, passing, argument), {argument.id})
        self.assertIsNone(graph.evidence_entities.get(unguarded.id))
        for item in (nested, passing):
            self.assertTrue(graph.evidence_entities.get(item.id))
        enum = evidence(self.main, "selection_condition", "if (mode == FAST)", 9)
        self.assertTrue(self.projected((enum, unguarded)).evidence_entities.get(unguarded.id))

    def test_argument_budget_keeps_unknown_and_respects_real_guard(self):
        root = evidence(self.main, "preprocessor_condition", "FEATURE", 1, end_line=5,
                        metadata={"nodeType": "preproc_if"})
        limited = {"macroCall": {"reason": "macro-token-budget", "status": "unknown"}}
        inside, outside = (replace(self.call("INT8_C", n), metadata=limited) for n in (5, 6))
        graph = self.projected((root, inside, outside))
        self.assertTrue(graph.evidence_entities.get(inside.id))
        self.assertIsNone(graph.evidence_entities.get(outside.id))
        self.assertTrue(graph.deferred_partial)
        self.assertTrue(self.projected((outside,), {outside.id}).evidence_entities.get(outside.id))

    def test_nested_guard_projection_retains_demand_and_uses_shared_intervals(self):
        outer, inner = (evidence(self.main, "preprocessor_condition", name, n, end_line=end,
                                 metadata={"nodeType": "preproc_if"})
                        for name, n, end in (("A", 1, 12), ("B", 3, 7)))
        first, second = (self.call("shared", n, "x") for n in (5, 9))
        records = self.write((outer, inner, first, second))
        snapshot = NormalizedSnapshot((self.main,), records, ())
        graph = GraphEntityIndexer().index(context(self.root), snapshot, knowledge(), required_calls={inner.id})
        self.assertTrue(graph.evidence_entities.get(first.id))
        self.assertIsNone(graph.evidence_entities.get(second.id))
        builder = RelationBuilder(context(self.root), snapshot, knowledge(), graph)
        self.assertIs(builder._guard_lines, graph.guard_lines)
        edges, _ = builder.build()
        guard, = [edge for edge in edges if edge.kind == "guarded_by" and first.id in edge.evidence_ids]
        self.assertIn(inner.id, guard.evidence_ids)
        self.assertNotIn(outer.id, guard.evidence_ids)
        self.assertEqual(guard.status, "partial")

    def test_symbol_cache_is_scoped_and_eviction_does_not_repeat_upsert(self):
        from kb_scanner.analyzers.evidence_graph import _disk_symbol
        left, right = Nodes(self.store), Nodes(self.store)
        with patch.object(catalog, "encode", wraps=encode) as writes:
            first = _disk_symbol(left, "shared")
            self.assertIs(first, _disk_symbol(left, "shared"))
            self.store.budget.cache.trim()
            self.assertEqual(first, _disk_symbol(left, "shared"))
            with patch.object(self.store.budget, "pressure", True):
                self.assertEqual(first, _disk_symbol(left, "shared"))
            self.assertEqual(writes.call_count, 1)
            self.assertEqual(first, _disk_symbol(right, "shared"))
            self.assertEqual(writes.call_count, 2)
            self.assertEqual(right[first.id], first)
        self.store.budget.cache.trim()
        with patch.object(left, "query", side_effect=ResourceFailure("scratch-invalid")):
            with self.assertRaises(ResourceFailure):
                _disk_symbol(left, "shared")

    def test_nested_filter_and_per_binding_provenance(self):
        records = self.write((self.a,self.b))
        outer = records._items(predicate=lambda *args: True)
        next(outer)
        self.assertEqual([self.b],list(records._items(predicate=lambda key,*_: key == self.b.id)))
        outer.close()
        self.assertFalse(self.store.filters)
        table = Nodes(self.store)
        item = replace(self.main,properties={"sourceEvidenceId":self.a.id})
        table[item.id] = item
        table.bind(self.a.id,item)
        table[item.id] = replace(item,properties={"sourceEvidenceId":self.b.id})
        self.assertEqual(table.links.get(self.a.id),(item,))

    def test_edge_references_and_execution_postings(self):
        records = self.write((self.a,))
        nodes, edges = Nodes(self.store), Edges(self.store)
        dst = file("dst.c")
        nodes[self.main.id] = self.main
        for index,kind in enumerate(("guarded_by","alternative_to","guarded_by")):
            item = Relation(stable_id("edge",index),kind,self.main.id,dst.id,(self.a.id,),
                            metadata={"semanticRole":"non_executing_usage"} if index == 2 else {})
            edges[item.id] = item
        valid = lambda r: catalog.valid_edges(edges.values(),nodes,r)
        self.assertFalse(valid(records))
        nodes[dst.id] = dst
        self.assertTrue(valid(records))
        nodes.seal()
        edges.seal()
        self.assertTrue(valid(records))
        self.assertTrue(valid(records))
        self.assertFalse(valid(self.write((self.b,))))
        self.assertTrue(valid(records.extend((self.b,))))
        missing = self.write((self.b,))
        with patch.object(catalog, "restore", side_effect=AssertionError("边引用校验不应解码整图")):
            self.assertTrue(valid(missing.extend((self.a,))))
            self.assertFalse(valid(missing))
            self.assertFalse(valid(missing.extend((self.b,))))
        self.assertTrue(catalog.valid_edges(tuple(edges.values()), nodes, records))
        self.assertEqual(set(catalog.Postings(edges)[self.a.id]),{stable_id("edge",i) for i in (0,1)})
        self.assertEqual([e.id for e in catalog.Postings(edges,"guarded_by")[dst.id]],[stable_id("edge",0)])
        self.assertEqual([e.id for e in catalog.Postings(edges,"alternative_to")[self.main.id]],[stable_id("edge",1)])
        self.assertEqual(list(catalog.with_status(edges.values(),item.status)),list(edges.values()))
        self.assertFalse(list(catalog.with_status(edges.values(),"other")))
        from kb_scanner.classifiers.usage_proof import UsageProofValidator
        with patch.object(catalog.GraphTable,"__iter__",side_effect=AssertionError):
            validator = UsageProofValidator(nodes,edges)
            self.assertEqual(validator.relations[item.id],item)
            self.assertEqual(validator.entities[dst.id],dst)
        from kb_scanner.spool import subject_facts
        source = self.write((self.fact,),True)
        self.assertEqual(list(subject_facts(source,self.main.id,{"symbol"})),[self.fact])
        self.assertFalse(list(subject_facts(source,dst.id,{"symbol"})))

    def test_matches_in_memory_graph_including_proof_and_branches(self):
        base, parts = macro_fixture()
        subject = next(e for e in base.entities if e.id==parts["invocation"].subject_id)
        cond = evidence(subject,"preprocessor_condition","__AVX2__",1,end_line=8)
        base = replace(base,evidence=base.evidence+(cond,))
        ctx, kb = context(self.root), knowledge()
        analyzer = EvidenceGraphAnalyzer()
        expected = analyzer.analyze(ctx,base,kb)
        spilled = replace(base,evidence=self.write(base.evidence),facts=self.write((),True))
        result = analyzer.analyze(ctx,spilled,kb)
        self.assertEqual(expected.status,result.status)
        self.assertEqual(expected.diagnostics,result.diagnostics)
        self.assertIsInstance(result.value.entities,GraphRows)
        self.assertEqual(tuple(expected.value.entities),tuple(result.value.entities))
        self.assertEqual(tuple(expected.value.relations),tuple(result.value.relations))
        self.assertEqual(expected.value.proof_paths,result.value.proof_paths)
        self.assertTrue(result.value.proof_paths)
        index = GraphEntityIndexer().index(ctx,spilled,kb)
        builder = RelationBuilder(ctx,spilled,kb,index)
        for item in (self.a,self.b):
            builder._add("defines",subject.id,subject.id,(item.id,),"complete")
        self.assertEqual(tuple(sorted((self.a.id,self.b.id))),next(iter(builder._relations.values())).evidence_ids)

    def test_link_validation_uses_only_sealed_identity_pairs(self):
        raw = self.write([self.a,self.b])
        multi = replace(self.fact,id="2"*64,evidence_ids=(self.a.id,self.b.id))
        facts = self.write([self.fact,multi],True)
        def check(rows, source=raw, subjects=(self.main.id,)):
            snapshot = NormalizedSnapshot((self.main,),source,rows)
            return valid_links(snapshot,subjects,record_index(source).keys())
        self.assertTrue(check(facts))
        with patch.object(Records,"by_id",side_effect=AssertionError):
            self.assertTrue(check(facts))
        self.assertFalse(check(facts,subjects=()))
        self.assertFalse(check(facts,self.write([self.a])))
        bad = replace(self.fact,evidence_ids=("a"*64,))
        self.assertFalse(check(facts.extend([bad])))
        wrong = self.write([bad],True)
        self.assertTrue(check(wrong.extend([self.fact])))
        self.assertFalse(check(wrong))
        self.assertTrue(check(wrong,raw.extend([replace(self.b,id="a"*64)])))
        self.assertFalse(check(wrong))
        self.assertTrue(check(self.write([replace(self.fact,subject_id="3"*64)],True).extend([self.fact])))
        self.assertTrue(check((self.fact,)))

    def test_projected_match_does_not_hydrate_nonmatching_facts(self):
        long = replace(self.fact, id="3"*64, canonical_value="x"*257)
        rows = self.write((self.fact,long),True)
        snapshot = NormalizedSnapshot((self.main,),self.write((self.a,self.b)),rows)
        kb = knowledge()
        demand = FactProofDemand()
        self.assertEqual(demand(replace(snapshot,facts=(self.fact,long)),kb), demand(snapshot,kb))
        other = replace(self.fact,canonical_value="override")
        self.assertEqual([other,long],list(matching_facts(rows.extend([other]),{},KnowledgeIndex(kb))))
        with patch("kb_scanner.spool.decode",side_effect=AssertionError):
            self.assertEqual([],list(matching_facts(self.write([self.fact],True),{},KnowledgeIndex(kb))))

    def test_decoded_cache_and_pressure_bypass(self):
        first = self.write((self.a,))
        second = self.write((self.fact,),True)
        self.assertIs(first.by_id(self.a.id),first.by_id(self.a.id))
        self.assertIs(second.by_id(self.fact.id),second.by_id(self.fact.id))
        self.store.budget.cache.trim()
        self.store.budget.pressure = True
        self.assertEqual(first.by_id(self.a.id),self.a)
        self.assertEqual(self.store.budget.cache.used,0)
        self.assertEqual(self.store.budget.borrowed,0)
        wrong = replace(self.a,id="4"*64)
        with self.assertRaises(ResourceFailure), self.store.read(first.generation,self.a.id,decoder=lambda _:wrong):
            self.fail()

    def test_guard_pages_and_order_are_scoped_to_the_input(self):
        from kb_scanner.analyzers.architecture_guards import StoredGuards, GuardIndex, foreign_guard_proof
        f = self.main
        parent = evidence(f, "preprocessor_condition", "__arm__", 1, end_line=4)
        define = evidence(f, "macro_definition", "SELECT", 2)
        use = evidence(f, "preprocessor_condition", "SELECT", 5)
        other = evidence(f, "macro_expansion", "#undef", 3, metadata={"macroUndefName": "UNRELATED"})
        base = [parent, define, use, other, self.a]
        fillers = [evidence(f, "macro_definition", "ITEM" + str(n), n+10) for n in range(1200)]
        for additions in (fillers, [replace(other, id="a"*64, metadata={})],
                          [replace(other, id="b"*64, metadata={"macroUndefName": "SELECT"})],
                          [replace(define, id="c"*64, value="__arm__")],
                          [replace(define, id="d"*64)], [replace(parent, id="0"*64, kind="preprocessor_branch")],
                          [replace(other, id="e"*64, metadata={"macroUndefName": "__arm__"})],
                          [replace(self.b, location=None)]):
            records = self.write(base + additions)
            index = GuardIndex(f.id, records)
            overrides = set()
            StoredGuards.build(records, records, overrides)
            self.assertIn("UNRELATED", overrides)
            stored = StoredGuards(f.id, records)
            for pressure in (False, True):
                self.store.budget.cache.trim()
                self.store.budget.pressure = pressure
                self.assertEqual(foreign_guard_proof(use, stored), foreign_guard_proof(use, index))
            if additions is fillers:
                self.assertEqual(set(foreign_guard_proof(use, stored)), {use.id, parent.id, define.id})
        empty = self.write((define, use))
        StoredGuards.build(empty, empty, None)
        self.assertFalse(foreign_guard_proof(use, StoredGuards(f.id, empty)))

    def test_checked_prefix_and_shadowed_edges_revalidate_only_visible_suffix(self):
        raw = self.write((self.a,))
        nodes, edges = Nodes(self.store), Edges(self.store)
        nodes[self.main.id] = self.main
        nodes.seal()
        edge = Relation(stable_id("r"), "guarded_by", self.main.id, self.main.id, (self.a.id,))
        edges[edge.id] = edge
        check = lambda layer: catalog.valid_edges(layer.values(), nodes, raw)
        self.assertTrue(check(edges))
        self.assertEqual(edges.checked_prefix[1], 1)
        bad = replace(edge, target_id=stable_id("missing"))
        edges[edge.id] = bad
        self.assertFalse(check(edges))
        del edges[edge.id]
        edges[edge.id] = edge
        self.assertTrue(check(edges))
        edges.seal()
        self.assertTrue(check(edges))
        mid = catalog.Layer(edges)
        mid[edge.id] = bad
        mid.seal()
        self.assertFalse(check(mid))
        tip = catalog.Layer(mid)
        tip[edge.id] = edge
        tip.seal()
        queries = []
        self.store.db.set_trace_callback(queries.append)
        self.assertTrue(check(tip))
        self.assertFalse(any("FROM " + edges.name + " r " in q for q in queries))
        added = catalog.Layer(tip)
        another = replace(edge, id=stable_id("new"), evidence_ids=(self.b.id,))
        added[another.id] = another
        added.seal()
        self.assertTrue(catalog.valid_edges(added.values(), nodes, raw.extend((self.b,))))
        self.assertFalse(check(added))
        self.assertFalse(hasattr(mid, "verified"))

    def test_projected_demand_keeps_each_position_and_shadows_by_identity(self):
        from tests.unit.test_usage_conflicts import inputs
        snapshot, rules, *_ = inputs()
        fact = snapshot.facts[-1]
        second = replace(fact, id="2"*64, evidence_ids=(self.b.id,))
        multi = replace(fact, id="3"*64, evidence_ids=(self.a.id,self.b.id))
        source = self.write((fact, second, multi), True)
        demand = FactProofDemand()
        def select(rows, kb=rules):
            return demand(replace(snapshot, facts=rows), kb)
        self.assertEqual(select(source), select(tuple(source)))
        with patch.object(Records, "by_id", side_effect=AssertionError):
            self.assertIn(self.b.id, select(source))
            overlay = source.extend((replace(second, canonical_value="unknown"),
                                     replace(multi, canonical_value="unknown")))
            self.assertEqual(select(overlay), frozenset(fact.evidence_ids))
        self.assertEqual(select(source, replace(rules, entries=())), frozenset())
        self.assertEqual(select(source), select(tuple(source)))

    def test_reused_symbol_rowid_and_rollback(self):
        from kb_scanner.analyzers.evidence_graph import _disk_symbol
        nodes = Nodes(self.store)
        self.store.db.commit()
        with self.assertRaises(ValueError):
            with self.store.write():
                symbol = _disk_symbol(nodes, "s")
                raise ValueError("abort")
        self.assertNotIn(symbol.id, nodes)
        nodes[self.main.id] = self.main
        self.assertEqual(_disk_symbol(nodes, "s"), symbol)
        queries = []
        self.store.db.set_trace_callback(queries.append)
        for n in range(5):
            nodes[self.main.id] = self.main
            nodes.bind(str(n), _disk_symbol(nodes, "s"))
        self.assertFalse(any("SELECT rowid" in q for q in queries))
        self.assertEqual(next(nodes.query(f"SELECT count(*) FROM {nodes.name}_links l "
                                          f"JOIN {nodes.name} n ON n.rowid=l.entity WHERE n.id=?", (symbol.id,)))[0], 5)
        with patch.object(self.store, "closed", True), self.assertRaises(ResourceFailure):
            _disk_symbol(nodes, "s")

    def test_scope_heads_overlay_and_configuration_fallback(self):
        from tests.unit.test_usage_session import inputs
        facts, root = inputs()
        one = facts.facts[0]
        two = replace(one, id="2"*64, metadata={"compilationContextId":"other"})
        source = self.write((one, two), True)
        self.assertEqual({row[2] for row in source.scope_heads({root.subject_id})}, {"default","other"})
        shadow = source.extend((replace(two, metadata={"compilationContextId":"changed"}), self.fact))
        self.assertEqual({row[2] for row in shadow.scope_heads({root.subject_id})}, {"changed","default"})
        self.assertFalse(list(shadow.scope_heads(set())))
        self.store.budget.cache.trim()
        self.store.db.execute(f"UPDATE records_{source.generation} SET digest=x'00' WHERE key=?", (one.id,))
        from kb_scanner.analyzers.candidate_usage.session import UsageSession
        lazy = UsageSession(replace(facts,facts=source), (root,))
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            lazy.resolve(root)

    def test_usage_materialization_reads_only_the_scope_ids_requested_by_the_closure(self):
        from kb_scanner.analyzers.candidate_usage.analysis import CandidateUsageAnalyzer
        from tests.unit.test_usage_conflicts import inputs
        from unittest.mock import Mock
        snapshot, rules, root, *_ = inputs()
        demand = Mock()
        demand.select.return_value = (root,)
        analyze = CandidateUsageAnalyzer(demand)
        base = AnalysisSnapshot()
        disk = replace(snapshot, facts=self.write(snapshot.facts, True), evidence=self.write(snapshot.evidence))
        expected = analyze.analyze(context(self.root), snapshot, rules, base)
        self.assertTrue(expected.value.entities)
        self.assertEqual(analyze.analyze(context(self.root), disk, rules, base), expected)

    def test_event_stats_are_cached_only_after_reuse_and_rebuilt_after_eviction(self):
        values = self.write((replace(self.a,kind="macro_definition"),))
        log = []
        self.store.db.set_trace_callback(log.append)
        for project in (False,True):
            for _ in range(5):
                self.assertEqual(len(values.event_sequence(self.main.id, project)), 1)
        counts = lambda: sum("COUNT(*),sum(size)" in q for q in log)
        self.assertEqual(counts(), 4)
        self.store.budget.cache.trim()
        self.assertEqual(len(values.event_sequence(self.main.id, True)), 1)
        self.assertEqual(counts(), 5)
