"""Shared relation-endpoint index and occurrence-driven source graph queries."""
from __future__ import annotations

from ...graph import catalog as graph_catalog
from collections import defaultdict, deque
from dataclasses import dataclass
from itertools import chain
from uuid import uuid4
from ...intermediate import CURRENT, database_errors
from ...spool import RecordIndex
from .memo import ProjectionMemo
from .endpoints import indexed_relations, supported
from .bindings import Bindings
from . import demand


_KINDS = {"selects": "selects", "selects_source": "selects", "adds_argument": "selects",
          "uses_source": "selects", "includes": "includes", "defines": "defines",
          "has_branch": "contains", "contains": "contains", "invokes_macro": "invokes_macro",
          "expands_to": "expands_to", "calls": "calls", "depends_on": "contains",
          "requires": "contains", "excludes": "selects", "produces": "contains",
          "alternative_to": "alternative_to", "guarded_by": "selects",
          "function_attribute_owner": "defines", "function_body_contains": "contains"}
_EXPAND = {"invokes_macro", "expands_to", "calls", "alternative_to"}


@dataclass(frozen=True)
class Arc:
    source: str
    target: str
    kind: str
    relation_ids: tuple[str, ...]


@dataclass(frozen=True)
class Query:
    evidence_ids: tuple[str, ...]
    arcs: tuple[Arc, ...]
    reasons: tuple[str, ...]
    visited: int
    paths: int


def _located_kind(evidence, key):
    if isinstance(evidence, RecordIndex):
        return evidence.located_kind(key)
    item = evidence.get(key)
    return item.kind if item is not None and item.location else None


def _endpoint(snapshot, identifier):
    # 逐边建索引时大量端点只访问一次。热点端点仍与普通点查共享缓存。
    entities = snapshot.entities
    if isinstance(entities, graph_catalog.GraphTable):
        try:
            entity = entities.point(identifier, streaming=True)
        except KeyError:
            entity = None
    else:
        entity = entities.get(identifier)
    if entity is not None:
        evidence_id = entity.properties.get("sourceEvidenceId")
        fact_id = entity.properties.get("factId")
        if evidence_id is None and fact_id is not None:
            fact = getattr(snapshot, "facts", {}).get(fact_id)
            if fact is not None and len(fact.evidence_ids) == 1:
                evidence_id = fact.evidence_ids[0]
        if evidence_id is not None and _located_kind(snapshot.evidence, evidence_id) is not None:
            return "e:" + evidence_id
    return "n:" + identifier


def _mids(edge, locate, exclude=()):
    if edge.kind in {"expands_to", "calls", "includes"}:
        middle = "include" if edge.kind == "includes" else "macro_replacement_token"
        for key in edge.evidence_ids:
            if "e:" + key not in exclude and locate(key) == middle:
                yield "e:" + key


def _segments(edge, endpoints, locate):
    source = endpoints.get(edge.source_id, "n:" + edge.source_id)
    target = endpoints.get(edge.target_id, "n:" + edge.target_id)
    if edge.kind == "guarded_by":
        source, target = target, source
    sequence = [source, *sorted(set(_mids(edge, locate, (source, target)))), target]
    for left,right in zip(sequence,sequence[1:]):
        if left != right:
            yield left,right


