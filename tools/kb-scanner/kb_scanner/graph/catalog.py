"""扫描私有的证据图。逻辑 ID 不变，SQLite 行号仅供本次构图关联。"""
from collections import defaultdict
from collections.abc import Mapping, MutableMapping
from bisect import bisect_right
from dataclasses import replace
from hashlib import sha256
from itertools import groupby
import json

from ..core import Entity, Relation, SourceLocation, SourceSpan
from ..core.results import SealedRecords
from ..intermediate import database_errors
from ..working_set import ResourceFailure


# 仅为筛选建立投影。保留字段存在但值为 False 或 None 的记录。
_FIELDS = {key: 1 << i for i, key in enumerate((
    "macroEffect", "branchSelection", "factId", "issue", "itemKind", "autoconf", "coverageRequired"
))}


def _marks(metadata):
    return sum(_FIELDS.get(key, 0) for key in metadata)


def encode(item):
    if isinstance(item, Entity):
        span = item.location
        position = None if not span else (span.start.path, span.start.line, span.start.column,
                                          span.end.line, span.end.column)
        fields = (item.id, item.kind, item.name, position, item.properties)
    else:
        fields = (item.id, item.kind, item.source_id, item.target_id, item.evidence_ids,
                  item.confidence, item.status, item.metadata)
    data = json.dumps(fields, default=dict, separators=(",", ":")).encode()
    return data, sha256(data).digest()


def restore(row, edge=False):
    key, data, checksum = row
    if sha256(data).digest() != checksum:
        raise ResourceFailure("scratch-invalid")
    try:
        fields = json.loads(data)
        if fields[0] != key:
            raise ValueError("key")
        if edge:
            return Relation(*fields)
        if fields[3]:
            path, line, col, end, last = fields[3]
            fields[3] = SourceSpan(SourceLocation(path, line, col), SourceLocation(path, end, last))
        return Entity(*fields)
    except (KeyError, ValueError, IndexError, TypeError) as exc:
        raise ResourceFailure("scratch-invalid") from exc


class GraphRows(SealedRecords):
    """不可变代次的稳定顺序视图。按 ID 读取无须扫描整张表。"""

    def __init__(self, table, kind=None, order=None):
        self.table, self.kind, self.order = table, kind, order

    def __len__(self):
        return self.table.count(self.kind)

    def __iter__(self):
        return self.table.stream(self.kind, self.order)


