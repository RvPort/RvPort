"""图已封存时直接为关系序号建双向索引，避免再复制一份 NetworkX 多重图。"""
from hashlib import sha256
from itertools import islice
from sys import getsizeof

from .store import NetworkXGraphStore
from .catalog import GraphRows
from ..intermediate import database_errors
from ..working_set import ResourceFailure


class DiskGraph:
    """只读证明查询。关系序号仅在本轮分析有效，输出仍使用原始稳定 ID。"""

    search_paths = NetworkXGraphStore.search_paths

    def __init__(self, store, entities, relations):
        self._entities = entities
        self.relations = relations
        self.store = store
        self.db = store.db
        self.edge_table = relations.table.name if isinstance(relations, GraphRows) else "edges"
        if isinstance(relations, GraphRows):
            return
        with database_errors():
            self.db.executescript("""
                DROP TABLE IF EXISTS edges;
                CREATE TABLE edges(slot INTEGER PRIMARY KEY, src TEXT, dst TEXT, kind TEXT);
                CREATE INDEX by_src ON edges(src,slot);
                CREATE INDEX by_dst ON edges(dst,slot);
            """)
            # 上游按 kind/source/target/id 封存。按 slot 查询与内存适配器一致。
            for index, relation in enumerate(relations):
                store._account(256 + len(relation.kind))
                self.db.execute("INSERT INTO edges VALUES(?,?,?,?)",
                                (index, relation.source_id, relation.target_id, relation.kind))
            store.flush()

    def _query(self, column, identifier, kind):
        if isinstance(self.relations, GraphRows):
            yield from self.relations.table.adjacent(column, identifier, kind)
            return
        with database_errors():
            query = "SELECT slot FROM edges WHERE " + column + "=? ORDER BY slot"
            for slot, in self.db.execute(query, (identifier,)):
                item = self.relations[slot]
                if kind is None or item.kind == kind:
                    yield item

    def outgoing(self, identifier, kind=None):
        return tuple(self._query("src", identifier, kind))

    def iter_outgoing(self, identifier):
        return self._query("src", identifier, None)

    def _steps(self, source):
        """跨起点复用只读图的有序出边，路径状态与访问预算仍由各次遍历维护。"""
        table = self.relations.table
        budget = self.store.budget
        if budget.pressure or self.store.closed or not (table.sealed or table.read_epoch is not None):
            yield from self._read_steps(source)
            return
        cache = budget.cache
        slot = ("adjacency", table.cache_id, table.read_epoch, source)
        if slot in cache.entries:
            with cache.borrow(slot, None, 0) as edges:
                yield from edges
            return

        # 只在游标正常耗尽后发布，包括空邻接表。深度触顶时调用方可能只取第一条。
        limit = min(256 << 10, cache.capacity // 32)
        weight = 128 + getsizeof(source)
        edges = []
        stream = self._read_steps(source)
        for step in stream:
            yield step
            # 两个稳定 ID、元组和列表槽。超大邻接表直接继续流式读取。
            weight += 96 + getsizeof(step[0]) + getsizeof(step[1])
            if weight > limit:
                edges.clear()
                yield from stream
                return
            edges.append(step)
        if weight <= limit and not budget.pressure:
            with cache.borrow(slot, lambda: tuple(edges), weight):
                pass

    def _read_steps(self, source):
        # 保留正文摘要校验，实际入选路径再解码完整关系。
        with database_errors():
            for dst, key, data, digest in self.db.execute(
                    f"SELECT dst,id,data,digest FROM {self.edge_table} WHERE src=? ORDER BY kind,dst,id",
                    (source,)):
                if sha256(data).digest() != digest:
                    raise ResourceFailure("scratch-invalid")
                yield dst, key

    def search_many(self, source, targets, *, max_depth, max_visited, max_paths):
        """只有无出边的目标才可合并搜索。按批释放，保持原查询次序及每个目标的预算。"""
        if min(max_depth, max_visited, max_paths) < 1:
            raise ValueError("path budgets must be positive")
        pending = iter(targets)
        while batch := tuple(islice(pending, 2048)):
            shared = {}
            if isinstance(self.relations, GraphRows) and len(batch) > 1 and source in self._entities:
                with database_errors():
                    leaves = [key for key in batch if key in self._entities and not self.db.execute(
                        f"SELECT 1 FROM {self.edge_table} WHERE src=? LIMIT 1", (key,)).fetchone()]
                if len(leaves) > 1:
                    shared = NetworkXGraphStore._walk(
                        source, leaves, self._steps, max_depth, max_visited, max_paths)
            for key in batch:
                if key in shared:
                    yield key, shared[key]
                else:
                    yield key, self.search_paths(source, key, max_depth=max_depth,
                                                 max_visited=max_visited, max_paths=max_paths)

    def incoming(self, identifier, kind=None):
        return tuple(self._query("dst", identifier, kind))

    def entity(self, identifier):
        return self._entities.get(identifier)

    def plan_queries(self, source_ids, target_ids, *, max_depth, required_evidence_ids=None):
        if max_depth < 1:
            raise ValueError("path depth must be positive")
        with database_errors():
            self.db.executescript("""
                DROP TABLE IF EXISTS requested;
                DROP TABLE IF EXISTS targets;
                DROP TABLE IF EXISTS starts;
                CREATE TABLE starts(id TEXT PRIMARY KEY) WITHOUT ROWID;
                CREATE TABLE requested(id TEXT PRIMARY KEY) WITHOUT ROWID;
                CREATE TABLE targets(id TEXT PRIMARY KEY) WITHOUT ROWID;
            """)
            self._insert("targets", target_ids)
            self._insert("starts", source_ids)
            if required_evidence_ids is not None:
                if isinstance(self.relations, GraphRows):
                    self.db.execute("DROP TABLE IF EXISTS demand")
                    self.db.execute("CREATE TABLE demand(id TEXT PRIMARY KEY) WITHOUT ROWID")
                    self._insert("demand", required_evidence_ids)
                    self.db.execute(f"INSERT OR IGNORE INTO requested SELECT r.dst FROM {self.edge_table} r "
                                    "CROSS JOIN json_each(CAST(r.data AS TEXT),'$[4]') j "
                                    "WHERE j.value IN (SELECT id FROM demand)")
                else:
                    self._insert("requested", (r.target_id for r in self.relations
                                 if any(e in required_evidence_ids for e in r.evidence_ids)))
                # 需求可能落在路径中间，从命中边的终点向外走剩余的最大深度。
                self.db.execute(f"""
                    WITH RECURSIVE reach(id,level) AS (
                        SELECT id,1 FROM requested
                        UNION
                        SELECT dst,level+1 FROM reach JOIN {self.edge_table} AS e ON e.src=reach.id WHERE level < ?
                    ) DELETE FROM targets WHERE id NOT IN (SELECT id FROM reach)
                """, (max_depth,))
                self.db.commit()
        self.depth = max_depth
        return self

    def sources(self):
        with database_errors():
            if self.db.execute("SELECT 1 FROM targets LIMIT 1").fetchone():
                for key, in self.db.execute("SELECT id FROM starts ORDER BY id"):
                    yield key

    def _insert(self, table, identifiers):
        for item in identifiers:
            self.store._account(128)
            self.db.execute("INSERT OR IGNORE INTO " + table + " VALUES(?)", (item,))
        self.store.flush()

    def proof_batches(self, sources, **limits):
        """只有证明消费端可省略未命中的空路径。公开 get 和 search_many 仍返回完整结果。"""
        weight = self._leaf_pool_weight()
        if weight:
            with self.store.budget.reserve(weight):
                with database_errors():
                    targets = frozenset(key for key, in self.db.execute("SELECT id FROM targets"))
                for source in sources:
                    yield source, self._discover(source, targets, limits)
                return
        for source in sources:
            yield source, self.search_many(source, self.get(source), **limits)

    def _leaf_pool_weight(self):
        """检查本次查询计划的终点。只对只读图内可完整容纳的叶子集合启用按需发现。"""
        budget = self.store.budget
        table = self.relations.table if isinstance(self.relations, GraphRows) else None
        if table is None or not (table.sealed or table.read_epoch is not None) or budget.pressure:
            return 0
        with database_errors():
            count, size = self.db.execute(
                "SELECT count(*),coalesce(sum(length(id)),0) FROM targets").fetchone()
            weight = 512 + count * 256 + 4 * size
            if count < 2 or weight > min(16 << 20, budget.available // 32):
                return 0
            if not budget.observe(weight) or budget.pressure:
                return 0
            # 非叶目标可在其他证明的中途出现，不能共用停止条件。
            for key, in self.db.execute("SELECT id FROM targets"):
                if key not in self._entities or self.db.execute(
                        f"SELECT 1 FROM {self.edge_table} WHERE src=? LIMIT 1", (key,)).fetchone():
                    return 0
            return weight

    def _discover(self, source, targets, limits):
        # 空起点及单目标仍按原方式处理。找到两个不同目标便可停止 SQL 递归，
        # 其余目标在同一轮有界 FIFO 遍历中按需发现。未见到的目标没有可发布路径。
        first = tuple(self.get(source, probe=True))
        if len(first) < 2 or source not in self._entities:
            yield from self.search_many(source, first, **limits)
            return
        results = NetworkXGraphStore._walk(source, targets, self._steps, **limits, discover_limit=2048)
        if results is None:
            yield from self.search_many(source, self.get(source), **limits)
        else:
            for key in sorted(results):
                yield key, results[key]

    def get(self, source, default=(), *, probe=False):
        # 只计算正被 ProofPathResolver 消费的起点，不保留笛卡尔积。
        with database_errors():
            order = "LIMIT 2" if probe else "ORDER BY id"
            cursor = self.db.execute(f"""
                WITH RECURSIVE reach(id,level) AS (
                    SELECT ?,0
                    UNION
                    SELECT dst,level+1 FROM reach JOIN {self.edge_table} AS e ON e.src=reach.id WHERE level < ?
                ) SELECT DISTINCT id FROM reach WHERE id IN (SELECT id FROM targets) {order}
            """, (source,self.depth))
            for target, in cursor:
                yield target
