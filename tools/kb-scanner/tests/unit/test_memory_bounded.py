"""预算、临时目录、存储契约和快照的边界测试。"""
import errno
import os
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from kb_scanner import working_set as mem, scratch as tmp
from kb_scanner.intermediate import CURRENT, IntermediateStore, CHUNK, database_errors
from kb_scanner.spool import encode, decode, put, Records, record_index, ordered_evidence
from kb_scanner.core import (Evidence, SourceSpan, SourceLocation, NormalizedFact, FrontendSnapshot,
                             NormalizedSnapshot)
from kb_scanner.working_set import MIB, ResourceFailure, MemoryBudget, WeightedLRU


def budget():
    return MemoryBudget(256 * MIB, lambda: (32 * MIB, 42 * MIB))


class AccountTests(unittest.TestCase):
    def test_loan_return_pressure_pins_and_missing_metrics(self):
        b = MemoryBudget(2048*MIB, lambda: (160*MIB, 190*MIB))
        b.analyzer_extra = 128*MIB
        base = b.cache.capacity
        with patch.object(Path, "read_text", side_effect=["2048", "512"]):
            self.assertEqual(b.container_room(), 1536)
        with patch.object(Path, "read_text", return_value="max"):
            self.assertEqual(b.container_room(), 0)
        b.container_room = lambda: 512*MIB
        with self.assertRaises(KeyboardInterrupt):
            with b.analyzer_window():
                self.assertEqual(b.loan, 128*MIB)
                self.assertEqual(b.cache.capacity, base + b.loan)
                self.assertEqual(b.borrowed, MIB)
                with b.cache.borrow("pinned", object, base+1):
                    b.sample = lambda: (160*MIB, 1900*MIB)
                    b.observe()
                    self.assertTrue(b.pressure)
                    self.assertEqual(b.loan, 0)
                    self.assertGreater(b.cache.used, base)
                raise KeyboardInterrupt
        self.assertEqual((b.cache.capacity, b.cache.used, b.borrowed), (base, 0, 0))
        self.assertEqual(b.returned, b.peak_loan)
        for sample in [(None, None), (20*MIB, None), (None, 20*MIB)]:
            b.sample = lambda: sample
            with b.analyzer_window():
                self.assertEqual(b.loan, 0)
        b.sample = lambda: (160*MIB, 190*MIB)
        with b.reserve(b.shares["parse"], "parse"), b.analyzer_window():
            self.assertEqual(b.loan, 0)
        with b.analyzer_window():
            b.container_room = lambda: 0
            b.observe()
            self.assertEqual(b.loan, 0)
        low = budget()
        low.container_room = lambda: 256*MIB
        low.analyzer_extra = 128*MIB
        with low.analyzer_window():
            self.assertEqual(low.loan, 16*MIB)
        self.assertEqual(low.returned, 16*MIB)

    def test_cost_admission_requires_reuse(self):
        c = WeightedLRU(65536)
        self.assertFalse(c.reusable(1500, 0, 300))
        self.assertFalse(c.reusable(1500, 1, 1))
        self.assertTrue(c.reusable(1500, 2, 1))
        self.assertTrue(c.reusable(1500, 1, 300))
        self.assertFalse(c.reusable(4096, 10, 4096))

    def test_limits(self):
        with patch.dict(os.environ, clear=True):
            self.assertEqual(2048, mem.configured_limit())
            for raw in ("-2", "0.5", "123456789012345678901", "１２", "", " 4"):
                os.environ["KB_SCANNER_MEMORY_LIMIT_MIB"] = raw
                with self.assertRaises(ValueError):
                    mem.configured_limit()
            for raw in ("0", "1024", "4096"):
                os.environ["KB_SCANNER_MEMORY_LIMIT_MIB"] = raw
                self.assertEqual(int(raw), mem.configured_limit())
        with patch("resource.getrlimit", side_effect=[(-1, -1), (88, 100), OSError()]):
            self.assertEqual(2048 * MIB, mem.effective_limit(0))
            self.assertEqual(88, mem.effective_limit(4096))
            self.assertEqual(1024 * MIB, mem.effective_limit(1024))
        with patch.object(Path, "read_bytes", side_effect=[b"99 8 1", b"", OSError()]), patch("os.sysconf", return_value=4):
            self.assertEqual((32, 396), mem.resident())
            self.assertEqual((None, None), mem.resident())
            self.assertEqual((None, None), mem.resident())

    def test_pressure_address_and_recovery(self):
        state = [None, None]
        b = MemoryBudget(256 * MIB, lambda: state)
        self.assertEqual(64 * MIB, b.baseline)
        self.assertLessEqual(sum(b.shares.values()), b.available)
        b.admit()
        for pair in ((170, 184), (145, 180), (10, 242)):
            state[:] = [n * MIB for n in pair]
            b.checkpoint()
            self.assertTrue(b.pressure)
            self.assertLess(b.batch, b.max_batch)
        state[:] = [0, 0]
        b.checkpoint()
        self.assertFalse(b.pressure)
        self.assertEqual(b.batch, b.max_batch)
        self.assertEqual(242 * MIB, b.peak_vsz)
        for pair in ((210, 222), (2, 255)):
            state[:] = [n * MIB for n in pair]
            with self.assertRaisesRegex(ResourceFailure, "working-set"):
                b.admit()
        with self.assertRaises(ValueError):
            b.admit(-1)
        with self.assertRaises(ResourceFailure):
            MemoryBudget(MIB, lambda: (None, None))
        with self.assertRaises(ResourceFailure):
            MemoryBudget(256 * MIB, lambda: (1, 250 * MIB))

    def test_child_memory_and_unavailable_measurements(self):
        with patch.object(mem,"resident",return_value=(10,20)), patch("os.getpid",return_value=1), patch("os.sysconf",return_value=4096):
            def read(path):
                if str(path).startswith("/proc/3/"):
                    raise FileNotFoundError()
                return "5 3 1" if path.name=="statm" else "2 3"
            self.assertEqual(mem.tree_resident(read),(10+3*4096,20+5*4096))
            self.assertEqual(mem.tree_resident(lambda _: "bad"),(10,20))
        with patch.object(mem,"resident",return_value=(None,None)):
            self.assertEqual(mem.tree_resident(),(None,None))
        b = budget()
        with self.assertRaisesRegex(RuntimeError,"parse"), b.reserve(MIB,"parse"):
            self.assertEqual(b.held["parse"],MIB)
            raise RuntimeError("parse")
        self.assertEqual((b.borrowed,b.held["parse"],b.peak_held["parse"]),(0,0,MIB))
        self.assertEqual(b.reclaims,0)

    def test_reserve_and_pinned_lru(self):
        b = budget()
        with self.assertRaises(ResourceFailure), b.reserve(110 * MIB), b.reserve(60 * MIB):
            self.fail()
        self.assertEqual(0, b.borrowed)
        c = WeightedLRU(1000)
        with c.borrow("a", lambda: 42, 50) as first, c.borrow("b", lambda: 1, 50):
            with c.borrow("a", None, 0) as other:
                self.assertEqual(first, other)
            with self.assertRaises(ResourceFailure), c.borrow("c", None, 50):
                self.fail()
        with self.assertRaises(ValueError), c.borrow("c", lambda: 5, 50):
            raise ValueError()
        self.assertNotIn("b", c.entries)
        self.assertIn("a", c.entries)
        self.assertEqual(1, c.hits)
        self.assertEqual(0, c.entries["c"].pins)
        c.trim()
        self.assertEqual((0, 3), (c.used, c.evictions))
        for weight in (-1, 2000):
            with self.assertRaises(ResourceFailure), c.borrow("d", None, weight):
                self.fail()