class GraphTable(Mapping):
    order = "id"
    edge = False

    def __init__(self, store, prefix):
        self.store, self.db = store, store.db
        store.graph_sequence = getattr(store, "graph_sequence", 0) + 1
        self.name = prefix + str(store.graph_sequence)
        self.cache_id = object()
        self.sealed = False
        self.read_epoch = None

    def query(self, sql, args=()):
        with database_errors():
            for i, row in enumerate(self.db.execute(sql, args), 1):
                if i % 512 == 0:
                    self.store.budget.admit()
                yield row

    def __len__(self):
        return self.count()

    def count(self, kind=None):
        suffix, args = ("", ()) if kind is None else (" WHERE kind=?", (kind,))
        return next(self.query(f"SELECT COUNT(*) FROM {self.name}" + suffix, args))[0]

    def __iter__(self):
        return self.ids()

    def ids(self, kind=None):
        suffix, args = ("", ()) if kind is None else (" WHERE kind=?", (kind,))
        for key, in self.query(f"SELECT id FROM {self.name}{suffix} ORDER BY id", args):
            yield key

    def __contains__(self, key):
        if self._cached(key):
            return True
        return next(self.query(f"SELECT 1 FROM {self.name} WHERE id=?", (key,)), None) is not None

    def _cached(self, key):
        return ((self.sealed or self.read_epoch is not None) and not self.store.closed
                and not self.store.budget.pressure
                and ("graph", self.cache_id, self.read_epoch, key) in self.store.budget.cache.entries)

    def __getitem__(self, key):
        return self.point(key)

    def point(self, key, row=None, *, streaming=False):
        """封存表和证明查询期间的只读视图可复用点查。顺序扫描不挤掉高频实体。"""
        budget = self.store.budget
        slot = ("graph", self.cache_id, self.read_epoch, key)
        cacheable = (self.sealed or self.read_epoch is not None) and not self.store.closed and not budget.pressure
        if cacheable and slot in budget.cache.entries:
            with budget.cache.borrow(slot, None, 0) as item:
                return item
        if row is None:
            row = next(self.query(f"SELECT id,data,digest FROM {self.name} WHERE id=?", (key,)), None)
        if row is None:
            raise KeyError(key)
        cost = len(row[1]) * 12 + len(key) * 4 + 1024
        if not cacheable or cost > budget.cache.capacity // 2 or (
                streaming and not self.store.repeated_read(slot)):
            return restore(row, self.edge)
        with budget.cache.borrow(slot, lambda: restore(row, self.edge), cost) as item:
            return item

    def stream(self, kind=None, order=None):
        suffix, args = ("", ()) if kind is None else (" WHERE kind=?", (kind,))
        for row in self.query(f"SELECT id,data,digest FROM {self.name}{suffix} ORDER BY {order or self.order}", args):
            if kind is not None:
                yield self.point(row[0], row, streaming=True)
            else:
                yield restore(row, self.edge)

    def values(self):
        return GraphRows(self)

    def seal(self):
        with database_errors():
            self.store.flush()
            order = self.order if self.edge else "kind,label,id"
            self.db.execute(f"CREATE INDEX {self.name}_order ON {self.name}({order})")
            self.db.execute(f"CREATE INDEX {self.name}_marked ON {self.name}(marks,id) WHERE marks!=0")
            self.db.commit()
        self.sealed = True

    def charge(self, size):
        if self.sealed:
            raise ResourceFailure("scratch-invalid")
        # 证明结束后会追加派生边，任何写入都必须先结束原读取代次。
        self.read_epoch = None
        self.store._account(size)


from ..progress import advance as report_count


class Nodes(GraphTable):
    """实体本体只保存一次。后写同 ID 时，保留历史绑定的精确来源。"""

    def __init__(self, store):
        super().__init__(store, "nodes")
        self.definition_epoch = object()
        self._recent = (None, None)
        self._bindings = []
        self._binding_bytes = 0
        self.batching = False
        with database_errors():
            self.db.execute(f"CREATE TABLE {self.name}(id TEXT PRIMARY KEY,kind TEXT,label TEXT,"
                            "data BLOB,digest BLOB,marks INTEGER)")
            self.db.execute(f"CREATE TABLE {self.name}_links(eid TEXT,entity INTEGER,header BLOB)")
        self.links = Bindings(self)

    def __setitem__(self, key, entity):
        if entity.kind == "macro_definition":
            self.definition_epoch = object()
        data, digest = encode(entity)
        self.charge(len(data) + 128)
        with database_errors():
            row = self.db.execute(f"INSERT INTO {self.name} VALUES(?,?,?,?,?,?) "
                            "ON CONFLICT(id) DO UPDATE SET kind=excluded.kind,label=excluded.label,"
                            "data=excluded.data,digest=excluded.digest,marks=excluded.marks RETURNING rowid",
                            (key, entity.kind, entity.name, data, digest, _marks(entity.properties))).fetchone()
            self._recent = key, row[0]
            report_count("entities", only="entity_index")

    def bind(self, evidence_id, item, header=None):
        # 行号来自同一张表的 UPSERT，重复 ID 保留原行号。共享符号仍按稳定 ID 取回。
        size = 384 + len(evidence_id) * 4 + (len(header) if header else 0)
        self.charge(size)
        with database_errors():
            if item.id == self._recent[0]:
                rowid = self._recent[1]
            else:
                row = self.db.execute(f"SELECT rowid FROM {self.name} WHERE id=?", (item.id,)).fetchone()
                if not row:
                    raise ResourceFailure("scratch-invalid")
                rowid = row[0]
            self._bindings.append((evidence_id, rowid, header))
            self._binding_bytes += size
            if not self.batching or len(self._bindings) >= 512 or self._binding_bytes >= self.store.budget.batch:
                self._flush_bindings()

    def _flush_bindings(self):
        self.db.executemany(f"INSERT INTO {self.name}_links VALUES(?,?,?)", self._bindings)
        self._bindings.clear()
        self._binding_bytes = 0

    def index_links(self):
        with database_errors():
            self._flush_bindings()
        self.batching = False
        self.store.flush()
        with database_errors():
            self.db.execute(f"CREATE INDEX {self.name}_eid ON {self.name}_links(eid,entity)")
            self.db.execute(f"CREATE INDEX {self.name}_type ON {self.name}(kind,id)")


