"""流水线边界的记录编解码。顺序游标不污染按需读取的缓存。"""
from dataclasses import dataclass
from collections.abc import Mapping
from contextlib import closing
from heapq import merge
import json
import re

from .core import Evidence, NormalizedFact, SourceLocation, SourceSpan
from .core.results import SealedRecords
from .working_set import ResourceFailure
from .intermediate import database_errors


_BASELINE, _EVENT, _PROJECT_MACRO, _LOCATED, _ASSERT = 1, 2, 4, 8, 16
_DEFAULT_SCOPE = 256
INTEGER_LITERAL, SIMPLE_CALL, BUDGET_CALL = 32, 64, 128
_INTEGER = re.compile(r"(?:[0-9]+|0[xX][0-9a-fA-F]+)")


def _call_traits(item):
    """按原有参数记录标记调用形状。预算不足与完整解析使用不同标志。"""
    if item.parse_mode != "tree_sitter_baseline" or item.metadata.get("compilationContextId"):
        return 0
    call = item.metadata.get("macroCall") or {}
    if call.get("reason") == "macro-token-budget":
        return BUDGET_CALL
    args = call.get("arguments", ())
    if len(args) == 1:
        tokens = args[0]
        if (len(tokens) == 1 and call.get("status") == "complete"
                or len(tokens) == 2 and tokens[0].get("value") in ("-", "+")
                and call.get("reason") == "unsupported-call-arguments"):
            if _INTEGER.fullmatch(tokens[-1].get("value", "")):
                return INTEGER_LITERAL
    if call.get("status") == "complete" and all(len(tokens) == 1 for tokens in args):
        return SIMPLE_CALL
    return 0


_EVENT_KINDS = {"preprocessor_condition", "preprocessor_branch", "macro_definition", "include",
                "call_expression", "macro_expansion", "type_reference", "inline_asm"}


def encode(item):
    if isinstance(item, Evidence):
        span = item.location
        pos = None if span is None else (
            span.start.path, span.start.line, span.start.column, span.end.line, span.end.column)
        fields = (item.id, item.kind, item.subject_id, item.value, item.producer, item.parse_mode,
                  item.confidence, pos, item.knowledge_sources, item.metadata)
    else:
        fields = (item.id, item.kind, item.subject_id, item.canonical_value, item.scope,
                  item.evidence_ids, item.context_ids, item.producers, item.metadata)
    return json.dumps(fields, separators=(",", ":"), default=dict).encode()


def decode(data, fact=False, *, graph=False):
    try:
        fields = json.loads(data)
        if fact:
            return NormalizedFact(*fields)
        if graph and fields[1] == "call_expression":
            # 只给图索引消费，不进入正文缓存；调用实参及知识来源仍留在原记录。
            fields[8] = ()
            fields[9] = {key: value for key, value in (fields[9] or {}).items() if key in
                         ("compilationContextId", "configuration", "definitionOrder", "includeOrder",
                          "structureComplete")}
        if fields[7] is not None:
            path, line, column, end, last = fields[7]
            fields[7] = SourceSpan(SourceLocation(path, line, column), SourceLocation(path, end, last))
        return Evidence(*fields)
    except (TypeError, ValueError, IndexError, KeyError) as error:
        raise ResourceFailure("scratch-invalid") from error


def _fact(data):
    return decode(data, True)


def event_order(item):
    start = item.location.start
    return item.metadata.get("sourceOrder", start.line * 1000000 + (start.column or 1))


