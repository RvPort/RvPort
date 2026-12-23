from __future__ import annotations

from collections import deque
from typing import Protocol

import networkx as nx

from ..core import Entity, PathSearchResult, Relation


class GraphStore(Protocol):
    def add_entity(self, entity: Entity) -> None: ...

    def add_relation(self, relation: Relation) -> None: ...

    def entity(self, entity_id: str) -> Entity | None: ...

    def outgoing(self, entity_id: str, kind: str | None = None) -> tuple[Relation, ...]: ...

    def incoming(self, entity_id: str, kind: str | None = None) -> tuple[Relation, ...]: ...

    def search_paths(
        self,
        source_id: str,
        target_id: str,
        *,
        max_depth: int,
        max_visited: int,
        max_paths: int,
    ) -> PathSearchResult: ...


class NetworkXGraphStore:
    """NetworkX adapter whose public boundary contains only scanner-owned objects."""

    __slots__ = ("_graph", "_entities", "_relations", "_outgoing_cache")

    def __init__(self) -> None:
        self._graph = nx.MultiDiGraph()
        self._entities: dict[str, Entity] = {}
        self._relations: dict[str, Relation] = {}
        self._outgoing_cache: dict[str, tuple[Relation, ...]] = {}

    def add_entity(self, entity: Entity) -> None:
        existing = self._entities.get(entity.id)
        if existing is not None and existing != entity:
            raise ValueError(f"entity identity collision: {entity.id}")
        self._entities[entity.id] = entity
        self._graph.add_node(entity.id)

    def add_relation(self, relation: Relation) -> None:
        if relation.source_id not in self._entities or relation.target_id not in self._entities:
            raise ValueError("both relation endpoints must be registered entities")
        existing = self._relations.get(relation.id)
        if existing is not None:
            if existing != relation:
                raise ValueError(f"relation identity collision: {relation.id}")
            return
        self._relations[relation.id] = relation
        self._graph.add_edge(relation.source_id, relation.target_id, key=relation.id)
        self._outgoing_cache.pop(relation.source_id, None)

    def entity(self, entity_id: str) -> Entity | None:
        return self._entities.get(entity_id)

    def outgoing(self, entity_id: str, kind: str | None = None) -> tuple[Relation, ...]:
        if entity_id not in self._entities:
            return ()
        if entity_id not in self._outgoing_cache:
            self._outgoing_cache[entity_id] = tuple(sorted(
                (self._relations[key] for _, _, key in self._graph.out_edges(entity_id, keys=True)),
                key=_relation_key,
            ))
        relations = self._outgoing_cache[entity_id]
        return relations if kind is None else tuple(item for item in relations if item.kind == kind)

    def plan_queries(self, source_ids, target_ids, *, max_depth, required_evidence_ids=None):
        from .queries import plan_queries
        return plan_queries(source_ids, target_ids, tuple(self._relations.values()), max_depth, required_evidence_ids)

    def incoming(self, entity_id: str, kind: str | None = None) -> tuple[Relation, ...]:
        if entity_id not in self._entities:
            return ()
        relations = (
            self._relations[key]
            for _, _, key in self._graph.in_edges(entity_id, keys=True)
            if kind is None or self._relations[key].kind == kind
        )
        return tuple(sorted(relations, key=_relation_key))

    def search_paths(
        self,
        source_id: str,
        target_id: str,
        *,
        max_depth: int,
        max_visited: int,
        max_paths: int,
    ) -> PathSearchResult:
        if min(max_depth, max_visited, max_paths) < 1:
            raise ValueError("path budgets must be positive")
        if source_id not in self._entities or target_id not in self._entities:
            return PathSearchResult(status="unknown", reason="missing-endpoint")

        def steps(current):
            for relation in getattr(self, "iter_outgoing", self.outgoing)(current):
                yield relation.target_id, relation.id

        return NetworkXGraphStore._walk(source_id, (target_id,), steps,
                                        max_depth, max_visited, max_paths)[target_id]

    @staticmethod
    def _walk(source_id, targets, steps, max_depth, max_visited, max_paths, *, discover_limit=0):
        """单目标或全部无出边的终点可共用 FIFO。每个终点独立冻结停止时的状态。"""
        # 短路径只复制节点引用。较深的搜索仍用集合，避免长链逐边线性查找。
        short = max_depth <= 8
        queue = deque([(source_id, 0, None, (source_id,) if short else frozenset((source_id,)))])
        # 只登记产生子节点的路径前缀。同一节点经不同边到达，仍有独立的父索引。
        parents = [0]
        incoming = [None]
        remaining = max_visited - 1
        paths = {} if discover_limit else {key: [] for key in targets}
        endpoints = targets if discover_limit else paths
        results = {}
        visited = 0
        reasons: set[str] = set()
        truncated = False
        omitted = False
        while queue:
            if visited >= max_visited:
                truncated = True
                reasons.add("max-visited")
                break
            current, parent, edge, seen = queue.popleft()
            visited += 1
            if current in endpoints:
                if current in results:
                    continue
                # 按需模式只在首次实际到达叶子时登记。超批次则放弃试算，按原计划重放。
                if current not in paths:
                    if len(paths) >= discover_limit:
                        return None
                    paths[current] = []
                # 仅在收录时恢复路径，索引 0 是根。
                relation_ids = [] if edge is None else [edge]
                while parent:
                    relation_ids.append(incoming[parent])
                    parent = parents[parent]
                paths[current].append(tuple(reversed(relation_ids)))
                if len(paths[current]) >= max_paths:
                    more = bool(queue) or omitted
                    results[current] = NetworkXGraphStore._result(
                        paths[current], reasons | {"max-paths"} if more else reasons,
                        visited, truncated or more)
                    if len(results) == len(endpoints):
                        return results
                continue
            if seen is None:
                if "max-depth" not in reasons and next(iter(steps(current)), None) is not None:
                    truncated = True
                    reasons.add("max-depth")
                continue
            # 入队额度不会恢复。只有省略非环边和检测到环两个事实均已确定，
            # 才能跳过其余出边。队尾仍按原顺序处理终点和深度限制。
            if omitted and "cycle" in reasons:
                continue
            # 每次扩展加入一个未访问过的节点，节点数等于当前深度加一。
            last = len(seen) == max_depth
            prefix = None
            for target, relation_id in steps(current):
                if target in seen:
                    reasons.add("cycle")
                    if omitted:
                        break
                    continue
                if not remaining:
                    omitted = True
                    if "cycle" in reasons:
                        break
                    continue
                remaining -= 1
                next_seen = None
                if not last:
                    next_seen = seen + (target,) if short else seen | {target}
                if prefix is None:
                    prefix = 0
                    if edge is not None:
                        prefix = len(parents)
                        parents.append(parent)
                        incoming.append(edge)
                queue.append((target, prefix, relation_id, next_seen))

        if omitted and not truncated:
            truncated = True
            reasons.add("max-visited")
        for key, found in paths.items():
            if key not in results:
                results[key] = NetworkXGraphStore._result(found, reasons, visited, truncated)
        return results

    @staticmethod
    def _result(paths, reasons, visited, truncated):
        ordered = tuple(sorted(set(paths)))
        if ordered:
            status = "partial" if truncated or "cycle" in reasons else "complete"
        elif truncated or "cycle" in reasons:
            status = "partial"
        else:
            status = "not_found"
        reason = ",".join(sorted(reasons)) or None
        return PathSearchResult(ordered, status, visited, truncated, reason)

    @property
    def entity_count(self) -> int:
        return len(self._entities)

    @property
    def relation_count(self) -> int:
        return len(self._relations)


def _relation_key(relation: Relation) -> tuple[str, str, str, str]:
    return relation.kind, relation.source_id, relation.target_id, relation.id
