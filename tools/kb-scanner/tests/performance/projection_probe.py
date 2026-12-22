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