class TemporaryTests(unittest.TestCase):
    def test_cancel_restores_environment_and_handler(self):
        import signal
        previous = signal.getsignal(signal.SIGTERM)
        with patch.dict(os.environ,SQLITE_TMPDIR="prior"):
            with self.assertRaisesRegex(ResourceFailure,"cancelled"), tmp.scratch([],self.warn,self.path) as directory:
                self.assertEqual(str(directory),os.environ["SQLITE_TMPDIR"])
                signal.raise_signal(signal.SIGTERM)
            self.assertFalse(directory.exists())
            self.assertEqual("prior",os.environ["SQLITE_TMPDIR"])
            self.assertEqual(previous,signal.getsignal(signal.SIGTERM))
            with patch("threading.main_thread",return_value=None),tmp.local_runtime(self.path):
                self.assertEqual("prior",os.environ["SQLITE_TMPDIR"])

    def setUp(self):
        self.path = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.warn = Mock()

    def test_space_and_isolation(self):
        with patch("shutil.disk_usage", side_effect=[SimpleNamespace(free=0), OSError()]):
            for cause in ("scratch-full", "scratch-io"):
                with self.assertRaisesRegex(ResourceFailure, cause):
                    tmp.space(self.path)
        with self.assertRaises(ResourceFailure), tmp.scratch([self.path], self.warn, self.path):
            self.fail()
        with patch("tempfile.mkdtemp", side_effect=OSError(errno.ENOSPC, "private")):
            with self.assertRaisesRegex(ResourceFailure, "scratch-full"), tmp.scratch([], self.warn, self.path):
                self.fail()
        with patch("fcntl.flock", side_effect=OSError(errno.EACCES, "private")):
            with self.assertRaisesRegex(ResourceFailure, "unavailable"), tmp.scratch([], self.warn, self.path):
                self.fail()
        with tmp.scratch([self.path / "input"], self.warn, self.path) as first:
            with tmp.scratch([], self.warn, self.path) as second:
                self.assertNotEqual(first, second)
                tmp.reclaim(first.parent, 10**10)
                self.assertTrue(first.exists())
            self.assertFalse(second.exists())
        self.assertFalse(first.exists())
        self.warn.assert_not_called()
        first.parent.chmod(0o755)
        with self.assertRaisesRegex(ResourceFailure, "unavailable"), tmp.scratch([], self.warn, self.path):
            self.fail()

    def test_cleanup_and_reclaim(self):
        with self.assertRaisesRegex(OSError, "outer"), tmp.scratch([], self.warn, self.path):
            raise OSError("outer")
        with patch("shutil.rmtree", side_effect=OSError()), tmp.scratch([], self.warn, self.path) as run:
            pass
        self.warn.assert_called_once_with("scratch-cleanup")
        other = run.parent / "run-other"
        other.mkdir()
        (other / ".owner").write_bytes(b"not ours")
        link = run.parent / "run-link"
        link.symlink_to(other)
        tmp.reclaim(run.parent, 10**10)
        self.assertFalse(run.exists())
        self.assertTrue(link.is_symlink())
        self.assertTrue(other.exists())


