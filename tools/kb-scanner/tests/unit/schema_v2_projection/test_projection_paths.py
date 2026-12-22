"""投影诊断、只读快照的批查询与缓存隔离。"""
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
import unittest
from unittest.mock import patch

from kb_scanner.core import Relation
from kb_scanner.graph.catalog import Nodes, Edges, Layer
from kb_scanner.intermediate import IntermediateStore
from kb_scanner.projection.v2 import endpoints
from kb_scanner.spool import put, RecordIndex, Records
from kb_scanner.working_set import ResourceFailure
from tests.performance.projection_probe import Meter, Reach, paired
from tests.unit.evidence_graph.support import file, evidence
from tests.unit.test_memory_bounded import budget


class Diagnostics(unittest.TestCase):
    def test_clock_and_iterator_do_not_charge_consumer_time(self):
        now = [1]
        def ticks():
            return now[0]
        def cursor():
            for i in range(2):
                now[0] += 3
                yield i
        m = Meter(ticks,ticks,lambda:dict(read_bytes=2*ticks()))
        for value in m.stream("rows",cursor()):
            now[0] += 100
        m.stop("all",m.start)
        self.assertEqual(dict(calls=3,ns=6,cpu=6),dict(m.times["rows"]))
        self.assertEqual(412,m.times["all"]["read_bytes"])

    def test_interleaved_rounds(self):
        data = [(k,v,v,("source","rules","module"),k) for k,v in
                zip("1a 1b 2a 2b 3a 3b".split(),["2.0","3.0","3.0","2.0","2.0","3.0"])]
        self.assertEqual([("1a","1b"),("2b","2a"),("3a","3b")],paired(reversed(data)))
        for bad in [[],data[:1],[("1a","3.0","3.0",data[0][3],"ok")],
                    [("1a","2.0","3.0",data[0][3],"ok")],
                    [("1a","2.0","2.0",("a"*64,"b"*64,"c"),"ok")]]:
            with self.assertRaises(ValueError):
                paired(data[1:] + bad + (bad if bad==data[:1] else []))

    def test_reach_unique_across_flushes(self):
        store = self.enterContext(IntermediateStore(Path(self.enterContext(TemporaryDirectory())),budget()))
        store.budget.batch = 512
        reach = Reach(store)
        self.assertIsNone(reach.result()["TE"])
        reach.total = 4
        for i in range(3):
            reach.mark(str(i),0)
            reach.mark("0",1)
            reach.mark("0",2)
            reach.flush()
        result = reach.result()
        self.assertEqual((3,1,1,3,1/3,.25),tuple(result[k] for k in ("E","T","U","visits","TE","TR")))
        reach.total += 512
        for i in range(512):
            reach.mark("cold-"+str(i),0)
        self.assertLess(len(reach.batch),512)
        self.assertEqual(515,reach.result()["E"])