class Definitions:
    """保留每次定义的来源。相同实体在不同证据下出现时不能互相覆盖。"""

    def __init__(self, nodes):
        self.nodes = nodes
        self.name = nodes.name + "_definitions"
        with database_errors():
            nodes.db.execute(f"CREATE TABLE {self.name}(eid TEXT PRIMARY KEY,entity TEXT,name TEXT,file TEXT)")
            nodes.db.execute(f"CREATE INDEX {self.name}_names ON {self.name}(name,entity)")
            nodes.db.execute(f"CREATE INDEX {self.name}_files ON {self.name}(entity)")

    def add(self, evidence, item):
        self.nodes.definition_epoch = object()
        self.nodes.charge(256 + len(item.name.encode()))
        with database_errors():
            self.nodes.db.execute(f"INSERT INTO {self.name} VALUES(?,?,?,?)",
                                  (evidence.id, item.id, item.name, evidence.subject_id))

    def __bool__(self):
        return next(self.nodes.query(f"SELECT 1 FROM {self.name} LIMIT 1"), None) is not None

    def _lookup(self, kind, key, load):
        """缓存不可变候选及来源。调用位置、编译配置和可见性仍由每个调用点单独判断。"""
        store = self.nodes.store
        budget = store.budget
        if store.closed or budget.pressure:
            return load()[0]
        slot = (self.nodes.definition_epoch, kind, key)
        cache = budget.cache
        if slot in cache.entries:
            with cache.borrow(slot, None, 0) as value:
                return value
        value, weight = load()
        weight += len(key) * 4 + 512
        if budget.pressure or weight > cache.capacity // 32:
            return value
        with cache.borrow(slot, lambda: value, weight) as cached:
            return cached

    def __contains__(self, name):
        def present():
            sql = f"SELECT 1 FROM {self.name} WHERE name=? LIMIT 1"
            return next(self.nodes.query(sql, (name,)), None) is not None, 0
        return self._lookup("has", name, present)

    def select(self, suffix, args=(), sizes=None):
        sql = (f"SELECT d.eid,n.id,n.data,n.digest FROM {self.name} d "
               f"JOIN {self.nodes.name} n ON n.id=d.entity " + suffix)
        for eid, *row in self.nodes.query(sql, args):
            if sizes is not None:
                sizes[0] += 1024 + 12 * len(row[1]) + 4 * len(eid)
            item = restore(row)
            if item.properties["sourceEvidenceId"] != eid:
                item = replace(item, properties={**item.properties, "sourceEvidenceId": eid})
            yield eid, item

    def get(self, name, default=None):
        def candidates():
            sizes = [0]
            values = tuple(v for _, v in self.select("WHERE d.name=? ORDER BY d.entity,d.rowid", (name,), sizes))
            return values, sizes[0]
        return self._lookup("name", name, candidates) or default

    def items(self):
        return self.select("ORDER BY d.rowid")

    def sources(self):
        """一次读取定义边的三列。多条证据指向同一实体时沿用最后一次登记的文件。"""
        sql = (f"SELECT d.eid,d.entity,n.data,n.digest,(SELECT x.file FROM {self.name} x "
               f"WHERE x.entity=d.entity ORDER BY x.rowid DESC LIMIT 1) "
               f"FROM {self.name} d JOIN {self.nodes.name} n ON n.id=d.entity ORDER BY d.rowid")
        for eid, entity, data, digest, source in self.nodes.query(sql):
            if sha256(data).digest() != digest:
                raise ResourceFailure("scratch-invalid")
            yield eid, entity, source

    def by_evidence(self, key):
        def lookup():
            sizes = [0]
            value = next((v for _, v in self.select("WHERE d.eid=?", (key,), sizes)), None)
            return value, sizes[0]
        return self._lookup("evidence", key, lookup)

    def __getitem__(self, key):
        def source():
            sql = f"SELECT file FROM {self.name} WHERE entity=? ORDER BY rowid DESC LIMIT 1"
            row = next(self.nodes.query(sql, (key,)), None)
            return row, len(row[0]) * 4 if row else 0
        result = self._lookup("file", key, source)
        if not result:
            raise KeyError(key)
        return result[0]


