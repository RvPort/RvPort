"""按关系流批取分析器已封存的实体和证据索引，遵循增量层的覆盖顺序。"""
import json

from ...graph import catalog
from ...intermediate import database_errors
from ...spool import RecordIndex, _LOCATED
from .memo import ProjectionMemo


def _entities(table, missing):
    while missing:
        physical = table.delta if isinstance(table, catalog.Layer) else table
        sql = f"SELECT id,data,digest FROM {physical.name} WHERE id IN (SELECT value FROM json_each(?))"
        for row in physical.query(sql, (json.dumps(tuple(missing)),)):
            missing.remove(row[0])
            yield catalog.restore(row)
        if table is physical:
            break
        table = table.parent


def _locations(evidence, ids):
    store, gen = evidence.records.store, evidence.records.generation
    store._check(gen)
    overrides = ids.intersection(evidence.extra)
    located = {key for key in overrides if evidence.extra[key].location}
    with database_errors():
        sql = f"SELECT key FROM records_{gen} WHERE key IN (SELECT value FROM json_each(?)) AND (traits & ?)!=0"
        args = json.dumps(tuple(ids - overrides)), _LOCATED
        located.update(key for key, in store.db.execute(sql, args))
    return located


def _resolve(snapshot, ids):
    links = {}
    for node in _entities(snapshot.entities, ids):
        key = node.properties.get("sourceEvidenceId")
        if key is None and (fact_id := node.properties.get("factId")) is not None:
            fact = snapshot.facts.get(fact_id)
            if fact is not None and len(fact.evidence_ids) == 1:
                key = fact.evidence_ids[0]
        if key is not None:
            links[node.id] = key
    located = _locations(snapshot.evidence, set(links.values()))
    return {key: "e:" + eid for key, eid in links.items() if eid in located}


def supported(snapshot):
    table = snapshot.relations
    return (isinstance(table, catalog.GraphTable) and table.sealed
            and isinstance(snapshot.entities, catalog.GraphTable) and snapshot.entities.sealed
            and isinstance(snapshot.evidence, RecordIndex)
            and table.store is snapshot.entities.store is snapshot.evidence.records.store)


def indexed_relations(snapshot, kinds, bindings=None):
    table = snapshot.relations
    if not supported(snapshot):
        for edge in catalog.by_identifier(table):
            yield edge, None
        return
    # 先校验每行，再按字节与条数双限收集端点；不改变宏效果和中间节点的输入顺序。
    memo = ProjectionMemo()  # 本次迭代独占，包含最终层、代次及 extra 的生命周期。
    batch, ids, size = [], set(), 0
    limit = min(512 * 1024, table.store.budget.batch)
    rows = table.query(f"SELECT id,data,digest FROM {table.name}" + (" ORDER BY id" if bindings is None else ""))
    for row in rows:
        if batch and (len(batch) >= 256 or size + len(row[1]) > limit):
            yield from _emit(snapshot, batch, ids, memo, bindings)
            batch, ids, size = [], set(), 0
        edge = catalog.restore(row, edge=True)
        if edge.kind in kinds:
            ids.update((edge.source_id, edge.target_id))
        batch.append(edge)
        size += len(row[1])
    if batch:
        yield from _emit(snapshot, batch, ids, memo, bindings)


def _emit(snapshot, batch, ids, memo, bindings):
    snapshot.evidence.records.store._check(snapshot.evidence.records.generation)
    if isinstance(getattr(snapshot, "facts", None), RecordIndex):
        snapshot.facts.records.store._check(snapshot.facts.records.generation)
    endpoints, missing = {}, set()
    for key in ids:
        value = memo.get(key)
        if value is None:
            missing.add(key)
        elif value:
            endpoints[key] = value
    if missing:
        # _entities 会消耗集合。整批校验成功后再记住无定位结果，实体缺失仍由遍历判定。
        resolved = bindings.resolve(missing) if bindings is not None else _resolve(snapshot, missing.copy())
        endpoints.update(resolved)
        for key in missing:
            value = resolved.get(key, "")
            memo.put(key, value, 384 + 4*(len(key) + len(value)))
    for edge in batch:
        yield edge, endpoints