def put(store, gen, item):
    order = item.kind + "\0" + item.scope if isinstance(item, NormalizedFact) else ""
    if isinstance(item, Evidence) and item.kind == "call_expression" and item.location:
        order = call_key(item.value, item.location.start)
    if isinstance(item, Evidence) and item.kind in ("macro_parameter", "macro_replacement_token"):
        order = str(item.metadata.get("macroDefinitionEvidenceId", ""))
    token = ref = None
    traits = 0
    if isinstance(item, Evidence):
        if item.parse_mode == "tree_sitter_baseline":
            traits |= _BASELINE
        if item.location and item.kind in _EVENT_KINDS:
            traits |= _EVENT
            if item.kind in {"macro_definition", "include"} or item.metadata.get("macroUndefName"):
                traits |= _PROJECT_MACRO
        if item.location:
            traits |= _LOCATED
            if item.metadata.get("standardAssert"):
                traits |= _ASSERT
        if (item.kind == "call_expression" and item.location
                and isinstance(item.value, str) and len(item.value) <= 256):
            # ref 为空时不能生成 complete 边。延迟建图也必须保留 partial 状态。
            token = item.value
            traits |= _call_traits(item)
            if item.confidence == "high":
                ref = item.location.start.path
        if item.metadata.get("macroUndefName"):
            token, ref = None, "undef"
    if isinstance(item, NormalizedFact):
        if item.kind == "usage_scope" and item.metadata.get("compilationContextId", "default") == "default":
            traits |= _DEFAULT_SCOPE
        if len(item.canonical_value) <= 256:
            token = item.canonical_value
        if len(item.evidence_ids) == 1:
            ref = item.evidence_ids[0]
    store.put(gen, item.id, item.subject_id, item.kind, order, (encode(item),), token=token, ref=ref, traits=traits,
              event_pos=event_order(item) if traits & _EVENT else None)