class DefinitionFiles:
    def __init__(self, definitions):
        self.definitions = definitions

    def __getitem__(self, key):
        return self.definitions[key]

    def get(self, key, default=None):
        try:
            return self[key]
        except KeyError:
            return default


class GuardLines:
    """按文件合并闭区间，仅作保守预筛。相同行的边界仍需精确跨度判定。"""

    def __init__(self, branches):
        grouped = defaultdict(list)
        for record in branches:
            span = record.evidence.location
            if span:
                grouped[span.start.path].append((span.start.line, span.end.line))
        self.spans = {}
        for path, local in grouped.items():
            starts, ends = [], []
            for start, end in sorted(local):
                if ends and start <= ends[-1]:
                    ends[-1] = max(ends[-1], end)
                else:
                    starts.append(start)
                    ends.append(end)
            self.spans[path] = starts, ends

    def contains(self, order):
        if not self.spans:
            return False
        _, path, line, _ = json.loads(order)
        starts, ends = self.spans.get(path, ((), ()))
        position = bisect_right(starts, line) - 1
        return position >= 0 and ends[position] >= line


class Bindings:
    def __init__(self, nodes):
        self.nodes = nodes

    def _join(self, key=None):
        name = self.nodes.name
        suffix, args = ("", ()) if key is None else (" WHERE l.eid=?", (key,))
        sql = (f"SELECT l.eid,n.id,n.data,n.digest FROM {name}_links l "
               f"JOIN {name} n ON n.rowid=l.entity{suffix} ORDER BY l.eid,n.id")
        for eid, *row in self.nodes.query(sql, args):
            item = restore(row)
            if "sourceEvidenceId" in item.properties and item.properties["sourceEvidenceId"] != eid:
                item = replace(item, properties={**item.properties, "sourceEvidenceId": eid})
            yield eid, item

    def get(self, key, default=None):
        return tuple(value for _, value in self._join(key)) or default

    def items(self):
        for key, group in groupby(self._join(), lambda pair: pair[0]):
            yield key, tuple(value for _, value in group)

    def calls(self, records, *, projected=False):
        """按证据分组，直接返回绑定列。高置信度调用有路径，其他调用保留部分证据语义。"""
        records.store._check(records.generation)
        query = (f"SELECT l.eid,r.token,r.ref IS NOT NULL,n.kind,n.id,l.header FROM {self.nodes.name}_links l "
                 f"JOIN records_{records.generation} r ON r.key=l.eid "
                 f"JOIN {self.nodes.name} n ON n.rowid=l.entity "
                 "WHERE r.kind IN ('call_expression','macro_expansion') ORDER BY l.eid,n.id")
        for (key, token, high), rows in groupby(self.nodes.query(query), lambda row: row[:3]):
            group = tuple(rows)
            result = key, token, high, tuple(row[3:5] for row in group)
            yield (*result, next((r[5] for r in group if r[5]), None)) if projected else result

    def identities(self, key):
        """关系构造只需实体种类及 ID，不重复反序列化调用点、符号和宏。"""
        name = self.nodes.name
        return tuple(self.nodes.query(f"SELECT n.kind,n.id FROM {name}_links l JOIN {name} n "
                                      "ON n.rowid=l.entity WHERE l.eid=? ORDER BY n.id", (key,)))

    def guard_candidates(self, records, spans):
        """按调用起点排除不可能落在分支内的行。边界命中时仍以完整跨度判定。"""
        records.store._check(records.generation)
        name = self.nodes.name
        sql = (f"SELECT l.eid,CASE WHEN r.kind='call_expression' THEN r.ordering END,n.id,l.header "
               f"FROM {name}_links l JOIN {name} n ON n.rowid=l.entity "
               f"JOIN records_{records.generation} r ON r.key=l.eid "
               "WHERE n.kind IN ('macro_definition','macro_invocation','call_site','include_site','asm_site','attribute_site') "
               "ORDER BY l.eid,n.id")
        for (eid, order), rows in groupby(self.nodes.query(sql), lambda row: row[:2]):
            if order and not spans.contains(order):
                continue
            group = tuple(rows)
            yield eid, tuple(row[2] for row in group), next((r[3] for r in group if r[3]), None)


