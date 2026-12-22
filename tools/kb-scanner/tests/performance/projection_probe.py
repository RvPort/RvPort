"""隔离子进程投影诊断。计时含子项，游标计时排除调用方；不参与制品生成。"""
from collections import Counter, defaultdict
from functools import wraps
from contextlib import ExitStack
from unittest.mock import patch
from pathlib import Path
from time import monotonic_ns, process_time_ns
from statistics import median
import json


def paired(samples):
    groups, identities = {}, set()
    for key, requested, actual, identity, metrics in samples:
        expected = "2.0" if key in ("1a", "2b", "3a") else "3.0"
        if (key in groups or requested != actual or actual != expected or
                len(identity) != 3 or not all(identity) or not metrics):
            raise ValueError("invalid sample")
        groups[key] = metrics
        identities.add(tuple(identity))
    if set(groups) != set("1a 1b 2a 2b 3a 3b".split()) or len(identities) != 1:
        raise ValueError("invalid group")
    return [(groups[v2], groups[v3]) for v2, v3 in (("1a","1b"), ("2b","2a"), ("3a","3b"))]


def summary(folder, versions):
    samples = []
    for key, (requested, actual) in versions.items():
        identity = [row.split()[0] for row in (folder / (key + ".source")).read_text().splitlines()]
        events = [json.loads(line) for line in (folder / (key + ".events")).read_text().splitlines()]
        elapsed = {e["stage"]: e["elapsedSeconds"] for e in events if e["event"] == "end"}
        times = events[-1]["timing"]
        samples.append((key, requested, actual, identity, dict(
            analyzer=elapsed["analyzer"], projection=elapsed["report_projector"],
            chains=times["chains"][1]/1e9, query=times["query"][1]/1e9)))
    rounds = paired(samples)
    return [{k: median(r[i][k] for r in rounds) for k in rounds[0][0]} for i in (0,1)]


def io():
    return {k:int(v) for k,v in (line.split(":") for line in Path("/proc/self/io").read_text().splitlines())}


class Meter:
    def __init__(self, wall=monotonic_ns, cpu=process_time_ns, read=io):
        self.wall, self.cpu, self.read = wall, cpu, read
        self.times = defaultdict(Counter)
        self.start = self.now(True)

    def now(self, sample=False):
        return dict(ns=self.wall(), cpu=self.cpu(), **(self.read() if sample else {}))

    def stop(self, tag, start):
        slot = self.times[tag]
        slot["calls"] += 1
        for k,v in self.now(len(start)>2).items():
            slot[k] += v - start[k]

    def stream(self, tag, cursor):
        cursor = iter(cursor)
        while True:
            start = self.now()
            item = next(cursor, None)
            self.stop(tag, start)
            if item is None:
                break
            yield item


class Reach:
    """R 由封存后的唯一行流计数。E/T/U 通过磁盘表按原始关系去重。"""
    def __init__(self, store):
        self.store = store
        self.db = store.db
        self.db.execute("CREATE TABLE probe_seen(id TEXT PRIMARY KEY,e INT,t INT,u INT) WITHOUT ROWID")
        self.batch = {}
        self.size = self.total = 0

    def mark(self, key, col):
        if key not in self.batch:
            self.batch[key] = [0,0,0]
            self.size += 512 + 4*len(key)
        self.batch[key][col] += 1
        if self.size >= min(self.store.budget.batch, 512*1024) or len(self.batch) >= 512:
            self.flush()

    def flush(self):
        self.store._account(self.size)
        self.db.executemany("INSERT INTO probe_seen VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                            "e=e+excluded.e,t=t+excluded.t,u=u+excluded.u",
                            ((k,*v) for k,v in self.batch.items()))
        self.batch.clear()
        self.size = 0

    def result(self):
        self.flush()
        e,t,u,te,visits,uses = self.db.execute("SELECT count(*) FILTER(WHERE e>0),count(*) FILTER(WHERE t>0),"
            "count(*) FILTER(WHERE u>0),count(*) FILTER(WHERE t>0 AND e>0),total(t),total(u) FROM probe_seen").fetchone()
        return dict(R=self.total, E=e, T=t, U=u, visits=visits, uses=uses,
                    TR=t/self.total if self.total else None, TE=te/e if e else None,
                    UR=u/self.total if self.total else None)