class _StoredArcs:
    """同一条边只写一次，按起终点、宏调用和分支范围查询。"""

    def __init__(self, store, *, physical=False, lazy=None):
        self.lazy = lazy
        self.store = store
        self.order = "relation,rowid" if physical else "rowid"
        self.batch, self.size = [], 0
        self.limit = min(512*1024, store.budget.batch)
        self.memo = ProjectionMemo()
        if lazy is not None:
            return
        self.table = "arcs_" + uuid4().hex
        with database_errors():
            store.db.execute(f"CREATE TABLE {self.table}(src, dst, kind, relation, branch, invocation)")

    def add(self, arc, branch, invocation):
        with database_errors():
            fields = (arc.source, arc.target, arc.kind, arc.relation_ids[0], branch, invocation)
            size = 256 + sum(len(value.encode()) for value in fields if value)
            if self.batch and (self.size + size > self.limit or len(self.batch) >= 256):
                self._write()
            self.batch.append(fields)
            self.size += size
            if size > self.limit:
                self._write()

    def _write(self):
        self.store._account(self.size)
        self.store.db.executemany(f"INSERT INTO {self.table} VALUES(?,?,?,?,?,?)", self.batch)
        self.batch.clear()
        self.size = 0

    def seal(self):
        if self.lazy is not None:
            return self.lazy.seal()
        with database_errors():
            if self.batch:
                self._write()
            self.store.flush()
            self.store.db.execute(f"CREATE INDEX {self.table}_src ON {self.table}(src)")
            self.store.db.execute(f"CREATE INDEX {self.table}_dst ON {self.table}(dst)")

    def adjacent(self, node, incoming, anchor, invocation):
        field = "dst" if incoming else "src"
        key = node, incoming
        rows = self.memo.get(key)
        if rows is None:
            rows = self._load(key, field, node)
        if rows is None:
            rows = ((Arc(s,t,k,(rid,)),branch,owner)
                    for s,t,k,rid,branch,owner in self._rows(field,node))
        for arc, branch, owner in rows:
            if branch is None:
                if invocation is None or owner is None or owner == invocation:
                    yield arc
            elif branch == anchor or branch == invocation:
                yield arc

    def _rows(self, field, node):
        if self.lazy is not None:
            yield from self.lazy.rows(field,node)
            return
        with database_errors():
            yield from self.store.db.execute(
                f"SELECT src,dst,kind,relation,branch,invocation FROM {self.table} "
                f"WHERE {field}=? ORDER BY {self.order}", (node,))

    def _load(self, key, field, node):
        budget = self.memo.budget
        if budget is None or budget.pressure:
            return None
        limit = min(1024 * 1024, budget.cache.capacity // 32)
        size, rows = 512 + 4 * len(node), []
        with database_errors():
            for row in self._rows(field,node):
                size += 1024 + sum(len(value) * 4 for value in row if value)
                if size > limit or len(rows) >= 512:
                    return None
                src, dst, kind, rid, branch, owner = row
                rows.append((Arc(src, dst, kind, (rid,)), branch, owner))
        result = tuple(rows)
        self.memo.put(key, result, size)
        return result


class SourceChainIndex:
    def __init__(self, snapshot):
        self.snapshot = snapshot
        self.incoming = defaultdict(list)
        self.outgoing = defaultdict(list)
        self.scoped_incoming = defaultdict(list)
        self.scoped_outgoing = defaultdict(list)
        self.branch_incoming = defaultdict(list)
        self.branch_outgoing = defaultdict(list)
        self.macro_files = defaultdict(set)
        store = CURRENT.get()
        bindings = Bindings(snapshot) if store is not None and supported(snapshot) else None
        self.bindings = bindings
        lazy = None
        if bindings and demand.STRATEGY.get() == "demand" and demand.available(snapshot.relations):
            lazy = demand.Demand(snapshot, bindings, _KINDS, _segments)
        self.stored = _StoredArcs(store, physical=bindings is not None, lazy=lazy) if store is not None else None
        locate = bindings.kind if bindings else lambda key: _located_kind(snapshot.evidence, key)
        relations = demand.prescan(snapshot.relations) if lazy else indexed_relations(snapshot, _KINDS, bindings)
        for relation, endpoints in relations:
            effect = relation.metadata.get('macroEffect')
            if effect:
                files = self.macro_files[effect['invocationId'], relation.metadata.get('configuration')]
                files.add(effect.get('translationUnit'))
                for eid in relation.evidence_ids:
                    evidence = snapshot.evidence.get(eid)
                    if evidence is not None and evidence.location:
                        files.add(getattr(getattr(evidence.location, 'start', None), 'path', None))
            if relation.kind not in _KINDS:
                continue
            if lazy:
                lazy.remember(relation, _mids(relation, locate))
                continue
            if endpoints is None:
                endpoints = {key:_endpoint(snapshot,key) for key in (relation.source_id,relation.target_id)}
            for left,right in _segments(relation,endpoints,locate):
                arc = Arc(left, right, _KINDS[relation.kind], (relation.id,))
                branch = relation.metadata.get('branchSelection')
                if self.stored is not None:
                    self.stored.add(arc, branch["evidenceId"] if branch else None,
                                    effect["invocationId"] if effect else None)
                    continue
                if branch:
                    self.branch_incoming[branch['evidenceId'], right].append(arc)
                    self.branch_outgoing[branch['evidenceId'], left].append(arc)
                    continue
                self.incoming[right].append(arc)
                self.outgoing[left].append(arc)
                invocation = effect['invocationId'] if effect else None
                self.scoped_incoming[invocation, right].append(arc)
                self.scoped_outgoing[invocation, left].append(arc)
        if self.stored is not None:
            self.stored.seal()

    def query(self, anchor, *, configuration=None, max_depth=16, max_visited=256, max_paths=32):
        if min(max_depth, max_visited, max_paths) < 1:
            raise ValueError("source-chain budgets must be positive")
        if self.bindings is not None:
            self.bindings.check(self.snapshot)
        item = self.snapshot.evidence.get(anchor)
        if item is None or not item.location:
            raise ValueError("source-chain anchor must have a source location")
        start = "e:" + anchor
        queue = deque([(start, 0)])
        scheduled = {start}
        visited = set()
        arcs = set()
        reasons = set()
        invocation = item.metadata.get('callEvidenceId')
        macro_files = self.macro_files.get((invocation, configuration), set()) - {None}

        def adjacent(node, incoming):
            if self.stored is not None:
                return self.stored.adjacent(node, incoming, anchor, invocation or None)
            branches = self.branch_incoming if incoming else self.branch_outgoing
            own = chain.from_iterable(branches.get((eid, node), ()) for eid in {anchor, invocation} if eid)
            if not invocation:
                return chain((self.incoming if incoming else self.outgoing).get(node, ()), own)
            scoped = self.scoped_incoming if incoming else self.scoped_outgoing
            return chain(scoped.get((None, node), ()), scoped.get((invocation, node), ()), own)

        def applicable(arc):
            if invocation:
                for rid in arc.relation_ids:
                    relation = self.snapshot.relations[rid]
                    effect = relation.metadata.get('macroEffect')
                    if not effect and relation.kind in {'calls', 'invokes_macro', 'expands_to'}:
                        return False
                    if macro_files and relation.kind == 'includes' and any(
                        self.snapshot.evidence[eid].location.start.path not in macro_files
                        for eid in relation.evidence_ids if eid in self.snapshot.evidence
                        and self.snapshot.evidence[eid].kind == 'include' and self.snapshot.evidence[eid].location
                    ):
                        return False
            if not configuration or configuration == "default":
                return True
            configs = {self.snapshot.relations[rid].metadata.get("configuration") for rid in arc.relation_ids}
            configs.discard(None)
            configs.discard("default")
            return not configs or configs == {configuration}

        while queue:
            node, depth = queue.popleft()
            visited.add(node)
            if node.startswith("n:") and node[2:] not in self.snapshot.entities:
                reasons.add("missing_reference")
            origins = None
            if node.startswith("e:") and self.snapshot.evidence[node[2:]].metadata.get("sourceChain", {}).get("role") == "recipe":
                origins = {eid for successor in adjacent(node, False) if successor.target in visited
                           for rid in successor.relation_ids for eid in self.snapshot.relations[rid].evidence_ids}
            previous = ((arc, arc.source) for arc in adjacent(node, True) if applicable(arc)
                        and (origins is None or not arc.source.startswith("e:") or arc.source[2:] in origins))
            following = ()
            if node.startswith("e:"):
                following = ((arc, arc.target) for arc in adjacent(node, False) if
                    arc.target.startswith("e:") and (arc.kind in _EXPAND or
                        (arc.kind == "defines" and any(self.snapshot.relations[rid].kind == "function_attribute_owner"
                                                       for rid in arc.relation_ids)))
                    and applicable(arc))
            # 只保留按 BFS 顺序必能出队的目标。已排队的共享后继仍保留每条路径的边。
            for arc, other in chain(previous, following):
                if depth >= max_depth:
                    if other not in visited:
                        reasons.add("reference_budget_exceeded")
                    continue
                if other not in scheduled:
                    if len(scheduled) >= max_visited:
                        reasons.add("reference_budget_exceeded")
                        continue
                    scheduled.add(other)
                    queue.append((other, depth + 1))
                arcs.add(arc)
        arcs = {arc for arc in arcs if arc.source in visited and arc.target in visited}
        degree = {node: 0 for node in visited}
        followers = defaultdict(set)
        for arc in arcs:
            if arc.target not in followers[arc.source]:
                degree[arc.target] += 1
                followers[arc.source].add(arc.target)
        ready = [node for node, count in degree.items() if count == 0]
        processed = 0
        while ready:
            node = ready.pop()
            processed += 1
            for target in followers[node]:
                degree[target] -= 1
                if degree[target] == 0:
                    ready.append(target)
        if processed != len(visited):
            reasons.add("cycle_detected")
        incoming = defaultdict(list)
        for arc in sorted(arcs, key=lambda a: (a.source, a.target, a.relation_ids)):
            incoming[arc.target].append(arc)
        projected = set()
        paths = 0
        for target in sorted(n for n in visited if n.startswith("e:")):
            pending = [(target, (), (target,))]
            while pending:
                node, tail, seen = pending.pop()
                for arc in incoming.get(node, ()):
                    if arc.source in seen:
                        reasons.add("cycle_detected")
                        continue
                    sequence = (*arc.relation_ids, *tail)
                    if arc.source.startswith("e:"):
                        if paths >= max_paths:
                            reasons.add("reference_budget_exceeded")
                            break
                        projected.add(Arc(arc.source[2:], target[2:], arc.kind, tuple(dict.fromkeys(sequence))))
                        paths += 1
                    elif len(seen) >= max_depth:
                        reasons.add("reference_budget_exceeded")
                    else:
                        pending.append((arc.source, sequence, (*seen, arc.source)))
                if paths >= max_paths:
                    break
        return Query(tuple(sorted(n[2:] for n in visited if n.startswith("e:"))),
                     tuple(sorted(projected, key=lambda a: (a.source, a.target, a.kind, a.relation_ids))),
                     tuple(sorted(reasons)), len(visited), paths)


def primary_path(anchor, arcs, *, max_depth=16, max_paths=32):
    """One real directed path through the anchor; bounded deterministic search."""
    incoming, outgoing = defaultdict(set), defaultdict(set)
    for arc in arcs:
        if arc.kind == "alternative_to":
            continue
        incoming[arc.target].add(arc.source)
        outgoing[arc.source].add(arc.target)

    def walk(adjacency, initial):
        pending, completed = [initial], []
        while pending and len(completed) < max_paths:
            path = pending.pop()
            choices = sorted(adjacency[path[-1]] - set(path), reverse=True)
            if not choices or len(path) >= max_depth:
                completed.append(path)
            else:
                pending.extend((*path, node) for node in choices[:max_paths])
        return min(completed or [initial], key=lambda p: (-len(p), p))

    upstream = tuple(reversed(walk(incoming, (anchor,))))
    # Keep the anchor even under a small limit; downstream cannot revisit it.
    return walk(outgoing, upstream)