class Edges(GraphTable):
    order = "kind,src,dst,id"
    edge = True
    _SAMPLE = 4096
    _INTERVAL = 65536

    def __init__(self, store, *, deferred=False):
        super().__init__(store, "relations")
        self.deferred = deferred
        self._appended = 0
        primary = "" if deferred else " PRIMARY KEY"
        with database_errors():
            self.db.execute(f"CREATE TABLE {self.name}(id TEXT{primary}, kind TEXT,src TEXT,dst TEXT,"
                            "status TEXT,data BLOB,digest BLOB,marks INTEGER)")
            if not deferred:
                self._index_sources()

    def _index_sources(self):
        self.db.execute(f"CREATE INDEX {self.name}_src ON {self.name}(src,kind,dst,id)")

    def replay_is_dense(self):
        """首个窗口和后续定期抽样。重放候选达到四分之一时提前恢复在线合并。"""
        if not self.deferred or (self._appended - self._SAMPLE) % self._INTERVAL:
            return False
        # 暂存期间只追加，不改写或删除，rowid 连续。抽样仅决定执行策略。
        sql = (f"SELECT count(*) FROM (SELECT 1 FROM {self.name} WHERE rowid>? "
               "GROUP BY src,kind,dst)")
        groups = next(self.query(sql, (self._appended - self._SAMPLE,)))[0]
        return groups * 4 <= self._SAMPLE * 3

    def finish_batch(self, insert):
        """首次建图顺序写入。每组保留首条，其余按原始次序交给相同的合并逻辑。"""
        if not self.deferred:
            return
        self.store.flush()
        name = self.name
        replay = name + "_replay"
        with database_errors():
            self._index_sources()
            # 覆盖索引即可筛出重复端点，无需为每条边读取正文。不同状态和元数据
            # 可能属于同一组，不能在 GROUP BY 时直接合并或丢弃证据。
            self.db.execute(f"CREATE TABLE {replay}(seq INTEGER PRIMARY KEY,id TEXT,data BLOB,digest BLOB)")
            self.db.execute(f"""
                INSERT INTO {replay}
                SELECT r.rowid,r.id,r.data,r.digest
                FROM (SELECT src,kind,dst,min(rowid) AS first_row
                      FROM {name} GROUP BY src,kind,dst HAVING count(*)>1) AS d
                CROSS JOIN {name} AS r ON r.src=d.src AND r.kind=d.kind AND r.dst=d.dst
                WHERE r.rowid<>d.first_row
            """)
            self.db.execute(f"DELETE FROM {name} WHERE rowid IN (SELECT seq FROM {replay})")
            self.db.execute(f"CREATE UNIQUE INDEX {name}_id ON {name}(id)")
            self.deferred = False
            for row in self.query(f"SELECT id,data,digest FROM {replay} ORDER BY seq"):
                edge = restore(row, True)
                insert(edge.kind, edge.source_id, edge.target_id, edge.evidence_ids,
                       edge.status, dict(edge.metadata))
            self.db.execute(f"DROP TABLE {replay}")
            self.db.commit()

    def bucket(self, kind, src, dst, status):
        if self.deferred:
            return []
        sql = f"SELECT id FROM {self.name} WHERE src=? AND kind=? AND dst=? AND status=?"
        return [key for key, in self.query(sql, (src, kind, dst, status))]

    def __setitem__(self, key, item):
        data, digest = encode(item)
        self.charge(len(data) + 320)
        with database_errors():
            self.db.execute(f"INSERT OR REPLACE INTO {self.name} VALUES(?,?,?,?,?,?,?,?)",
                            (key, item.kind, item.source_id, item.target_id, item.status, data, digest,
                             _marks(item.metadata)))
            if self.deferred:
                self._appended += 1
            report_count("relations", only="relations")

    def __delitem__(self, key):
        self.charge(64)
        self.checked_prefix = None
        with database_errors():
            self.db.execute(f"DELETE FROM {self.name} WHERE id=?", (key,))

    def seal(self):
        with database_errors():
            self.db.execute(f"CREATE INDEX {self.name}_dst ON {self.name}(dst,kind,src,id)")
        super().seal()

    def adjacent(self, column, identifier, kind):
        clause, args = ("", (identifier,)) if kind is None else (" AND kind=?", (identifier, kind))
        sql = f"SELECT id,data,digest FROM {self.name} WHERE {column}=?{clause} ORDER BY {self.order}"
        for row in self.query(sql, args):
            yield self.point(row[0], row)


