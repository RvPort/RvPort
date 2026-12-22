"""报告邻接的按需候选查回。只在同一快照中使用，决不借用证明路径结论。"""
from contextvars import ContextVar

from ...graph import catalog
from ...intermediate import database_errors
from ...working_set import ResourceFailure

# 仅供独立验收注入。未知分布使用全量；不增加 CLI 或制品协议字段。
STRATEGY = ContextVar("projection_strategy", default="full")


def layers(table):
    while isinstance(table, catalog.Layer):
        yield table.delta
        table = table.parent
    yield table


def available(table):
    with database_errors():
        for layer in layers(table):
            names = {row[1] for row in layer.db.execute(f"PRAGMA index_list({layer.name})")}
            if not {layer.name+"_src", layer.name+"_dst"} <= names:
                return False
    return True


class Demand:
    def __init__(self, snapshot, bindings, kinds, segments):
        self.edges = snapshot.relations
        self.mapping = bindings
        self.kinds = kinds
        self.segments = segments
        self.db = bindings.db
        self.mid = bindings.name + "_mid"
        with database_errors():
            self.db.execute(f"CREATE TABLE {self.mid}(anchor TEXT, relation TEXT)")

    def remember(self, edge, mids):
        with database_errors():
            for node in mids:
                self.mapping.store._account(256)
                self.db.execute(f"INSERT INTO {self.mid} VALUES(?,?)", (node,edge.id))

    def seal(self):
        name = self.mapping.name
        with database_errors():
            self.mapping.store.flush()
            self.db.execute(f"CREATE INDEX {name}_reverse ON {name}(evidence,node)")
            self.db.execute(f"CREATE INDEX {self.mid}_id ON {self.mid}(anchor,relation)")
        self.sql = {field:self._lookup(field) for field in ("src","dst")}

    def _lookup(self, field):
        # 从每层双向覆盖索引取 ID。被覆盖的旧端点可能多选，必须以最新正文重验。
        reverse = "dst" if field == "src" else "src"
        parts = [f"SELECT relation AS id FROM {self.mid} WHERE anchor=:anchor"]
        for layer in layers(self.edges):
            for direction,op in ((field,"!="),(reverse,"=")):
                parts.append(f"SELECT id FROM {layer.name} INDEXED BY {layer.name}_{direction} "
                             f"WHERE {direction} IN (SELECT node FROM origins) AND kind {op} 'guarded_by'")
        return (f"WITH origins AS (SELECT node FROM {self.mapping.name} WHERE evidence=:eid "
                "UNION ALL SELECT :node WHERE :node IS NOT NULL) " +
                " UNION ".join(parts) + " ORDER BY id")

    def rows(self, field, node):
        self.mapping.store._check(self.mapping.gen)
        args = dict(anchor=node, eid=node[2:] if node.startswith("e:") else None,
                    node=node[2:] if node.startswith("n:") else None)
        with database_errors():
            for rid, in self.db.execute(self.sql[field], args):
                edge = self.edges[rid]
                if edge.kind not in self.kinds:
                    continue
                ends = self.mapping.resolve((edge.source_id,edge.target_id))
                for src,dst in self.segments(edge,ends,self.mapping.kind):
                    if (src if field=="src" else dst) == node:
                        branch = edge.metadata.get("branchSelection")
                        effect = edge.metadata.get("macroEffect")
                        yield (src,dst,self.kinds[edge.kind],rid,branch["evidenceId"] if branch else None,
                               effect["invocationId"] if effect else None)


def prescan(table):
    # 未选中的关系也要校验，尤其是查询依赖的冗余端点列。
    for key,data,digest,kind,src,dst in table.query(f"SELECT id,data,digest,kind,src,dst FROM {table.name}"):
        edge = catalog.restore((key,data,digest),edge=True)
        if (edge.kind,edge.source_id,edge.target_id) != (kind,src,dst):
            raise ResourceFailure("scratch-invalid")
        yield edge,None