class StorageTests(unittest.TestCase):
    def test_macro_order_and_lazy_bindings(self):
        from dataclasses import replace
        from kb_scanner.analyzers.macro_effects import MacroEffectIndex
        from kb_scanner.analyzers.macro_session import MacroSession
        from kb_scanner.pipeline.composite import CompositeNormalizer
        from tests.unit.knowledge_detection.support import make_context, make_entity, make_evidence
        left, right = make_entity(), make_entity("later.c")
        call = make_evidence(left,"call_expression","WRAPPER")
        definition = make_evidence(right,"macro_definition","WRAPPER")
        token = replace(make_evidence(left,"macro_replacement_token","TARGET"),
                        metadata={"ordinal":1,"macroDefinitionEvidenceId":definition.id})
        primary = replace(call,parse_mode="tree_sitter_baseline")
        extra = replace(definition,subject_id=left.id,parse_mode="other")
        with self.store.write() as gen:
            for item in (token,primary,definition):
                put(self.store,gen,item)
        r = Records(self.store,gen)
        self.assertEqual([primary],MacroSession(r.extend((extra,)),{})._events(left.id))
        self.assertEqual([],MacroSession(r,{})._events("missing"))
        self.assertEqual([definition],MacroSession(r,{})._events(right.id))
        self.assertEqual([token],MacroSession(r,{}).replacements.get(definition.id))
        self.assertEqual((),MacroSession(r,{}).replacements.get("missing"))
        self.assertEqual({call.id}, MacroEffectIndex(r,{"TARGET"}).demanded_calls)
        self.assertTrue(r.definition(definition.id,"macro_definition"))
        self.assertFalse(r.definition("missing","macro_definition"))
        self.assertFalse(r.definition(call.id,"macro_definition"))
        context = make_context(self.path)
        normal = CompositeNormalizer()
        result = normal.normalize(context, FrontendSnapshot((left,right),r))
        self.assertIsNotNone(result.value)
        self.assertIsNone(normal.normalize(context, FrontendSnapshot((left,),r)).value)
        with self.store.write() as gen:
            put(self.store,gen,token)
        self.assertIsNone(normal.normalize(context,FrontendSnapshot((left,),Records(self.store,gen))).value)

    def test_long_cursor_pressure_and_mock_transactions(self):
        store = self.store
        with store.write() as gen:
            for i in range(512):
                store.put(gen,str(i),"s","call","",[b"x"])
        with patch.object(store.budget,"admit",side_effect=ResourceFailure("working-set-exhausted")):
            with self.assertRaises(ResourceFailure):
                list(store.rows(gen))
        fake = Mock()
        with IntermediateStore(self.path,budget(),connect=lambda _:fake) as tmpstore:
            with self.assertRaises(ResourceFailure),tmpstore.write() as gen:
                fake.commit.side_effect = sqlite3.OperationalError("failed")
                tmpstore.put(gen,"k","s","kind","",[b"x"])
            fake.rollback.assert_called_once()
            self.assertNotIn(gen,tmpstore.sealed)

    def setUp(self):
        self.path = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.store = self.enterContext(IntermediateStore(self.path, budget(), batch_rows=2))

    def test_macro_lookup_seeks_by_definition_instead_of_all_same_kind_rows(self):
        s = self.store
        with s.write() as gen:
            for n in range(96):
                s.put(gen, str(n), "source", "macro_replacement_token", f"macro-{n}", (b"x",))
            s.put(gen, "aaa", "source", "macro_parameter", "macro-5", (b"y",))
        statements = []
        s.db.set_trace_callback(statements.append)
        try:
            rows = list(s.rows(gen, kind="macro_replacement_token", ordering="macro-5"))
        finally:
            s.db.set_trace_callback(None)
        self.assertEqual([row[0] for row in rows], ["5"])
        query = next(sql for sql in statements if sql.startswith("SELECT key,seq,"))
        plan = str(s.db.execute("EXPLAIN QUERY PLAN " + query).fetchall())
        self.assertIn(f"by_ordering_{gen}", plan)
        self.assertNotIn("TEMP B-TREE", plan)
        self.assertEqual(list(s.rows(gen, kind="macro_parameter", ordering="absent")), [])

    def test_sorted_indexes_are_built_only_on_publication(self):
        s = self.store
        db = s.db
        self.assertLessEqual(abs(db.execute("PRAGMA cache_size").fetchone()[0]),8192)
        for n in (1,2):
            with s.write() as gen:
                for key in ("z","b","a","z"):
                    s.put(gen,key,"s","k",key,(bytes([n])*(CHUNK+2),))
                self.assertFalse(db.execute(f"PRAGMA index_list(records_{gen})").fetchall())
            self.assertEqual(s.count_rows(gen),3)
            for name in ("subject","kind","ordering"):
                plan = db.execute(f"EXPLAIN QUERY PLAN SELECT key FROM records_{gen} "
                                  f"WHERE {name}=? ORDER BY key",("a",)).fetchall()
                self.assertIn(f"by_{name}_{gen}",str(plan))
        for gen in (1,2):
            with s.read(gen,"z") as value:
                self.assertEqual(value,bytes([gen])*(CHUNK+2))
        self.assertEqual(db.execute("SELECT COUNT(*) FROM parts").fetchone()[0],6)
        with patch.object(s,"_seal",side_effect=sqlite3.OperationalError()):
            with self.assertRaises(ResourceFailure),s.write() as gen:
                s.put(gen,"z","","","",(b"q",))
        self.assertNotIn(gen,s.sealed)

    def test_lifecycle(self):
        s = self.store
        with s.write() as first:
            s.put(first,"id","","kind","",(b"b"*(CHUNK+1),))
            s.put(first,"id","","kind","",(b"only",))
        self.assertEqual(0,s.db.execute("SELECT COUNT(*) FROM parts").fetchone()[0])
        with s.read(first,"id") as value:
            self.assertEqual(b"only",value)
        self.assertIs(CURRENT.get(), s)
        with self.assertRaises(ResourceFailure):
            s.put(None, "", "", "", "", [])
        with self.assertRaises(ValueError), s.write() as failed:
            s.put(failed, "x", "", "", "", [b"a"*CHUNK, b"b"])
            self.assertGreater(s.commits, 0)
            with self.assertRaises(ResourceFailure), s.write():
                self.fail()
            raise ValueError()
        with self.assertRaises(ResourceFailure):
            list(s.rows(failed))
        with s.write() as g:
            s.put(g, "b", "source", "k", "0", [b"b"*(CHUNK+1)])
            s.put(g, "a", "other", "n", "1", [b"a"])
            with self.assertRaises(ResourceFailure):
                list(s.rows(g))
        self.assertEqual([("a",), ("b",)], list(s.rows(g, keys_only=True)))
        self.assertEqual(["other", "source"], list(s.subjects(g)))
        self.assertEqual(["b", "a"], [x[0] for x in s.rows(g, ordered=True)])
        self.assertEqual(1, len(list(s.rows(g, subject="other", kind="n"))))
        with s.read(g, "b") as first, s.read(g, "b") as second:
            self.assertIs(first, second)
            self.assertEqual(first, b"b"*(CHUNK+1))
        with self.assertRaises(ResourceFailure), s.read(g, "absent"):
            self.fail()
        with self.assertRaises(ResourceFailure), s.write() as g:
            s.put(g, "b", "", "", "", [b""])
        with IntermediateStore(self.path, budget(), connect=lambda _: sqlite3.connect(":memory:")) as child:
            self.assertIs(CURRENT.get(), child)
        self.assertIs(CURRENT.get(), s)
        with self.assertRaises(ResourceFailure):
            list(child.subjects(1))

    def test_source_and_build_partitions_use_indexed_queries(self):
        from dataclasses import replace
        from tests.unit.test_test_content import fixture, run
        from kb_scanner.spool import build_partition, kind_in_id_order
        facts, anchor = fixture()
        items = facts.evidence
        extras = items[-2:]
        with self.store.write() as gen:
            for item in items[:-2]:
                put(self.store,gen,item)
        records = Records(self.store,gen).extend(extras + extras)
        with patch.object(Records,"__iter__",side_effect=AssertionError("unexpected full read")):
            self.assertEqual(sorted(extras,key=lambda x:x.id),list(build_partition(records)))
            self.assertEqual(list(kind_in_id_order(records,"call_expression")),
                             list(kind_in_id_order(items,"call_expression")))
        self.assertEqual(run(facts,{anchor.id}),run(replace(facts,evidence=records),{anchor.id}))
        rows = Records(self.store,gen,True,(SimpleNamespace(id="z",kind="build",scope="A"),
                                           SimpleNamespace(id="a",kind="build",scope="B")))
        self.assertEqual(["z","a"],[r.id for r in build_partition(rows)])

    def test_invalid(self):
        db = Mock()
        db.executescript.side_effect = sqlite3.OperationalError("private")
        with self.assertRaisesRegex(ResourceFailure, "scratch-io"):
            IntermediateStore(self.path, budget(), connect=lambda _: db)
        db.close.assert_called_once()
        error = sqlite3.OperationalError()
        error.sqlite_errorcode = sqlite3.SQLITE_FULL
        with self.assertRaisesRegex(ResourceFailure, "scratch-full"), database_errors():
            raise error
        with self.store.write() as gen:
            self.store.put(gen, "k", "", "", "", [b"1", b"2"])
        row, = self.store.rows(gen)
        for index, value in ((5,0),(4,b"wrong"),(3,5),(2,b"")):
            values = list(row)
            values[index] = value
            with self.assertRaises(ResourceFailure):
                list(self.store.blocks(values))
        self.store.db.execute("update parts set ordinal=7")
        with self.assertRaises(ResourceFailure):
            list(self.store.blocks(row))

    def test_round_trip_and_merge(self):
        path = "source/test.c"
        span = SourceSpan(SourceLocation(path, 1), SourceLocation(path, 2, 2))
        self.assertIs(path, span.end.path)
        a = Evidence("a"*64, "call_expression", "b"*64, "调用", "parser", "static", "high", span,
                     metadata={"arguments": ({"ordinal": 0},)})
        b = Evidence("c"*64, "include", "d"*64, "header", "parser", "static", "high")
        f = NormalizedFact("f"*64, "symbol", a.subject_id, "foo", "file", (a.id,))
        for record in (a,b,f):
            self.assertEqual(record, decode(encode(record), record is f))
        with self.assertRaises(ResourceFailure):
            decode(b"bad")
        with self.store.write() as gen:
            put(self.store, gen, a)
        r = Records(self.store, gen)
        self.assertEqual(a, r.by_id(a.id))
        from kb_scanner.spool import direct_call_lookup, selected_evidence, without_dialect
        from dataclasses import replace
        pair = (a.value, a.location.start)
        self.assertTrue(direct_call_lookup(r)(pair))
        self.assertTrue(direct_call_lookup(r.extend((a,)))(pair))
        self.assertFalse(direct_call_lookup(r.extend((replace(a, value="different"),)))(pair))
        self.assertFalse(direct_call_lookup(r)(("x", a.location.start)))
        self.assertEqual([a,b],list(selected_evidence(r.extend((b,)), "call_expression","include")))
        self.assertEqual([a],list(without_dialect(r.extend((replace(b,metadata={"cmake":{}}),)), "cmake")))
        self.assertEqual((a,),without_dialect((a,),"rpm"))
        self.assertEqual([b],list(selected_evidence((a,b),"include")))
        self.assertEqual([(a.subject_id, [a])], [(key,list(items)) for key,items in r.groups()])
        self.assertEqual([a,b], list(r.extend((a,b))))
        self.assertEqual([a], list(FrontendSnapshot((), r.extend((b,)).plain()).evidence))
        self.assertEqual((), NormalizedSnapshot().facts)
        with self.store.write() as gen:
            put(self.store, gen, f)
        self.assertEqual([f], list(Records(self.store, gen, True).extend((f,))))
        with self.store.write() as gen:
            self.store.put(gen, "mismatch", "", "", "", (encode(a),))
        with self.assertRaises(ResourceFailure):
            list(Records(self.store, gen))

    def test_indexed_and_sequential_paths(self):
        a = Evidence("a"*64, "include", "b"*64, "a", "p", "m", "h")
        b = Evidence("c"*64, "include", "b"*64, "b", "p", "m", "h")
        with self.store.write() as gen:
            put(self.store, gen, a)
        records = Records(self.store, gen).extend((b,))
        self.assertIs(records, ordered_evidence(records))
        self.assertEqual([a, b], ordered_evidence((b,a)))
        self.assertEqual({a.id:a, b.id:b}, record_index(records))
        self.store.budget.cache.trim()
        self.store.budget.cache.capacity = 2048
        index = record_index(records)
        self.assertEqual([a.id, b.id], list(index))
        self.assertEqual(a, index[a.id])
        self.assertEqual(b, index[b.id])
        self.assertEqual([a,b], list(index.values()))
        self.assertEqual([(a.id,a),(b.id,b)], list(index.items()))
        with self.assertRaises(KeyError):
            _ = index["absent"]
        self.store.budget.pressure = True
        self.assertEqual([a,b],list(records))

    def test_composite_and_error_paths(self):
        from kb_scanner.core import StageResult, CompletionStatus as Status
        from kb_scanner.pipeline.composite import CompositeNormalizer, CompositeAnalyzer, _merge_frontend
        from tests.unit.knowledge_detection.support import make_context, make_entity, make_evidence
        left, right = make_entity(), make_entity("other.c")
        entities = left, right
        first = make_evidence(left, "call_expression", "foo")
        second = make_evidence(right, "include", "x.h")
        cmake = make_evidence(right, "build_argument", "-O3")
        context = make_context(self.path)
        with self.store.write() as gen:
            put(self.store, gen, first)
        front = _merge_frontend(StageResult(FrontendSnapshot(entities, Records(self.store, gen))),
                                StageResult(FrontendSnapshot((), (second, cmake))))
        expected = CompositeNormalizer().normalize(context, FrontendSnapshot(entities,(first, second, cmake)))
        result = CompositeNormalizer().normalize(context, front.value)
        self.assertEqual(expected.status, result.status)
        self.assertEqual(expected.value.evidence, tuple(result.value.evidence))
        self.assertEqual(expected.value.facts, tuple(result.value.facts))
        failed = StageResult(None, Status.FAILED)
        source = Mock()
        source.analyze.return_value = failed
        self.assertIs(failed, CompositeAnalyzer(source=source).analyze(context,result.value,None))
        subset = source.analyze.call_args.args[1]
        self.assertEqual({first.id, second.id}, {x.id for x in subset.evidence})
        self.assertFalse(any(x.kind.startswith("build_") for x in subset.facts))

        cpp, build = Mock(), Mock()
        normalizer = CompositeNormalizer(cpp=cpp, build=build)
        cpp._compiler_argument_evidence.return_value = ((), ())
        cpp.normalize.return_value = failed
        self.assertIsNone(normalizer.normalize(context,front.value).value)
        build.normalize.assert_not_called()
        cpp.normalize.return_value = StageResult(NormalizedSnapshot(), Status.PARTIAL)
        build.normalize.return_value = failed
        self.assertIsNone(normalizer.normalize(context,front.value).value)
        build.normalize.return_value = StageResult(NormalizedSnapshot(), Status.PARTIAL)
        self.assertEqual(Status.PARTIAL, normalizer.normalize(context,front.value).status)

    def test_file_boundary_and_quota(self):
        from kb_scanner.core import WorkspaceSnapshot, StageResult
        from kb_scanner.frontends.cpp.frontend import CppFrontend
        from tests.unit.knowledge_detection.support import make_context, make_evidence
        paths = ("sample.c","last.c")
        for path in paths:
            (self.path / path).write_text("int n;", encoding="utf-8")
        records = []
        def collect(context,root,path,entity,**options):
            item = make_evidence(entity,"call_expression",path)
            records.append(item)
            return StageResult((item,))
        parser = Mock()
        parser.analyze_file.side_effect = collect
        with patch("kb_scanner.frontends.cpp.frontend.MAX_TOTAL_SOURCE_BYTES", 6):
            result = CppFrontend(tree_sitter=parser).analyze(make_context(self.path), WorkspaceSnapshot(self.path, paths))
        self.assertEqual(2, len(records))
        self.assertEqual(sorted(records,key=lambda x:x.id),list(result.value.evidence))
        self.assertGreaterEqual(self.store.commits, 2)

    def test_graph_indexes_and_ordered_search(self):
        from kb_scanner.graph.disk import DiskGraph
        from kb_scanner.graph.store import NetworkXGraphStore, _relation_key
        from tests.unit.evidence_graph.test_graph_store import entity, relation
        from dataclasses import replace
        a,b,c = nodes = tuple(map(entity,"abc"))
        hit = replace(relation(a,b),evidence_ids=("a"*64,))
        edges = tuple(sorted((hit, relation(b,c),relation(b,a),relation(a,c)),key=_relation_key))
        graph = DiskGraph(self.store, {x.id:x for x in nodes}, edges)
        base = NetworkXGraphStore()
        for node in nodes:
            base.add_entity(node)
        for edge in edges:
            base.add_relation(edge)
        self.assertEqual(graph.entity(a.id),a)
        self.assertEqual(graph.incoming(b.id), (hit,))
        self.assertEqual(graph.outgoing(a.id),base.outgoing(a.id))
        self.assertEqual(graph.outgoing(a.id,"missing"),())
        for depth in (1,2,4):
            for demand in (None, {"a"*64}, set()):
                kwargs = dict(max_depth=depth, required_evidence_ids=demand)
                targets = (c.id,a.id)
                expected = base.plan_queries((a.id,),targets,**kwargs)
                plan = graph.plan_queries((a.id,),targets,**kwargs)
                self.assertEqual(tuple(plan.get(a.id)),expected.get(a.id,()))
        with self.assertRaises(ValueError):
            graph.plan_queries((),(),max_depth=0)
        result = graph.search_paths(a.id,c.id,max_depth=3,max_visited=1,max_paths=3)
        self.assertEqual((True,1,"max-visited"),(result.truncated,result.visited,result.reason))
        self.assertEqual(base.search_paths(a.id,c.id,max_depth=3,max_visited=8,max_paths=2),
                         graph.search_paths(a.id,c.id,max_depth=3,max_visited=8,max_paths=2))

    def test_shared_search_matches_single_target_including_stop_reason_and_visit_count(self):
        from dataclasses import replace
        from itertools import product
        from kb_scanner.analyzers.proof import ProofPathResolver
        from kb_scanner.graph.catalog import Edges
        from kb_scanner.graph.disk import DiskGraph
        from kb_scanner.graph.store import NetworkXGraphStore
        from tests.unit.evidence_graph.test_graph_store import entity, relation

        nodes = {name:entity(name) for name in "abcdef"}
        table = Edges(self.store)
        memory = NetworkXGraphStore()
        for node in nodes.values():
            memory.add_entity(node)
        for i, (src, dst) in enumerate(("ab", "ab", "ab", "ac", "ad", "da", "dc", "de", "ec")):
            edge = replace(relation(nodes[src], nodes[dst], suffix=str(i)), evidence_ids=("a"*64,))
            table[edge.id] = edge
            memory.add_relation(edge)
        disk = DiskGraph(self.store, {x.id:x for x in nodes.values()}, table.values())
        source = nodes["a"].id
        targets = [nodes[x].id for x in "bcdef"] + ["missing"]
        for depth, visits, paths in product((1,2,4), (1,3,9,30), (1,2,4)):
            limits = dict(max_depth=depth, max_visited=visits, max_paths=paths)
            expected = [(key,memory.search_paths(source,key,**limits)) for key in targets]
            self.assertEqual(list(disk.search_many(source,iter(targets),**limits)), expected, limits)
        with patch.object(disk, "_steps", wraps=disk._steps) as calls:
            batch = list(disk.search_many(source, targets[:2], **limits))
            self.assertEqual(batch, expected[:2])
            self.assertEqual(sum(call.args[0] == source for call in calls.call_args_list), 1)
        for keys in ([source, nodes["d"].id], targets[:1], [], targets[:2]*1025):
            self.assertEqual(list(disk.search_many(source, keys, **limits)),
                             [(key,memory.search_paths(source,key,**limits)) for key in keys])
        missing = list(disk.search_many("missing", targets, **limits))
        self.assertTrue(all(value.reason == "missing-endpoint" for _,value in missing))
        with self.assertRaises(ValueError):
            list(disk.search_many(source, targets, max_depth=0, max_paths=1, max_visited=2))
        for required in (None, {"a"*64}):
            args = ([source], targets, table.values())
            self.assertEqual(ProofPathResolver(disk).resolve(*args, required_evidence_ids=required),
                             ProofPathResolver(memory).resolve(*args, required_evidence_ids=required))
        self.store.db.execute(f"UPDATE {table.name} SET digest=X'00' WHERE src=?", (source,))
        with self.assertRaisesRegex(ResourceFailure, "scratch-invalid"):
            list(disk.search_many(source, targets[:2], **limits))

    def test_projection_batch_checks_source_identity_on_reload(self):
        from kb_scanner.projection.v2.context import SourceContextProjector
        reader = Mock(side_effect=["int a;", "int a;", OSError("gone")])
        projector = SourceContextProjector(Path("/project"), reader=reader)
        span = SourceSpan(SourceLocation("demo.c", 1, 1), SourceLocation("demo.c", 1, 4))
        original = projector.project(span)
        self.assertIs(original, projector.project(span))
        self.assertEqual("int a;", original.context.lines[0].text)
        projector.release_batch()
        self.assertFalse(projector._line_models or projector._projections or projector._cache)
        self.assertEqual(original, projector.project(span))
        projector.release_batch()
        with self.assertRaisesRegex(ValueError, "source changed"):
            projector.project(span)
        self.assertEqual(3, reader.call_count)
        for previous in ("int a;", OSError("missing")):
            projector = SourceContextProjector(Path("/project"), reader=Mock(side_effect=[previous, "int b;"]))
            projector.project(span)
            projector.release_batch()
            with self.assertRaisesRegex(ValueError, "source changed"):
                projector.project(span)

    def test_projection_rollover_by_bytes_count_pressure_and_interruption(self):
        from kb_scanner.projection.v2.mapper import V2FindingMapper
        from kb_scanner.projection.v2.chain import EvidenceChainBuilder
        from kb_scanner.projection.v2.candidate_usage import CandidateUsageProjection
        from kb_scanner.projection.v2.context import SourceContextProjector
        mapper = object.__new__(V2FindingMapper)
        mapper._source_context = SourceContextProjector(Path("/project"))
        chain = mapper._chain_builder = object.__new__(EvidenceChainBuilder)
        usage = mapper._usage = object.__new__(CandidateUsageProjection)
        chain._incoming_cache, chain._edge_cache, chain._step_cache = {}, {}, {}
        usage._source_views, usage._line_views, usage.decisions = {}, {}, {}
        caches = (chain._incoming_cache, chain._edge_cache, chain._step_cache,
                  usage._source_views, usage._line_views, usage.decisions, mapper._source_context._cache)
        def collect(item):
            for cache in caches:
                cache[item.id] = True
            return item.id
        mapper._finding = collect
        store = SimpleNamespace(written=0, budget=SimpleNamespace(batch=4096, pressure=False))
        snapshot = SimpleNamespace(classifications=[SimpleNamespace(id=i) for i in reversed(range(132))])
        iterator = mapper.iter_findings(snapshot, store=store)
        for i in range(128):
            self.assertEqual(i, next(iterator))
        self.assertTrue(all(len(c) == 128 for c in caches))
        for i in (128, 129, 130):
            store.written = 4096 if i >= 129 else 0
            store.budget.pressure = i == 130
            self.assertEqual(i, next(iterator))
            self.assertTrue(all(list(c) == [i] for c in caches))
        iterator.close()
        self.assertTrue(all(not c for c in caches))

    def test_v2_spooled_output_is_identical(self):
        from tests.unit.schema_v2_projection.support import report
        from kb_scanner.projection.v2.pages import FindingPages, coalesce, V2ValidationError
        from kb_scanner.projection.v2 import renderers as r
        model = report()
        items = tuple(x.model_copy(update={"conclusion":x.conclusion.model_copy(
            update={"suggestion_en":"Review the call."})}) for x in model.findings)
        model = model.model_copy(update={"findings":items})
        envelope = model.model_copy(update={"findings":()})
        pages = FindingPages(self.store, reversed(items))
        self.assertEqual(len(items), len(pages))
        self.assertEqual([x.conclusion for x in items], [x.conclusion for x in pages])
        self.assertEqual(r.render_json(model), b"".join(r.render_json_chunks(envelope,pages)))
        self.assertEqual(r.render_html(model), b"".join(r.render_html_chunks(envelope,pages)))
        self.assertEqual(r.render_log(model), b"".join(r.log_chunks(envelope,pages)))
        with self.assertRaises(V2ValidationError):
            FindingPages(self.store, (*items,items[0]))
        with patch("kb_scanner.projection.v2.pages.scope_lines",return_value=["scope"]):
            self.assertIn(b"scope\n",b"".join(FindingPages(self.store,items).log_chunks()))
        self.assertEqual([b"0", b"a"*70000, b"bc"], list(coalesce((b"0",b"a"*70000,b"b",b"c"))))
        self.assertEqual([], list(coalesce(())))

    def test_bounded_child(self):
        from tests.performance import bounded_child as child
        def read(path):
            if path.name == "memory.current":
                raise OSError()
            return "max" if path.name == "memory.max" else "2026"
        self.assertEqual(child.container_memory(read),{"current":2026,"limit":None,"peak":2026})
        self.assertEqual(child.container_memory(Mock(side_effect=OSError())),
                         {"current":None,"limit":None,"peak":None})
        with patch.object(child, "resident", return_value=(12,13)), patch.object(child,"monotonic",return_value=42):
            event = child.metrics({"stage":"frontend"})
            self.assertEqual((12,13,42), (event["rss"],event["vsz"],event["timestamp"]))
        with patch("builtins.print") as write:
            child.emit({"stage":"normalizer"})
            self.assertIn("normalizer", write.call_args.args[0])
        with patch.object(child, "create_default_profile", return_value=Mock(__dataclass_fields__={})), \
                patch.object(child, "observe", return_value=Mock()), patch.object(child, "ScanApplication") as app:
            self.assertIs(app.return_value,child.application())
        with patch.object(child.cli, "main",return_value=2):
            self.assertEqual(2,child.main())

    def test_measurement_entrypoint(self):
        import runpy, sys
        with patch.dict(sys.modules), patch("kb_scanner.cli.main",return_value=2):
            sys.modules.pop("tests.performance.bounded_child", None)
            with self.assertRaises(SystemExit) as error:
                runpy.run_module("tests.performance.bounded_child",run_name="__main__")
            self.assertEqual(2, error.exception.code)

    def test_locations_and_runner(self):
        from kb_scanner.pipeline.orchestrator import StagedPipelineRunner, observe
        from kb_scanner.core import CompletionStatus as S, StageResult
        for args in (("/outside/project", 1), ("src/a",0), ("src/a",1,0)):
            with self.assertRaises(ValueError):
                SourceLocation(*args)
        with self.assertRaises(ValueError):
            SourceSpan(SourceLocation("a.c",1), SourceLocation("b.c",2))
        with patch.object(self.store.budget,"checkpoint") as check:
            observe("frontend")
            check.assert_called_once()
        runner = StagedPipelineRunner(Mock())
        with patch.object(runner.__class__, "_run", side_effect=ResourceFailure("scratch-invalid")):
            failed = runner.run(Mock())
            self.assertEqual("scratch-invalid",failed.diagnostics[0].code)
        for value, status, stop in ((None,S.FAILED,True),(None,S.UNAVAILABLE,True),((),S.PARTIAL,False)):
            self.assertEqual(((),status,stop), runner._accept((), S.COMPLETE, StageResult(value,status)))

    def test_publisher_and_guarded_projection(self):
        from kb_scanner.projection.publisher import AtomicArtifactPublisher
        from kb_scanner.projection.v2.projector import SchemaV2ReportProjector
        from tests.unit.schema_v2_projection.support import graph_with_source
        target = self.path / "out"
        with patch("kb_scanner.projection.publisher.space", side_effect=OSError(errno.ENOSPC, "secret")), \
                self.assertRaisesRegex(ResourceFailure,"scratch-full"):
            AtomicArtifactPublisher().publish(target,{"json":(b"huge",)})
        self.assertEqual([],list(target.iterdir()))
        arguments = graph_with_source(self.path)
        result = SchemaV2ReportProjector().project(*arguments)
        self.assertIsNotNone(result.value,result.diagnostics)
        self.assertEqual(3,len(result.value))
        with patch("kb_scanner.projection.publisher.space", side_effect=ResourceFailure("scratch-full")), \
                self.assertRaisesRegex(ResourceFailure,"scratch-full"):
            SchemaV2ReportProjector().project(*arguments)

    def test_language_adapters_share_generation_and_reject_unknown_subjects(self):
        from dataclasses import replace
        from kb_scanner.core import StageResult, CompletionStatus as S, WorkspaceSnapshot
        from kb_scanner.pipeline.composite import CompositeProjectFrontend
        from kb_scanner.frontends.cpp.frontend import CppFrontend
        from tests.unit.knowledge_detection.support import make_context, make_entity, make_evidence
        from kb_scanner.spool import by_id
        parser = Mock()
        adapter = Mock()
        build = Mock()
        build.analyze.return_value = StageResult(FrontendSnapshot())
        front = CompositeProjectFrontend(cpp=CppFrontend(parser),build=build,rust=adapter)
        context = replace(make_context(self.path),languages=("c","rust"))
        workspace = WorkspaceSnapshot(self.path,("x.rs","x.c"))
        entity = make_entity("x.rs")
        item = make_evidence(entity,"call_expression","x")
        failed = StageResult(None,S.FAILED)
        parser.analyze_file.return_value = failed
        self.assertEqual(failed, front.analyze(context, workspace))
        parser.analyze_file.return_value = StageResult(())
        adapter.analyze.side_effect = (failed,StageResult(FrontendSnapshot((),(item,))),
                StageResult(FrontendSnapshot((entity,),(item,)),S.PARTIAL),
                StageResult(FrontendSnapshot()))
        for status in (S.FAILED,S.FAILED,S.PARTIAL,S.COMPLETE):
            result = front.analyze(context,workspace)
            self.assertEqual(result.status,status)
            if status is S.PARTIAL:
                self.assertEqual([item], list(by_id(result.value.evidence)))
        self.assertEqual(("x.rs",),adapter.analyze.call_args.args[1].files)

    def test_scale_guards(self):
        from tests.performance.bounded_scale import create,check
        import json, runpy, sys
        fixture = create(self.path / "source",3,2)
        with self.assertRaises(ValueError):
            create(self.path,0,1)
        with self.assertRaises(FileExistsError):
            create(self.path,3,2)
        self.assertEqual(7,fixture["minimumEvidence"])
        self.assertIn("_mm_pause()", (self.path / "source"/fixture["sentinel"]).read_text().splitlines()[3])
        stages = ("workspace_collector knowledge_provider frontend normalizer analyzer detector classifier "
                  "assessor report_projector").split()
        events = [dict(event="end",stage=stage,output=dict(evidence=7,files=3)) for stage in stages]
        report = {"project":{"filesAnalyzed":3}, "findings":[{"occurrences":[{"location":{
            "file":fixture["sentinel"],"span":{"start":{"line":4}}}}]}]}
        check(events,fixture,report)
        for sequence, expected, data in ((events[1:],fixture,report),(events,dict(fixture,files=10),report),
                (events,dict(fixture,minimumEvidence=8),report),(events,dict(fixture,line=3),report),
                (events,fixture,dict(report,findings=[]))):
            with self.assertRaises(ValueError):
                check(sequence,expected,data)
        with patch.dict(sys.modules), patch.object(sys,"argv",["test",str(self.path / "generated"),"3","2"]), \
                patch("builtins.print") as output:
            sys.modules.pop("tests.performance.bounded_scale",None)
            runpy.run_module("tests.performance.bounded_scale",run_name="__main__")
            self.assertEqual(fixture,json.loads(output.call_args.args[0]))
