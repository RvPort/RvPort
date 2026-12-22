from __future__ import annotations

import unittest

from kb_scanner.core import Entity, Relation, stable_id
from kb_scanner.graph import NetworkXGraphStore


def entity(name: str) -> Entity:
    return Entity(stable_id("entity", name), "node", name)


def relation(source: Entity, target: Entity, kind: str = "flows", suffix: str = "") -> Relation:
    return Relation(stable_id("relation", source.id, target.id, kind, suffix), kind, source.id, target.id)


class NetworkXGraphStoreTests(unittest.TestCase):
    def test_shared_prefixes_preserve_parallel_and_converging_paths(self):
        ids = [f"{i:064x}" for i in range(9)]
        edges = {"s": (("a", ids[1]), ("a", ids[2]), ("b", ids[3])),
                 "a": (("c", ids[4]), ("t", ids[5])), "b": (("c", ids[6]),),
                 "c": (("t", ids[7]), ("s", ids[8]))}
        expected = tuple(tuple(ids[i] for i in path) for path in
                         ((1, 4, 7), (1, 5), (2, 4, 7), (2, 5), (3, 6, 7)))
        for depth in (3, 8, 9, 32):
            with self.subTest(depth=depth):
                result = NetworkXGraphStore._walk("s", ("t",), edges.__getitem__, depth, 100, 8)["t"]
                self.assertEqual(result.paths, expected)
                self.assertEqual((result.visited, result.reason, result.truncated), (12, "cycle", False))

    def test_root_and_deep_paths_materialize_only_their_own_edges(self):
        def steps(node):
            return ((node + 1, f"{node:064x}"), (0, "f"*64))

        walk = NetworkXGraphStore._walk
        root = walk(0, (0,), self.fail, 8, 1, 1)[0]
        self.assertEqual((root.paths, root.visited, root.status), (((),), 1, "complete"))
        deep = walk(0, (40,), steps, 40, 41, 2)[40]
        self.assertEqual(deep.paths, (tuple(f"{i:064x}" for i in range(40)),))
        self.assertEqual((deep.reason, deep.visited, deep.truncated), ("cycle", 41, False))

    def test_saturated_walk_waits_for_both_omission_and_cycle_then_stops_reading(self):
        for suffix in (("s", "other"), ("other", "s")):
            closed = []

            def steps(node):
                self.assertEqual(node, "s")
                try:
                    for dst in ("queued", "t", *suffix):
                        yield dst, stable_id("to", dst)
                    self.fail("已经确定省略和环，不应再读下一条边")
                finally:
                    closed.append(node)

            results = NetworkXGraphStore._walk("s", ("t", "missing"), steps, 8, 3, 1)
            self.assertEqual(closed, ["s"])
            self.assertEqual((results["t"].visited, results["t"].reason, results["t"].paths),
                             (3, "cycle,max-paths", ((stable_id("to", "t"),),)))
            self.assertEqual(results["missing"].reason, "cycle,max-visited")

    def test_saturated_walk_still_probes_depth_and_freezes_earlier_targets(self):
        # a 入队的两个末层节点仍要判断是否有更深的边。b 之后已知有省略和环。
        edges = {"s": (("x", "1"*64), ("a", "2"*64), ("b", "3"*64)),
                 "a": (("last", "4"*64), ("skip", "5"*64), ("y", "6"*64)),
                 "b": (("s", "7"*64), ("outside", "8"*64)), "last": (("deeper", "9"*64),)}
        results = NetworkXGraphStore._walk("s", {"x", "y"}, edges.__getitem__, 2, 7, 1,
                                           discover_limit=2)
        self.assertEqual((results["x"].reason, results["x"].visited), ("max-paths", 2))
        self.assertEqual((results["y"].reason, results["y"].visited, results["y"].paths),
                         ("cycle,max-depth,max-paths", 7, (("2"*64, "6"*64),)))

    def test_saturation_alone_does_not_imply_omission_or_hide_a_late_cycle(self):
        walk = NetworkXGraphStore._walk
        edges = {"s": (("a", "1"), ("b", "2")), "a": (("s", "3"),), "b": ()}
        result = walk("s", ("t",), edges.__getitem__, 8, 3, 4)["t"]
        self.assertEqual((result.reason, result.truncated), ("cycle", False))
        edges["a"], edges["b"] = (("outside", "4"),), (("s", "5"),)
        result = walk("s", ("t",), edges.__getitem__, 8, 3, 4)["t"]
        self.assertEqual((result.reason, result.truncated), ("cycle,max-visited", True))
        del edges["b"]
        with self.assertRaises(KeyError):
            walk("s", ("t",), edges.__getitem__, 8, 3, 4)

    def test_exhausted_walk_never_reads_adjacency_or_discovers_an_endpoint(self):
        # 直接验证遍历内核的预算保护，公共入口另有正数参数校验。
        walk = NetworkXGraphStore._walk
        targets = frozenset(("sink",))
        stopped = walk("start", targets, self.fail, 8, 0, 4)["sink"]
        self.assertEqual((stopped.visited, stopped.reason, stopped.truncated, stopped.paths),
                         (0, "max-visited", True, ()))
        self.assertEqual(walk("start", targets, self.fail, 8, 0, 4, discover_limit=2), {})

    def test_shared_leaf_search_freezes_each_targets_own_truncation(self):
        edges = {"start": (("x","a"*64), ("x","b"*64), ("mid","c"*64)),
                 "mid": (("start","d"*64), ("y","e"*64))}
        walk = NetworkXGraphStore._walk
        result = walk("start", ("x","y","missing"), lambda k: iter(edges[k]), 3, 10, 1)
        self.assertEqual((result["x"].paths,result["x"].visited,result["x"].reason),
                         ((("a"*64,),),2,"max-paths"))
        self.assertEqual((result["y"].paths,result["y"].visited,result["y"].reason),
                         ((("c"*64,"e"*64),),5,"cycle"))
        self.assertEqual(result["missing"].paths, ())
        self.assertEqual(result["missing"].reason, "cycle")
        limited = walk("start", ("x","y"), lambda k: iter(edges[k]), 3, 2, 1)
        self.assertEqual(limited["x"].reason, "max-paths")
        self.assertEqual(limited["y"].reason, "max-visited")

    def test_entities_relations_parallel_edges_and_filters_are_domain_objects(self) -> None:
        store = NetworkXGraphStore()
        left, right = entity("left"), entity("right")
        store.add_entity(left)
        store.add_entity(right)
        first = relation(left, right, "calls")
        second = relation(left, right, "expands_to")
        store.add_relation(second)
        store.add_relation(first)
        store.add_relation(first)
        self.assertEqual(store.entity(left.id), left)
        self.assertIsNone(store.entity(stable_id("missing")))
        self.assertEqual(store.entity_count, 2)
        self.assertEqual(store.relation_count, 2)
        self.assertEqual(store.outgoing(left.id), (first, second))
        self.assertEqual(store.outgoing(left.id, "calls"), (first,))
        self.assertEqual(store.incoming(right.id, "expands_to"), (second,))
        self.assertEqual(store.outgoing(stable_id("missing")), ())
        self.assertEqual(store.incoming(stable_id("missing")), ())
        self.assertTrue(all(type(item) is Relation for item in store.outgoing(left.id)))

    def test_collisions_and_unknown_endpoints_are_rejected(self) -> None:
        store = NetworkXGraphStore()
        left, right = entity("left"), entity("right")
        store.add_entity(left)
        store.add_entity(left)
        with self.assertRaises(ValueError):
            store.add_entity(Entity(left.id, "other", "collision"))
        with self.assertRaises(ValueError):
            store.add_relation(relation(left, right))
        store.add_entity(right)
        edge = relation(left, right)
        store.add_relation(edge)
        with self.assertRaises(ValueError):
            store.add_relation(Relation(edge.id, "other", left.id, right.id))

    def test_path_search_handles_success_not_found_missing_and_bad_budgets(self) -> None:
        store = NetworkXGraphStore()
        nodes = [entity(str(index)) for index in range(4)]
        for item in nodes:
            store.add_entity(item)
        edges = [relation(nodes[index], nodes[index + 1]) for index in range(3)]
        for edge in edges:
            store.add_relation(edge)
        found = store.search_paths(nodes[0].id, nodes[3].id, max_depth=4, max_visited=10, max_paths=2)
        self.assertEqual(found.status, "complete")
        self.assertEqual(found.paths, (tuple(item.id for item in edges),))
        missing = store.search_paths(nodes[3].id, nodes[0].id, max_depth=4, max_visited=10, max_paths=2)
        self.assertEqual(missing.status, "not_found")
        unknown = store.search_paths(stable_id("missing"), nodes[0].id, max_depth=4, max_visited=10, max_paths=2)
        self.assertEqual((unknown.status, unknown.reason), ("unknown", "missing-endpoint"))
        for budgets in ((0, 1, 1), (1, 0, 1), (1, 1, 0)):
            with self.subTest(budgets=budgets), self.assertRaises(ValueError):
                store.search_paths(nodes[0].id, nodes[1].id, max_depth=budgets[0], max_visited=budgets[1], max_paths=budgets[2])

    def test_path_search_reports_depth_visited_cycle_and_path_count_limits(self) -> None:
        store = NetworkXGraphStore()
        source, a, b, target = (entity(name) for name in ("source", "a", "b", "target"))
        for item in (source, a, b, target):
            store.add_entity(item)
        for edge in (
            relation(source, a, suffix="one"),
            relation(source, b, suffix="two"),
            relation(a, target),
            relation(b, target),
            relation(a, source, suffix="cycle"),
        ):
            store.add_relation(edge)
        depth = store.search_paths(source.id, target.id, max_depth=1, max_visited=20, max_paths=4)
        self.assertEqual((depth.status, depth.truncated, depth.reason), ("partial", True, "max-depth"))
        visited = store.search_paths(source.id, target.id, max_depth=4, max_visited=1, max_paths=4)
        self.assertEqual((visited.status, visited.reason), ("partial", "max-visited"))
        limited = store.search_paths(source.id, target.id, max_depth=4, max_visited=20, max_paths=1)
        self.assertEqual(limited.status, "partial")
        self.assertIn("max-paths", limited.reason)
        self.assertEqual(len(limited.paths), 1)
        cycle_only = store.search_paths(a.id, b.id, max_depth=4, max_visited=20, max_paths=4)
        self.assertEqual(cycle_only.status, "partial")
        self.assertIn("cycle", cycle_only.reason)


if __name__ == "__main__":
    unittest.main()