def lookup(items):
    return items.table if isinstance(items, GraphRows) else {item.id: item for item in items}


def valid_proof_refs(proofs, entities, relations):
    """分批验证端点及路径引用。只查键存在性，追加或覆盖不会删除父代键。"""
    if not isinstance(entities, GraphTable) or not isinstance(relations, GraphTable):
        return all(p.source_id in entities and p.target_id in entities and
                   all(key in relations for key in p.relation_ids) for p in proofs)

    def present(table, keys):
        # SQLite 对多层 UNION ALL 视图上的 IN 可能逐批全表扫描。
        # 优先在基表的唯一索引找旧证明，剩下的键再到各层增量表寻找。
        layers = []
        while isinstance(table, Layer):
            layers.append(table.delta)
            table = table.parent
        missing = keys.copy()
        for source in (table, *layers):
            sql = f"SELECT id FROM {source.name} WHERE id IN (SELECT value FROM json_each(?))"
            missing.difference_update(key for key, in source.query(sql, (json.dumps(tuple(missing)),)))
            if not missing:
                return True
        return False

    nodes, edges = set(), set()
    for proof in proofs:
        nodes.update((proof.source_id, proof.target_id))
        for key in proof.relation_ids:
            edges.add(key)
            if len(edges) >= 512:
                if not present(relations, edges):
                    return False
                edges.clear()
        if len(nodes) >= 512:
            if not present(entities, nodes):
                return False
            nodes.clear()
    return (not nodes or present(entities, nodes)) and (not edges or present(relations, edges))