def install(output):
    """仅用于一次性独立测量进程，在 report_projector.start 安装。"""
    from kb_scanner.intermediate import CURRENT
    from kb_scanner.graph import catalog
    from kb_scanner.spool import RecordIndex
    from kb_scanner.projection.v2 import source_chain as sc, endpoints, projector, chain
    from kb_scanner.projection.v3 import projector as v3
    cleanup = ExitStack()
    store = CURRENT.get()
    m, reach, stats, plans = Meter(), Reach(store), Counter(), {}
    store.db.execute("CREATE TABLE probe_keys(id TEXT)")

    def hook(owner, attr, tag, measure=False, after=None):
        fn = getattr(owner, attr)
        @wraps(fn)
        def timed(*args, **kwargs):
            start = m.now(measure)
            val = fn(*args, **kwargs)
            m.stop(tag(*args, **kwargs) if callable(tag) else tag, start)
            if after:
                after(val,*args,**kwargs)
            return val
        cleanup.enter_context(patch.object(owner, attr, timed))

    def report():
        m.stop("throughPublish", m.start)
        result = reach.result()
        stats["uniqueEndpoints"] = store.db.execute(
            "SELECT count(*) FROM (SELECT id FROM probe_keys GROUP BY id)").fetchone()[0]
        stats["disk"] = sum(p.stat().st_size for p in store.path.iterdir())
        output.write_text(json.dumps(dict(timing=m.times, count=stats, reach=result, plans=plans)))

    class DB:
        def __getattr__(self, name):
            return getattr(store_db, name)

        def execute(self, sql, args=()):
            verb = sql.split()[0].upper()
            stats[verb] += 1
            tag = "sql." + verb
            if sql.startswith("CREATE INDEX"):
                tag = "index." + sql.split()[2].split("_")[-1]
            if verb == "SELECT" and len(plans)<25:
                template = sql.split(" WHERE ")[0][:100]
                if template not in plans:
                    plans[template] = list(store_db.execute("EXPLAIN QUERY PLAN " + sql,args))
            start = m.now(verb=="CREATE")
            cursor = store_db.execute(sql,args)
            m.stop(tag,start)
            return cursor

    store_db = store.db
    cleanup.enter_context(patch.object(store, "db", DB()))
    hook(store, "flush", "flush")
    hook(catalog, "sha256", "checksum")
    iterator = v3.V2FindingMapper.iter_findings
    def observe_first(*args, **kwargs):
        first = True
        for item in iterator(*args, **kwargs):
            if first:
                m.stop("firstFinding", m.start)
                first = False
            yield item
    cleanup.enter_context(patch.object(v3.V2FindingMapper,"iter_findings",observe_first))
    hook(store, "put", "stageWrite")
    hook(catalog, "restore", lambda row,edge=False:"edgeDecode" if edge else "entityDecode")
    hook(RecordIndex, "located_kind", "location")
    hook(RecordIndex, "get", lambda index,*a,**kw:"fact" if index.records.fact else "evidence")
    hook(endpoints, "_locations", "locations")
    resolve = endpoints._resolve
    def record(snapshot, ids):
        stats["requested"] += len(ids)
        store._account(128*len(ids))
        store_db.executemany("INSERT INTO probe_keys VALUES(?)", ((k,) for k in ids))
        return resolve(snapshot,ids)
    cleanup.enter_context(patch.object(endpoints, "_resolve", record))
    hook(endpoints, "_resolve", "endpoints", True)
    hook(store.db, "commit", "commit")
    hook(sc._StoredArcs, "seal", "seal", True)
    hook(sc._StoredArcs, "add", "writeArc", after=lambda _,s,a,*args:reach.mark(a.relation_ids[0],0))
    hook(sc.SourceChainIndex, "__init__", "init", True)
    hook(sc.SourceChainIndex, "query", "query")
    hook(v3.SnapshotIndex, "build", "snapshot", True)
    for module in (projector,v3):
        hook(module,"validate_candidates","candidates",True)
    hook(v3.ReferenceValidator,"validate_findings","references")
    hook(v3.AtomicArtifactPublisher, "publish", "publish", True, lambda *args,**kw:report())

    def used(value,*args,**kw):
        if not stats["findings"]:
            m.stop("firstFindingChain", m.start)
        stats["findings"] += 1
        for edge in value.edges:
            ids = [ref.id for ref in edge.provenance if ref.kind=="relation"]
            stats["synthetic"] += not ids
            for rid in ids:
                reach.mark(rid,2)
    hook(chain.EvidenceChainBuilder,"build","chains",after=used)

    if hasattr(sc,"Bindings"):
        hook(sc.Bindings, "__init__", "bindingIndex", True)
        hook(sc.Bindings, "resolve", "narrowLookup", True,
             lambda _,obj,ids:stats.update(misses=len(ids)))
        hook(sc.Bindings, "kind", "midKind")
        hook(sc._StoredArcs, "_write", "writeBatch", True)
    original = sc.indexed_relations
    def observe(snapshot,kinds,*extra):
        for edge, endpoints_map in m.stream("nextRelation",original(snapshot,kinds,*extra)):
            reach.total += 1
            stats["eligible"] += edge.kind in kinds
            stats["macro"] += bool(edge.metadata.get("macroEffect"))
            start = m.now()
            yield edge,endpoints_map
            m.stop("convertIncludingWrites",start)
    cleanup.enter_context(patch.object(sc, "indexed_relations", observe))
    query = catalog.GraphTable.query
    def rows(table,sql,args=()):
        cursor = query(table,sql,args)
        if "data,digest" in sql and sql.startswith("SELECT id,"):
            if table.db is not store.db:
                cleanup.enter_context(patch.object(table,"db",store.db))
            stats["keys"] += len(json.loads(args[0])) if args and "json_each" in sql else 0
            yield from m.stream("fetchEdge" if table.edge else "fetchNode",cursor)
        else:
            yield from cursor
    cleanup.enter_context(patch.object(catalog.GraphTable, "query", rows))
    if hasattr(sc, "demand"):
        def eligible(_,obj,edge,mids):
            start = m.now()
            mapping = obj.mapping.resolve((edge.source_id, edge.target_id))
            if next(obj.segments(edge,mapping,obj.mapping.kind),None) is not None:
                reach.mark(edge.id,0)
            m.stop("diagnosticEligibility",start)
        hook(sc.demand.Demand,"remember","midIndex",after=eligible)
        scan = sc.demand.prescan
        def checked(table):
            for edge,ends in m.stream("nextRelation",scan(table)):
                reach.total += 1
                stats["eligible"] += edge.kind in sc._KINDS
                stats["macro"] += bool(edge.metadata.get("macroEffect"))
                yield edge,ends
        cleanup.enter_context(patch.object(sc.demand, "prescan", checked))
    adjacent = sc._StoredArcs.adjacent
    def candidates(table,node,incoming,anchor,invocation):
        direction = "dst" if incoming else "src"
        start = m.now()
        if getattr(table,"lazy",None) is not None:
            cached = table.memo.get((node,incoming))
            if cached is None:
                cached = table._load((node,incoming),direction,node)
            if cached is None:
                for row in table._rows(direction,node):
                    reach.mark(row[3],1)
            else:
                for arc,branch,owner in cached:
                    reach.mark(arc.relation_ids[0],1)
        else:
            for rid, in store_db.execute(f"SELECT relation FROM {table.table} WHERE {direction}=?", (node,)):
                reach.mark(rid,1)
        m.stop("diagnosticReplay", start)
        yield from m.stream("adjacent."+direction,adjacent(table,node,incoming,anchor,invocation))
    cleanup.enter_context(patch.object(sc._StoredArcs, "adjacent", candidates))
    return cleanup
