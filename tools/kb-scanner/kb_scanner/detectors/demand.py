"""Conservative proof requests using the same rules as final local detection."""
from collections import defaultdict
from functools import lru_cache
from types import SimpleNamespace

from ..spool import Records
from ..intermediate import database_errors

from .definitions import DEFAULT_DEFINITIONS
from .matchers import KnowledgeIndex, match_fact


def matching_facts(facts, definitions, index, family="x86"):
    """匹配器只读取类型和规范值。只跳过无任何匹配的名称，命中时逐位置处理。"""
    if not isinstance(facts, Records):
        return facts

    @lru_cache(maxsize=2048)
    def selected(kind, token):
        head = SimpleNamespace(kind=kind, canonical_value=token)
        return any(match_fact(rule, head, index, family) is not None for rule in definitions.get(kind, ()))

    return facts.filtered(selected)


def shared_index(records, knowledge):
    """一个扫描会话只保留最近一个知识快照的规则索引。"""
    if not isinstance(records, Records):
        return KnowledgeIndex(knowledge)
    cached = getattr(records.store, "rule_index", None)
    if cached is None or cached[0] is not knowledge:
        records.store.rule_index = knowledge, KnowledgeIndex(knowledge)
    return records.store.rule_index[1]


class FactProofDemand:
    def __init__(self, definitions=DEFAULT_DEFINITIONS, matcher=match_fact):
        self._definitions = defaultdict(list)
        for definition in definitions.values():
            self._definitions[definition.input_kind].append(definition)
        self._matcher = matcher
        self._default = definitions is DEFAULT_DEFINITIONS and matcher is match_fact

    def __call__(self, facts, knowledge):
        records = facts.facts
        if self._default and isinstance(records, Records):
            return self._project(records, knowledge)
        index = KnowledgeIndex(knowledge)
        evidence_ids = set()
        rows = matching_facts(facts.facts, self._definitions, index) if self._matcher is match_fact else facts.facts
        for fact in rows:
            if any(self._matcher(definition, fact, index) is not None
                   for definition in self._definitions.get(fact.kind, ())):
                evidence_ids.update(fact.evidence_ids)
        return frozenset(evidence_ids)

    def _project(self, records, knowledge):
        """按封存代次保留基础事实到证据的紧凑映射，追加项始终最后覆盖。"""
        store = records.store
        store._check(records.generation)
        cached = getattr(store, "proof_request", None)
        index = shared_index(records, knowledge)
        with database_errors():
            if cached is None or cached[0] is not knowledge or cached[1] != records.generation:
                store.proof_request = None
                db = store.db
                db.execute("DROP TABLE IF EXISTS proof_request")
                db.execute("CREATE TABLE proof_request(fact, evidence)")
                @lru_cache(maxsize=4096)
                def selected(kind, token):
                    head = SimpleNamespace(kind=kind, canonical_value=token)
                    return any(match_fact(rule, head, index) is not None
                               for rule in self._definitions.get(kind, ()))

                # 封存行头只在有短规范值且恰好一个证据时足够。其余行按键校验正文。
                for n, (key, kind, token, ref) in enumerate(db.execute(
                        f"SELECT key,kind,token,ref FROM records_{records.generation}")):
                    if n % 512 == 0:
                        store.budget.admit()
                    if kind not in self._definitions or (token is not None and not selected(kind, token)):
                        continue
                    if token is None or ref is None:
                        fact = records.by_id(key)
                        if token is None and not any(match_fact(rule, fact, index) is not None
                                                     for rule in self._definitions[kind]):
                            continue
                        ids = fact.evidence_ids
                    else:
                        ids = (ref,)
                    for eid in ids:
                        store._account(128 + len(key) + len(eid))
                        db.execute("INSERT INTO proof_request VALUES (?,?)", (key, eid))
                store.flush()
                store.proof_request = knowledge, records.generation
            extra = {fact.id: fact for fact in records.extra}
            result = {eid for key, eid in store.db.execute("SELECT fact,evidence FROM proof_request")
                      if key not in extra}
        for fact in extra.values():
            if any(match_fact(rule, fact, index) is not None
                   for rule in self._definitions.get(fact.kind, ())):
                result.update(fact.evidence_ids)
        return frozenset(result)