class Layer(GraphTable, MutableMapping):
    """只写本阶段增量。父代只读，重复 ID 由增量遮盖，迭代顺序交给 SQLite。"""

    def __init__(self, parent):
        super().__init__(parent.store, "layer")
        self.parent = parent
        self.edge = parent.edge
        self.delta = (Edges if self.edge else Nodes)(self.store)
        self.size = len(parent)
        d = self.delta.name
        with database_errors():
            self.db.execute(f"CREATE VIEW {self.name} AS SELECT * FROM {parent.name} "
                            f"WHERE id NOT IN (SELECT id FROM {d}) UNION ALL SELECT * FROM {d}")

    def __len__(self):
        return self.size

    def count(self, kind=None):
        return self.size if kind is None else super().count(kind)

    def __contains__(self, key):
        # 增量图只允许新增或覆盖。只记已存在的键，未命中不能跨写入复用。
        budget = self.store.budget
        if self.sealed or budget.pressure or self.store.closed:
            return super().__contains__(key)
        slot = ("layer-member", self.cache_id, key)
        cache = budget.cache
        if slot in cache.entries:
            with cache.borrow(slot, None, 0) as found:
                return found
        if not super().__contains__(key):
            return False
        size = 512 + 4 * len(key)
        if size <= cache.capacity // 32 and self.store.repeated_read(slot):
            with cache.borrow(slot, lambda: True, size):
                pass
        return True

    def __setitem__(self, key, item):
        new = key not in self
        self.delta[key] = item
        self.size += new

    def __delitem__(self, key):
        raise TypeError("graph snapshots are append-only")

    def seal(self):
        self.delta.seal()
        self.sealed = True


def fork(items, earlier=()):
    if not isinstance(items, GraphRows):
        return {item.id: item for group in (earlier, items) for item in group}
    result = Layer(items.table)
    for item in earlier:
        if item.id not in items.table:
            result[item.id] = item
    return result


def freeze(mapping, order="id"):
    if isinstance(mapping, Layer):
        mapping.seal()
        table = mapping if len(mapping.delta) else mapping.parent
        return GraphRows(table, order=order)
    def key(item):
        if order == "id":
            return item.id
        if order == "kind,label,id":
            return item.kind, item.name, item.id
        return item.kind, item.source_id, item.target_id, item.id
    return tuple(sorted(mapping.values(), key=key))


def extend(items, changes):
    if not isinstance(items, GraphRows):
        return (*items, *sorted(changes.values(), key=lambda item: item.id))
    layer = fork(items)
    layer.update(changes)
    return freeze(layer)


def only(items, kind):
    if isinstance(items, GraphRows):
        return GraphRows(items.table, kind, items.order)
    return (item for item in items if item.kind == kind)


def by_identifier(mapping):
    if isinstance(mapping, GraphTable):
        return GraphRows(mapping, order="id")
    return sorted(mapping.values(), key=lambda item: item.id)


def _filtered(items, condition, args):
    table = items.table
    if items.kind is not None:
        condition += " AND kind=?"
        args = (*args, items.kind)
    sql = (f"SELECT id,data,digest FROM {table.name} WHERE {condition} "
           f"ORDER BY {items.order or table.order}")
    return (table.point(row[0], row, streaming=True) for row in table.query(sql, args))


def marked(items, *fields):
    mask = 0
    for field in fields:
        mask |= _FIELDS[field]
    if isinstance(items, GraphRows):
        return _filtered(items, "marks!=0 AND (marks & ?)!=0", (mask,))
    return (item for item in items if _marks(item.properties if isinstance(item, Entity) else item.metadata) & mask)


def kinds(items, *names):
    if isinstance(items, GraphRows):
        return _filtered(items, "kind IN (" + ",".join("?" for _ in names) + ")", names)
    return (item for item in items if item.kind in names)


def named(items, label):
    """按视图原序选择第一个同名实体，避免为覆盖元数据解码整个项目。"""
    if isinstance(items, GraphRows):
        return next(_filtered(items, "label=?", (label,)), None)
    return next((item for item in items if item.name == label), None)


def with_status(items, *states):
    if isinstance(items, GraphRows):
        return _filtered(items, "status IN (" + ",".join("?" for _ in states) + ")", states)
    return (item for item in items if item.status in states)