@dataclass(frozen=True)
class Records(SealedRecords):
    store: object
    generation: int
    fact: bool = False
    extra: tuple = ()

    def _items(self, *, sizes=None, **filters):
        with closing(self.store.rows(self.generation, **filters)) as rows:
            for row in rows:
                item = decode(b"".join(self.store.blocks(row)), self.fact, graph=filters.get("call_header", False))
                if item.id != row[0]:
                    raise ResourceFailure("scratch-invalid")
                if sizes is not None:
                    sizes[0] += 12 * row[3] + 512
                yield item

    def __len__(self):
        return len(RecordIndex(self))

    def __iter__(self):
        yield from self.ordered(self.fact)

    def ordered(self, by_kind):
        primary = self._stream(by_kind)
        if not self.extra:
            yield from primary
            return
        # 仅旁路小规模的构建派生记录，重复 ID 取后一个生产者。
        key = (lambda x: (x.kind, x.scope, x.id)) if by_kind else (lambda x: x.id)
        extra = {x.id: x for x in self.extra}
        yield from merge((item for item in primary if item.id not in extra),
                         sorted(extra.values(), key=key), key=key)

    def _stream(self, by_kind):
        # 小分区会被多个分析器反复读取，按编码字节保守放大计费。超过份额直接走游标。
        budget = self.store.budget
        cost = 12 * self.store.encoded.get(self.generation, 0) + 512
        key = ("records", self.generation, by_kind)
        if budget.pressure or cost > budget.cache.capacity // 2 or (
                key not in budget.cache.entries and cost + budget.cache.used > budget.cache.capacity):
            yield from self._items(ordered=by_kind)
            return
        with budget.cache.borrow(key, lambda: tuple(self._items(ordered=by_kind)), cost) as rows:
            yield from rows

    def event_overlays(self):
        """增量影响的文件。跨文件覆盖旧 ID 时，旧文件也要重算基线优先级。"""
        affected = {item.subject_id for item in self.extra
                    if item.parse_mode == "tree_sitter_baseline" or item.kind in _EVENT_KINDS}
        self.store._check(self.generation)
        with database_errors():
            for item in self.extra:
                row = self.store.db.execute(f"SELECT subject FROM records_{self.generation} WHERE key=?",
                                            (item.id,)).fetchone()
                if row:
                    affected.add(row[0])
        return affected

    def macro_events(self, subject, project_only):
        """基线判断包含无位置的记录。增量覆盖时仍按合并后的完整文件判定。"""
        if self.extra:
            yield from self.subset(subject=subject)
            return
        yield from self.event_sequence(subject, project_only)

    def event_sequence(self, subject, project_only):
        """小文件按代次复用只读事件。超过单区预算时在磁盘排序并按下标回读。"""
        store, gen = self.store, self.generation
        store._check(gen)
        budget = store.budget
        slot = ("events", gen, subject, project_only)
        if not budget.pressure and slot in budget.cache.entries:
            with budget.cache.borrow(slot, None, 0) as events:
                return list(events)
        def stats():
            traits = _PROJECT_MACRO if project_only else _EVENT
            if store.has_trait(gen, subject, _BASELINE):
                traits |= _BASELINE
            with database_errors():
                count, size = store.db.execute(f"SELECT COUNT(*),sum(size) FROM records_{gen} "
                                               "WHERE subject=? AND (traits & ?)=?", (subject, traits, traits)).fetchone()
            return traits, count, size

        info = ("event-stats", gen, subject, project_only)
        if (budget.pressure or budget.cache.capacity < 65536
                or info not in budget.cache.entries and not store.repeated_read(info)):
            traits, count, size = stats()
        else:
            with budget.cache.borrow(info, stats, 1024) as result:
                traits, count, size = result
        if not count:
            return []
        weight = 12 * size + 512 * count
        if budget.pressure or weight > min(budget.cache.capacity // 32, 8 << 20):
            return EventWindow(self, subject, traits, count)
        def load():
            return tuple(sorted(self._items(subject=subject, required_traits=traits),
                                key=lambda item: (event_order(item), item.id)))
        if not store.repeated_read(slot):
            return list(load())
        with budget.cache.borrow(slot, load, weight) as events:
            return list(events)

    def groups(self):
        """按 subject、ID 顺序消费，每次只持有一个分组的输入。"""
        for subject in self.store.subjects(self.generation):
            yield subject, self._items(subject=subject)

    def demanded_calls(self, names, reachable):
        """需求收集只读名称和实参词；不构造完整、递归冻结的 Evidence。"""
        extra = {item.id: item for item in self.extra}
        def needed(name, metadata):
            return name in names and (reachable is None or name in reachable or any(
                token["value"] in reachable
                for arg in metadata.get("macroCall", {}).get("arguments", ()) for token in arg))
        with closing(self.store.rows(self.generation, kind="call_expression",
                    predicate=lambda key, kind, token, ref: token is None or token in names)) as rows:
            for row in rows:
                if row[0] in extra:
                    continue
                fields = json.loads(b"".join(self.store.blocks(row)))
                if fields[0] != row[0]:
                    raise ResourceFailure("scratch-invalid")
                if needed(str(fields[3]), fields[9]):
                    yield row[0], fields[2]
        for item in extra.values():
            if item.kind == "call_expression" and needed(str(item.value), item.metadata):
                yield item.id, item.subject_id

    def assertion_sites(self, subject):
        """只解码断言元数据。附加证据继续覆盖同 ID 的旧记录。"""
        observed = {}
        extra = {item.id: item for item in self.extra}
        records = merge((item for item in self._items(subject=subject, required_traits=_ASSERT)
                         if item.id not in extra),
                        sorted((item for item in extra.values() if item.subject_id == subject), key=lambda x: x.id),
                        key=lambda x: x.id)
        for item in records:
            if item.location:
                start = item.location.start
                if item.metadata.get("standardAssert"):
                    observed.setdefault((start.line, start.column), []).append(
                        {**item.metadata["standardAssert"], "evidenceId": item.id})
        return observed

    def filtered(self, predicate):
        """只在默认匹配器能证明整类名称不命中时跳过解码。额外项仍按原顺序覆盖。"""
        extra = {item.id: item for item in self.extra}
        key = lambda item: (item.kind, item.scope, item.id)
        def select(key, kind, token, ref):
            return token is None or predicate(kind, token)
        yield from merge((item for item in self._items(ordered=True, predicate=select) if item.id not in extra),
                         sorted(extra.values(), key=key), key=key)

    def subset(self, **filters):
        """复用已封存索引，保持附加记录覆盖相同 ID 的语义。"""
        extra = {item.id: item for item in self.extra}
        def matches(item):
            return (item.kind == filters.get("kind", item.kind)
                    and item.subject_id == filters.get("subject", item.subject_id)
                    and ("ordering" not in filters or
                         item.metadata.get("macroDefinitionEvidenceId") == filters["ordering"]))
        order = (lambda x: (x.kind, x.scope, x.id)) if filters.get("ordered") else (lambda x: x.id)
        yield from merge((item for item in self._items(**filters) if item.id not in extra),
                         sorted((item for item in extra.values() if matches(item)), key=order), key=order)

    def scope_heads(self, subjects):
        """单引用、默认配置只取头。长记录或多配置回到原文，覆盖按 ID 处理。"""
        store, gen = self.store, self.generation
        store._check(gen)
        extra = {f.id: f for f in self.extra}
        with database_errors():
            rows = store.db.execute(f"SELECT key,subject,traits,ref FROM records_{gen} "
                                    "WHERE kind='usage_scope' ORDER BY key")
            for key, subject, traits, ref in rows:
                if subject not in subjects or key in extra:
                    continue
                if ref and traits & _DEFAULT_SCOPE:
                    yield key, subject, "default", (ref,)
                else:
                    item = self.by_id(key)
                    yield key, subject, item.metadata.get("compilationContextId", "default"), item.evidence_ids
        for item in extra.values():
            if item.kind == "usage_scope" and item.subject_id in subjects:
                yield item.id, item.subject_id, item.metadata.get("compilationContextId", "default"), item.evidence_ids

    def definition(self, key, kind):
        return self.store.kind_of(self.generation, key) == kind

    def by_id(self, key):
        with self.store.read(self.generation, key, decoder=_fact if self.fact else decode) as item:
            return item

    def plain(self):
        return Records(self.store, self.generation, self.fact)

    def extend(self, items):
        return Records(self.store, self.generation, self.fact, self.extra + tuple(items))


class EventWindow:
    """每个大文件只建立一次有序行号索引。切片逐项消费，正文走共享的按字节缓存。"""

    PAGE_SIZE = 256

    def __init__(self, records, subject, traits, count):
        self.records, self.count = records, count
        self.partition = subject, traits
        store, gen = records.store, records.generation
        self.name = f"events_{gen}"
        ready = ("event-ready", gen, self.partition)
        cache = store.budget.cache
        if ready in cache.entries:
            return
        store.flush()
        store.budget.admit()
        with database_errors():
            store.db.execute(f"CREATE TABLE IF NOT EXISTS {self.name} (subject, traits, pos, seq, "
                             "PRIMARY KEY(subject,traits,pos)) WITHOUT ROWID")
            if not store.db.execute(f"SELECT 1 FROM {self.name} WHERE subject=? AND traits=? LIMIT 1",
                                    self.partition).fetchone():
                store._account(128 * count)
                store.db.execute(f"INSERT INTO {self.name} SELECT subject,?,"
                                 f"row_number() OVER (ORDER BY event_pos,key)-1,seq FROM records_{gen} "
                                 "WHERE subject=? AND (traits & ?)=?", (traits, subject, traits, traits))
                store.flush()
        if not store.budget.pressure and cache.capacity >= 65536:
            with cache.borrow(ready, lambda: True, 512):
                pass

    def __len__(self):
        return self.count

    def __getitem__(self, position):
        if isinstance(position, slice):
            return (self[i] for i in range(*position.indices(self.count)))
        if not 0 <= position < self.count:
            raise IndexError(position)
        store, gen = self.records.store, self.records.generation
        store._check(gen)
        if position % 512 == 0:
            store.budget.admit()
        start = position // self.PAGE_SIZE * self.PAGE_SIZE
        size = min(self.PAGE_SIZE, self.count - start)
        cache = store.budget.cache
        # 页面只存稳定 ID，正文仍由 by_id 统一校验和缓存。小预算下退回单行读取。
        weight = 512 + 256 * size
        if not store.budget.pressure and weight <= cache.capacity // 32:
            slot = ("event-page", gen, self.partition, start)
            hot = ("decoded-events", gen, self.partition, start)
            if hot in cache.entries:
                with cache.borrow(hot, None, 0) as items:
                    return items[position - start]
            # 确有重复回放时才提升为不可变正文页。只复用结构，每次重新求宏环境。
            if position == start and slot in cache.entries and store.budget.borrowed <= store.budget.available // 2:
                loaded = self._promote(hot, start, size)
                if loaded is not None:
                    return loaded
            with cache.borrow(slot, lambda: self._page(start, size), weight) as page:
                key = page[position - start]
            return self.records.by_id(key)
        with database_errors():
            row = store.db.execute(f"SELECT r.key FROM {self.name} e JOIN records_{gen} r ON r.seq=e.seq "
                                   "WHERE e.subject=? AND e.traits=? AND e.pos=?",
                                   (*self.partition, position)).fetchone()
        if not row:
            raise ResourceFailure("scratch-invalid")
        return self.records.by_id(row[0])

    def _promote(self, slot, start, size):
        store, gen = self.records.store, self.records.generation
        where = (f"FROM {self.name} e JOIN records_{gen} r ON r.seq=e.seq "
                 "WHERE e.subject=? AND e.traits=? AND e.pos>=? AND e.pos<?")
        params = (*self.partition, start, start + size)
        with database_errors():
            count, total = store.db.execute("SELECT count(*),sum(r.size) " + where, params).fetchone()
            if count != size:
                raise ResourceFailure("scratch-invalid")
            weight = 512 * size + 12 * total
            budget = store.budget
            if weight > min(budget.cache.capacity // 32, 8 << 20):
                return None
            budget.admit(weight)
            if budget.pressure:
                return None
            def load():
                rows = store.db.execute("SELECT r.key,r.seq,r.value,r.size,r.digest,r.version " +
                                        where + " ORDER BY e.pos", params)
                items = []
                for row in rows:
                    item = decode(b"".join(store.blocks(row)))
                    if item.id != row[0]:
                        raise ResourceFailure("scratch-invalid")
                    items.append(item)
                return tuple(items)
            with budget.cache.borrow(slot, load, weight) as page:
                return page[0]

    def _page(self, start, size):
        """按严格连续的位置读取已封存分区，缺行时不能把后续事件错位。"""
        with database_errors():
            rows = self.records.store.db.execute(
                f"SELECT r.key FROM {self.name} e JOIN records_{self.records.generation} r ON r.seq=e.seq "
                "WHERE e.subject=? AND e.traits=? AND e.pos>=? AND e.pos<? ORDER BY e.pos",
                (*self.partition, start, start + size))
            keys = tuple(key for key, in rows)
        if len(keys) != size:
            raise ResourceFailure("scratch-invalid")
        return keys


class CallSites:
    """按文件和行列点查。复用 call_key 的位置，不为一次断言重建整个文件的字典。"""

    def __init__(self, records):
        self.records = records
        self.extra = {item.id: item for item in records.extra}
        self.sites = {}
        for key, item in sorted(self.extra.items()):
            if item.location and item.kind == "call_expression":
                start = item.location.start
                self.sites[item.subject_id, start.line, start.column] = key
        store, gen = records.store, records.generation
        store._check(gen)
        store.flush()
        store.budget.admit()
        with database_errors():
            store.db.execute(f"CREATE INDEX IF NOT EXISTS calls_{gen} ON records_{gen}"
                             "(subject,json_extract(ordering,'$[2]'),json_extract(ordering,'$[3]'),key) "
                             "WHERE kind='call_expression' AND ordering!=''")

    def get(self, point):
        store, gen = self.records.store, self.records.generation
        store._check(gen)
        with database_errors():
            rows = store.db.execute(f"SELECT key FROM records_{gen} INDEXED BY calls_{gen} "
                                    "WHERE kind='call_expression' AND ordering!='' AND subject=? "
                                    "AND json_extract(ordering,'$[2]')=? AND json_extract(ordering,'$[3]') IS ? "
                                    "ORDER BY key DESC", point)
            # 与按稳定 ID 正序写字典一致，覆盖后的同位置取最大 ID。
            base = next((key for key, in rows if key not in self.extra), "")
            return max(base, self.sites.get(point, "")) or None


class RecordIndex(Mapping):
    """稳定 ID 索引。顺序读保留原遍历次序，随机读只反序列化命中的条目。"""

    def __init__(self, records):
        self.records = records
        self.extra = {item.id: item for item in records.extra}

    def __contains__(self, key):
        if key in self.extra:
            return True
        store, gen = self.records.store, self.records.generation
        store._check(gen)
        slot = (gen, key, _fact if self.records.fact else decode)
        return slot in store.budget.cache.entries or store.contains(gen, key)

    def located_kind(self, key):
        if key in self.extra:
            item = self.extra[key]
            return item.kind if item.location else None
        store, gen = self.records.store, self.records.generation
        store._check(gen)
        with database_errors():
            row = store.db.execute(f"SELECT kind FROM records_{gen} WHERE key=? AND (traits & ?)!=0",
                                   (key, _LOCATED)).fetchone()
            return row[0] if row else None

    def __getitem__(self, key):
        item = self.get(key)
        if item is None:
            raise KeyError(key)
        return item

    def get(self, key, default=None):
        if key in self.extra:
            return self.extra[key]
        # 冷读一次取行，热读直接复用正文。行缺失与摘要损坏分别处理。
        records = self.records
        with records.store.read(records.generation, key, decoder=_fact if records.fact else decode,
                                missing_ok=True) as item:
            return default if item is None else item

    def __len__(self):
        store, gen = self.records.store, self.records.generation
        return store.count_rows(gen) + sum(not store.contains(gen, key) for key in self.extra)

    def __iter__(self):
        for item in self.records:
            yield item.id

    def values(self):
        return self.records

    def items(self):
        return ((item.id, item) for item in self.records)


def record_index(items):
    if isinstance(items, Records) and items.store.encoded.get(items.generation, 0) * 12 > items.store.budget.cache.capacity // 2:
        return RecordIndex(items)
    return {item.id: item for item in items}


def ordered_evidence(items):
    return items if isinstance(items, Records) else sorted(items, key=lambda item: item.id)


def valid_links(snapshot, subjects, evidence_ids):
    """只缓存两个已封存代次间已验证的引用。主体范围和追加/覆盖部分每次重新检查。"""
    facts, evidence = snapshot.facts, snapshot.evidence
    def valid(item):
        return item.subject_id in subjects and all(key in evidence_ids for key in item.evidence_ids)
    if not (isinstance(facts, Records) and isinstance(evidence, Records) and facts.store is evidence.store):
        return all(valid(item) for item in facts)
    store = facts.store
    gen, source = facts.generation, evidence.generation
    store._check(gen)
    store._check(source)
    overrides = {item.id: item for item in facts.extra}
    if not all(map(valid, overrides.values())):
        return False
    with database_errors():
        if any(subject not in subjects for subject in store.subjects(gen)):
            # 覆盖项可能替换了最后一个指向旧主体的事实。
            return bool(overrides) and all(valid(item) for item in facts)
        if (gen, source) in store.checked_links:
            return True
        reusable = True
        # 单引用直接连接唯一键索引。多引用和分块事实走原校验路径。
        rows = store.db.execute(
            f"SELECT f.key,f.ref FROM records_{gen} f LEFT JOIN records_{source} e ON e.key=f.ref "
            "WHERE e.key IS NULL")
        for key, ref in rows:
            if key in overrides:
                reusable = False
                continue
            refs = (ref,) if ref is not None else facts.by_id(key).evidence_ids
            for identifier in refs:
                if not store.contains(source, identifier):
                    reusable = False
                    if identifier not in evidence_ids:
                        return False
        if reusable:
            store.checked_links.add((gen, source))
        return True


def build_partition(items):
    """组合前端将构建条目单独追加。只查询该分区，保留重复键覆盖和原始排序。"""
    if not isinstance(items, Records):
        return items
    key = (lambda x: (x.kind, x.scope, x.id)) if items.fact else (lambda x: x.id)
    return tuple(sorted({item.id: item for item in items.extra}.values(), key=key))


def kind_in_id_order(items, kind):
    if isinstance(items, Records):
        return items.subset(kind=kind)
    return sorted(of_kind(items, kind), key=lambda item: item.id)


def of_kind(items, kind):
    if isinstance(items, Records):
        return items.subset(kind=kind)
    return (item for item in items if item.kind == kind)


def subject_facts(items, subject, kinds):
    """保持原事实顺序。只为当前可达源文件打开游标。"""
    if isinstance(items, Records):
        items = items.subset(subject=subject, ordered=True)
    return (x for x in items if x.subject_id == subject and x.kind in kinds)


def call_key(name, start):
    return json.dumps((name, start.path, start.line, start.column), ensure_ascii=False, separators=(",", ":"))


def direct_call_lookup(items):
    """调用节点与实参 token 可能重合，使用已有的顺序索引，不再复制全部位置。"""
    if not isinstance(items, Records):
        return {(item.value, item.location.start) for item in items
                if item.kind == "call_expression" and item.location}.__contains__
    extras = {item.id: item for item in items.extra}
    appended = direct_call_lookup(items.extra)
    def contains(pair):
        if appended(pair):
            return True
        return any(key not in extras for key, in items.store.rows(
            items.generation, ordering=call_key(*pair), keys_only=True))
    return contains


def selected_evidence(items, *kinds):
    """只为需要的类型开游标。跨类型按证据 ID 归并，内存与类型数量成正比。"""
    if isinstance(items, Records):
        return merge(*(items.subset(kind=kind) for kind in kinds), key=lambda item: item.id)
    return (item for item in items if item.kind in kinds)


def without_dialect(items, dialect):
    # CLI 的构建事实只存在于追加区，源事实的封存代次无需反复复制。
    if isinstance(items, Records):
        return items.plain().extend(item for item in items.extra if dialect not in item.metadata)
    return tuple(item for item in items if dialect not in item.metadata)


class Attachments:
    """按宏定义定位附件，不把整个项目的 token 列表留在会话中。"""
    def __init__(self, records, kind):
        self.records, self.kind = records, kind

    def _load(self, definition):
        return sorted(self.records.subset(kind=self.kind, ordering=definition),
                      key=lambda item: item.metadata.get("ordinal", 0))

    def __getitem__(self, definition):
        store, gen = self.records.store, self.records.generation
        store._check(gen)
        slot = ("attachments", gen, self.kind, definition)
        cache = store.budget.cache
        if self.records.extra or store.budget.pressure:
            return self._load(definition)
        if slot in cache.entries:
            with cache.borrow(slot, None, 0) as group:
                return list(group)
        if not store.repeated_read(slot):
            return self._load(definition)
        sizes = [512 + 4 * len(definition)]
        items = sorted(self.records._items(kind=self.kind, ordering=definition, sizes=sizes),
                       key=lambda item: item.metadata.get("ordinal", 0))
        if not store.budget.pressure and sizes[0] <= cache.capacity // 32:
            with cache.borrow(slot, lambda: tuple(items), sizes[0]):
                pass
        return items

    def get(self, definition, default=()):
        return self[definition] or default

    def items(self):
        for definition in of_kind(self.records, "macro_definition"):
            yield definition.id, self._load(definition.id)


def by_id(items):
    return items.ordered(False) if isinstance(items, Records) else sorted(items, key=lambda item: item.id)
