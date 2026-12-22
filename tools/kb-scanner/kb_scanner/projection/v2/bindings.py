"""在投影期顺序读取最终视图，只为已定位的实体保留窄映射。"""
from uuid import uuid4
import json

from ...graph import catalog
from ...spool import RecordIndex, _LOCATED
from ...intermediate import database_errors
from ...working_set import ResourceFailure


def single_ref(facts, key):
    if isinstance(facts, RecordIndex) and key not in facts.extra:
        records = facts.records
        store, gen = records.store, records.generation
        store._check(gen)
        with database_errors():
            row = store.db.execute(f"SELECT key,seq,value,size,digest,version,ref FROM records_{gen} WHERE key=?",
                                   (key,)).fetchone()
        if row and row[6] and len(row[2]) == row[3] and records.fact:
            # 分块与多引用仍由 RecordIndex 解码；单块只校验身份和唯一引用。
            data = b"".join(store.blocks(row[:6]))
            fields = json.loads(data)
            if fields[0] != key or fields[5] != [row[6]]:
                raise ResourceFailure("scratch-invalid")
            return row[6]
    item = facts.get(key)
    if item is not None and len(item.evidence_ids) == 1:
        return item.evidence_ids[0]
    return None


def physical(table):
    # Layer 视图自身处理同 ID 的遮盖。移除 ORDER BY id，防止按散列键随机回表读取大列。
    for row in table.query(f"SELECT id,data,digest FROM {table.name}"):
        yield catalog.restore(row, edge=table.edge)


class Bindings:
    def __init__(self, snapshot):
        self.identity = self._identity(snapshot)
        self.evidence = snapshot.evidence
        self.store = self.evidence.records.store
        self.gen = self.evidence.records.generation
        self.db = self.store.db
        self.name = "binding_" + uuid4().hex
        self.store._check(self.gen)
        with database_errors():
            self.db.execute(f"CREATE TABLE {self.name}(node TEXT, evidence TEXT)")
            self.db.execute(f"CREATE INDEX {self.name}_locations ON records_{self.gen}(key,traits,kind) "
                            f"WHERE (traits & {_LOCATED})!=0")
            rows = []
            for node in physical(snapshot.entities):
                eid = node.properties.get("sourceEvidenceId")
                if eid is None and (key := node.properties.get("factId")) is not None:
                    eid = single_ref(snapshot.facts, key)
                if eid is not None:
                    rows.append((node.id,eid))
                    if len(rows) >= min(256, max(1,self.store.budget.batch//512)):
                        self._write(rows)
                        rows.clear()
            if rows:
                self._write(rows)
            self.store.flush()
            self.db.execute(f"CREATE INDEX {self.name}_node ON {self.name}(node,evidence)")

    @staticmethod
    def _identity(snapshot):
        return snapshot.entities, snapshot.relations, snapshot.evidence, getattr(snapshot, "facts", None)

    def check(self, snapshot):
        if any(old is not new for old,new in zip(self.identity, self._identity(snapshot))):
            raise ResourceFailure("scratch-invalid")
        self.store._check(self.gen)
        if isinstance(self.identity[-1], RecordIndex):
            snapshot.facts.records.store._check(snapshot.facts.records.generation)

    def _write(self, rows):
        ids = {eid for _,eid in rows}
        extra = self.evidence.extra
        present = {eid for eid in ids if eid in extra and extra[eid].location}
        present.update(eid for eid, in self.db.execute(
            f"SELECT key FROM records_{self.gen} INDEXED BY {self.name}_locations "
            f"WHERE (traits & {_LOCATED})!=0 AND key IN (SELECT value FROM json_each(?))",
            (json.dumps(tuple(ids.difference(extra))),)))
        self.store._account(256*len(rows))
        self.db.executemany(f"INSERT INTO {self.name} VALUES(?,?)", (row for row in rows if row[1] in present))

    def kind(self, eid):
        if eid in self.evidence.extra:
            return self.evidence.located_kind(eid)
        with database_errors():
            row = self.db.execute(f"SELECT kind FROM records_{self.gen} INDEXED BY {self.name}_locations "
                                  f"WHERE (traits & {_LOCATED})!=0 AND key=?", (eid,)).fetchone()
            return row[0] if row else None

    def resolve(self, ids):
        self.store._check(self.gen)
        with database_errors():
            return {node:"e:"+eid for node,eid in self.db.execute(
                f"SELECT node,evidence FROM {self.name} WHERE node IN (SELECT value FROM json_each(?))",
                (json.dumps(tuple(ids)),))}