class Postings:
    """检测器按证据或端点检索执行边。每张快照使用各自的不可变关系。"""

    def __init__(self, table, kind=None):
        self.table, self.kind = table, kind
        if kind is None:
            self.name = "post_" + table.name
            with database_errors():
                table.store.flush()
                table.db.execute(f"CREATE TABLE IF NOT EXISTS {self.name} AS "
                    f"SELECT j.value AS eid, r.id FROM {table.name} r "
                    "CROSS JOIN json_each(CAST(r.data AS TEXT),'$[4]') j "
                    "WHERE json_extract(CAST(r.data AS TEXT),'$[7].semanticRole') IS NOT 'non_executing_usage'")
                table.db.execute(f"CREATE INDEX IF NOT EXISTS {self.name}_eid ON {self.name}(eid,id)")

    def __getitem__(self, key):
        if self.kind is None:
            for identifier, in self.table.query(f"SELECT id FROM {self.name} WHERE eid=?", (key,)):
                yield identifier
            return
        col = "dst" if self.kind == "guarded_by" else "src"
        query = f"SELECT id,data,digest FROM {self.table.name} WHERE {col}=? AND kind=?"
        for row in self.table.query(query,(key,self.kind)):
            edge = self.table.point(row[0], row)
            if edge.metadata.get("semanticRole") != "non_executing_usage":
                yield edge


def valid_edges(items, entities, evidence):
    """只跳过经过同一主体、证据与边代次校验的重复工作。覆盖、追加和外部输入重新校验。"""
    from ..spool import Records
    if (isinstance(items, GraphRows) and isinstance(entities, GraphTable)
            and isinstance(evidence, Records) and items.table.store is entities.store is evidence.store
            and items.kind is None):
        table = items.table
        evidence.store._check(evidence.generation)
        # 只检查引用存在性。追加集合的 ID 必须参与校验键，不能把增量覆盖的成功沿用给原代次。
        extra = frozenset(item.id for item in evidence.extra)
        if isinstance(entities, Layer) and not entities.delta:
            entities = entities.parent
        key = (entities.name, evidence.generation, extra)
        # 已校验祖先只依赖键存在性。后继层可以加键，不能删除祖先键。
        scopes = set()
        ancestor = entities
        while ancestor.sealed:
            scopes.add(ancestor.name)
            if not isinstance(ancestor, Layer):
                break
            ancestor = ancestor.parent

        def covers(old):
            return (old is not None and old[0] in scopes and old[1] == evidence.generation
                    and old[2] <= extra)

        # 从最新层向上检查。已被覆盖的祖先边不再属于当前视图。
        current = table
        shadowed = []
        while True:
            if current.sealed and covers(getattr(current, "verified", None)):
                break
            check = current.delta if isinstance(current, Layer) else current
            start = 0
            prefix = getattr(check, "checked_prefix", None)
            if prefix and covers(prefix[0]):
                start = prefix[1]
            where = "r.rowid>?" + "".join(
                f" AND r.id NOT IN (SELECT id FROM {name})" for name in shadowed)
            query = (f"SELECT 1 FROM {check.name} r LEFT JOIN {entities.name} s ON s.id=r.src "
                     f"LEFT JOIN {entities.name} d ON d.id=r.dst WHERE {where} "
                     "AND (s.id IS NULL OR d.id IS NULL) LIMIT 1")
            if next(table.query(query, (start,)), None):
                return False
            refs = (f"SELECT j.value FROM {check.name} r CROSS JOIN json_each(CAST(r.data AS TEXT),'$[4]') j "
                    f"LEFT JOIN records_{evidence.generation} e ON e.key=j.value WHERE {where} AND e.key IS NULL")
            if any(identifier not in extra for identifier, in table.query(refs, (start,))):
                return False
            if not isinstance(current, Layer):
                break
            shadowed.append(check.name)
            current = current.parent
        if entities.sealed:
            if table.sealed:
                table.verified = key
            elif isinstance(table, Edges) and not table.deferred:
                # 当前表仅通过 INSERT OR REPLACE 改写，替换分配新行号。删除使边界失效。
                last, = next(table.query(f"SELECT coalesce(max(rowid),0) FROM {table.name}"))
                table.checked_prefix = key, last
        return True
    from ..spool import record_index
    ids = record_index(evidence)
    return all(edge.source_id in entities and edge.target_id in entities
               and all(key in ids for key in edge.evidence_ids) for edge in items)