class Paths(unittest.TestCase):
    def setUp(self):
        self.store = self.enterContext(IntermediateStore(Path(self.enterContext(TemporaryDirectory())),budget()))
        base = file("main.c")
        self.a = evidence(base,"call_expression","foo",1)
        self.b = evidence(base,"macro_replacement_token","bar",2)
        with self.store.write() as gen:
            for item in (self.a,self.b):
                put(self.store,gen,item)
        records = RecordIndex(Records(self.store,gen))
        nodes = Nodes(self.store)
        nodes["a"*64] = replace(base,id="a"*64,properties={"sourceEvidenceId":self.a.id})
        nodes["b"*64] = replace(base,id="b"*64,properties={"factId":"f"})
        nodes.seal()
        edges = Edges(self.store)
        for rid in ("d"*64,"b"*64,"c"*64):
            edges[rid] = Relation(rid,"calls","a"*64,"b"*64,(self.b.id,))
        edges.seal()
        self.snap = NS(entities=nodes,relations=edges,evidence=records,facts={})

    def test_batch_hits_negative_and_generation_checks(self):
        self.store.budget.batch = 90
        traced = []
        self.store.db.set_trace_callback(traced.append)
        rows = list(endpoints.indexed_relations(self.snap,{"calls"}))
        self.assertEqual(["b"*64,"c"*64,"d"*64],[e.id for e,_ in rows])
        self.assertTrue(all(x=={"a"*64:"e:"+self.a.id} for _,x in rows))
        self.assertEqual(1,sum("WHERE id IN" in sql for sql in traced))
        iterator = endpoints.indexed_relations(self.snap,{"calls"})
        next(iterator)
        self.store.sealed.clear()
        with self.assertRaises(ResourceFailure):
            next(iterator)

    def test_pressure_eviction_and_unsealed(self):
        self.store.budget.batch = 90
        with patch.object(endpoints,"_resolve",wraps=endpoints._resolve) as reads:
            rows = endpoints.indexed_relations(self.snap,{"calls"})
            next(rows)
            self.store.budget.cache.trim()
            next(rows)
            self.store.budget.pressure = True
            next(rows)
            self.assertEqual(3,reads.call_count)
        self.snap.entities.sealed = False
        self.assertIsNone(next(endpoints.indexed_relations(self.snap,{"calls"}))[1])

    def test_single_multi_chunk_and_override(self):
        from kb_scanner.core import NormalizedFact
        from kb_scanner.projection.v2.bindings import single_ref
        fact = NormalizedFact("e"*64,"usage","a"*64,"value","file",(self.a.id,))
        multi = replace(fact,id="f"*64,evidence_ids=(self.a.id,self.b.id))
        chunk = replace(fact,id="1"*64)
        with self.store.write() as gen:
            put(self.store,gen,fact)
            put(self.store,gen,multi)
            from kb_scanner.spool import encode
            data = encode(chunk)
            self.store.put(gen,chunk.id,"","usage","",iter([data[:8],data[8:]]),ref=self.a.id)
        index = RecordIndex(Records(self.store,gen,fact=True))
        self.assertEqual(self.a.id,single_ref(index,fact.id))
        self.assertIsNone(single_ref(index,multi.id))
        self.assertEqual(self.a.id,single_ref(index,chunk.id))
        index.extra[multi.id] = replace(fact,id=multi.id)
        self.assertEqual(self.a.id,single_ref(index,multi.id))
        self.store.db.execute(f"UPDATE records_{gen} SET ref='wrong' WHERE key=?",(fact.id,))
        with self.assertRaises(ResourceFailure):
            single_ref(index,fact.id)
        self.store.db.execute(f"UPDATE records_{gen} SET digest=x'00'")
        with self.assertRaises(ResourceFailure):
            single_ref(index,fact.id)

    def index(self, mode):
        from kb_scanner.projection.v2.source_chain import SourceChainIndex, demand
        token = demand.STRATEGY.set(mode)
        try:
            return SourceChainIndex(self.snap)
        finally:
            demand.STRATEGY.reset(token)

    def test_reverse_mid_override_and_branch(self):
        from kb_scanner.projection.v2.bindings import Bindings
        entities = Layer(self.snap.entities)
        entities["e"*64] = replace(entities["a"*64],id="e"*64)
        entities.seal()
        self.snap.entities = entities
        edges = Layer(self.snap.relations)
        edges["b"*64] = Relation("b"*64,"guarded_by","b"*64,"e"*64,(self.b.id,),
                                   metadata={"branchSelection":{"evidenceId":self.a.id}})
        edges["0"*64] = Relation("0"*64,"calls","e"*64,"b"*64,(self.b.id,),
                                  metadata={"macroEffect":{"invocationId":self.a.id,"translationUnit":"a.c"}})
        edges.seal()
        self.snap.relations = edges
        self.store.budget.batch = 128
        full,lazy = self.index("full"),self.index("demand")
        self.assertIsNotNone(lazy.stored.lazy)
        self.assertEqual(full.macro_files,lazy.macro_files)
        for anchor in (self.a.id,self.b.id):
            for key in ("e:"+anchor,"n:"+"b"*64,"n:absent"):
                for field in (True,False):
                    for owner in (None,self.a.id,self.b.id):
                        args = key,field,anchor,owner
                        self.assertEqual(list(full.stored.adjacent(*args)),list(lazy.stored.adjacent(*args)))
            for count in (1,2,256):
                self.assertEqual(full.query(anchor,max_visited=count),lazy.query(anchor,max_visited=count))
        self.assertEqual(["0"*64,"c"*64,"d"*64],[
            arc.relation_ids[0] for arc in lazy.stored.adjacent("e:"+self.b.id,True,self.b.id,None)])
        self.snap.evidence.extra[self.b.id] = replace(self.b,location=None)
        self.assertIsNone(Bindings(self.snap).kind(self.b.id))
        self.snap.evidence.extra.clear()
        self.store.budget.pressure = True
        self.assertEqual(full.query(self.b.id),lazy.query(self.b.id))

    def test_failure_is_not_an_implicit_retry(self):
        edges = self.snap.relations
        self.store.db.execute(f"UPDATE {edges.name} SET src='bad'")
        with self.assertRaises(ResourceFailure):
            self.index("demand")
        self.store.db.execute(f"UPDATE {edges.name} SET digest=x'00'")
        for mode in ("full","demand"):
            with self.assertRaisesRegex(ResourceFailure,"scratch-invalid"):
                self.index(mode)

    def test_unavailable_direction_falls_back_before_projection(self):
        self.store.db.execute(f"DROP INDEX {self.snap.relations.name}_dst")
        self.assertIsNone(self.index("demand").stored.lazy)
        with patch.object(self.store.budget,"admit",side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.index("full")

    def test_bounded_batch_error(self):
        from kb_scanner.projection.v2.source_chain import _StoredArcs, Arc
        table = _StoredArcs(self.store)
        for i in range(257):
            table.add(Arc("a","b","calls",(str(i),)),None,None)
        self.assertEqual(1,len(table.batch))
        with patch.object(self.store,"_account",side_effect=ResourceFailure("scratch-full")):
            with self.assertRaisesRegex(ResourceFailure,"scratch-full"):
                table.seal()
        self.store.db.rollback()
        self.assertEqual(0,self.store.db.execute(f"SELECT count(*) FROM {table.table}").fetchone()[0])

    def test_diagnostic_probe_counts_actual_filtered_and_published_relations(self):
        from tests.performance.projection_probe import install
        from kb_scanner.projection.v2 import source_chain as sc
        from kb_scanner.projection.v3.projector import SchemaV3ReportProjector
        from .support import context, graph_with_source
        import json
        path = self.store.path/"audit.json"
        with install(path):
            self.assertEqual(2,len(list(self.snap.entities)))
            edges = Layer(self.snap.relations)
            edges["9"*64] = Relation("9"*64,"defines","a"*64,"a"*64,(self.a.id,))
            edges.seal()
            self.snap.relations = edges
            list(sc.indexed_relations(self.snap, {"calls"}))
            for strategy in ("full", "demand"):
                index = self.index(strategy)
                index.query(self.a.id)
                index.query(self.b.id)
                self.store.budget.pressure = True
                self.assertEqual(3,len(list(index.stored.adjacent("e:"+self.a.id,False,self.a.id,None))))
                self.store.budget.pressure = False
            args = graph_with_source(self.store.path)
            result = SchemaV3ReportProjector().project(context(self.store.path,version="3.0"),*args[1:])
            self.assertTrue(path.exists(),result.diagnostics)
            data = json.loads(path.read_text())
            self.assertEqual(3,data["reach"]["T"])
            self.assertGreater(data["reach"]["visits"],3)
            self.assertTrue(data["timing"]["firstFinding"]["ns"])
            self.assertIn("read_bytes",data["timing"]["init"])
            self.assertGreater(data["count"]["SELECT"],0)

    def test_changed_view_rejects_even_cached_adjacency(self):
        index = self.index("demand")
        index.query(self.b.id)
        self.snap.entities = Layer(self.snap.entities)
        with self.assertRaisesRegex(ResourceFailure,"scratch-invalid"):
            index.query(self.b.id)

    def test_round_summary_and_missing_metric(self):
        from tests.performance.projection_probe import summary
        import json
        p = self.store.path
        versions = {}
        for i,key in enumerate("1a 1b 2a 2b 3a 3b".split()):
            v = "2.0" if i in (0,3,4) else "3.0"
            versions[key] = v,v
            (p/(key+".source")).write_text("manifest full\nrules rules\nmodule -\n")
            data = [dict(stage=s,event="end",elapsedSeconds=100+i,
                         timing=dict(chains=[2,i*10**9],query=[1,i*10**8]))
                    for s in ("analyzer","report_projector")]
            (p/(key+".events")).write_text("\n".join(map(json.dumps,data)))
        a,b = summary(p,versions)
        self.assertEqual((103,102,3,.2),(a["projection"],b["analyzer"],a["chains"],b["query"]))
        (p/"2a.events").write_text(json.dumps(data[0]))
        with self.assertRaises(KeyError):
            summary(p,versions)

    def test_large_fanout_preserves_budget_order(self):
        from kb_scanner.core import stable_id
        nodes = Layer(self.snap.entities)
        edges = Edges(self.store)
        with self.store.write() as gen:
            put(self.store,gen,self.a)
            for i in range(520):
                nid,eid,rid = (stable_id(k,i) for k in ("n","e","r"))
                nodes[nid] = replace(nodes["a"*64],id=nid,properties={"sourceEvidenceId":eid})
                put(self.store,gen,replace(self.a,id=eid))
                edges[rid] = Relation(rid,"calls","a"*64,nid,(eid,))
        nodes.seal()
        edges.seal()
        self.snap.entities = nodes
        self.snap.relations = edges
        self.snap.evidence = RecordIndex(Records(self.store,gen))
        a,b = [self.index(mode).query(self.a.id,max_visited=4) for mode in ("full","demand")]
        self.assertEqual(a,b)
        self.assertEqual((4,3),(a.visited,len(a.arcs)))
        self.assertIn("reference_budget_exceeded",a.reasons)
