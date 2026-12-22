"""证据图分析器：把规范化快照物化为实体-关系图并解析证明路径。

analyzer 阶段的核心模块。三步走：
1. GraphEntityIndexer 把 Evidence 归一成图实体（宏定义/调用点/枚举/分支等）；
2. RelationBuilder 建立关系（defines/includes/calls/invokes_macro/expands_to/
   guarded_by/alternative_to/selects 等），全部带证据溯源与五态状态；
3. ProofPathResolver 在图上做有界搜索产出 ProofPath，并派生 reachable_from 关系。
所有实体/关系 ID 都是 stable_id（SHA-256），输出按 ID 排序保证确定性。
"""
from __future__ import annotations
from bisect import bisect_left, bisect_right
from hashlib import sha256
from .span_lookup import SpanLookup

import re
from collections import defaultdict
from dataclasses import dataclass, replace
from pathlib import PurePosixPath
from typing import Callable

from ..core import (
    AnalysisSnapshot,
    CompletionStatus,
    Diagnostic,
    DiagnosticSeverity,
    Entity,
    Evidence,
    KnowledgeSnapshot,
    NormalizedSnapshot,
    Relation,
    ScanContext,
    SourceSpan,
    StageResult,
    stable_id,
)
from ..graph import GraphStore, NetworkXGraphStore
from .macro_resolution import MacroDefinitionResolver, MacroResolution
from ..spool import (
    INTEGER_LITERAL, SIMPLE_CALL, BUDGET_CALL, Records, record_index, ordered_evidence, selected_evidence, valid_links,
)
from ..intermediate import CURRENT
from ..spool import encode, decode
from ..working_set import ResourceFailure
from ..graph.disk import DiskGraph
from ..graph.catalog import Nodes, Bindings, Edges, GraphRows, GuardLines, lookup, Definitions, DefinitionFiles
from .proof import ProofBudgets, ProofPathResolver
from .relation_diagnostics import relation_diagnostic
from .architecture_guards import Containment, GuardIndex, StoredGuards, foreign_guard_proof, required_foreign


_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
# 分支角色判定用的词表正则：riscv/generic/portable/scalar（x86 走知识库+专用正则）。
_ROLE_PATTERNS = {
    "riscv": re.compile(r"(?i)(?<![A-Za-z0-9])riscv(?:32|64)?(?![A-Za-z0-9])"),
    "generic": re.compile(r"(?i)(?<![A-Za-z0-9])(generic|default)(?![A-Za-z0-9])"),
    "portable": re.compile(r"(?i)(?<![A-Za-z0-9])portable(?![A-Za-z0-9])"),
    "scalar": re.compile(r"(?i)(?<![A-Za-z0-9])scalar(?![A-Za-z0-9])"),
}


@dataclass(frozen=True, slots=True)
class BranchRecord:
    """一条预处理器分支记录（frozen 不可变）。

    四元组 (group, branch, implementation, evidence) 加角色与知识条目 ID：
    group 是条件组实体、branch 是具体分支、implementation 是该分支对应的
    实现实体、role 是架构角色（x86/riscv/generic/fallback/foreign/unknown）。
    """

    group: Entity
    branch: Entity
    implementation: Entity
    evidence: Evidence
    role: str
    knowledge_ids: tuple[str, ...]


@dataclass(slots=True)
class GraphIndex:
    """GraphEntityIndexer 产出的图索引（构建后只读）。

    聚合了各类查询表：文件/实现/宏定义/调用符号/分支等，供 RelationBuilder
    与 IncludeResolver 复用，避免反复线性扫描。
    """

    entities: dict[str, Entity]
    project: Entity
    files_by_id: dict[str, Entity]
    files_by_path: dict[str, Entity]
    implementations_by_file: dict[str, Entity]
    evidence_entities: dict[str, tuple[Entity, ...]]
    definitions_by_name: dict[str, tuple[Entity, ...]]
    definition_by_evidence: dict[str, Entity]
    definition_file: dict[str, str]
    invocation_entities: tuple[Entity, ...]
    symbol_entities: tuple[Entity, ...]
    branches: tuple[BranchRecord, ...]
    deferred_partial: bool = False
    guard_lines: GuardLines | None = None


_INTEGER_WRAPPERS = frozenset(f"{prefix}{bits}_C" for prefix in ("INT", "UINT") for bits in (8, 16, 32, 64))


_GRAPH_KINDS = {
    "macro_definition": "macro_definition", "macro_expansion": "macro_invocation",
    "call_expression": "call_site", "include": "include_site", "enum_declaration": "enum_type",
    "enum_member_declaration": "enum_member", "enum_member_reference": "enum_member_reference",
    "constexpr_condition": "selection_predicate", "selection_condition": "selection_predicate",
    "inline_asm": "asm_site", "declaration_attribute": "attribute_site",
}


def _call_record(eid, header, fallback):
    if header is None:
        return fallback(eid)
    data = header[32:]
    if sha256(data).digest() != header[:32]:
        raise ResourceFailure("scratch-invalid")
    item = decode(data)
    if item.id != eid:
        raise ResourceFailure("scratch-invalid")
    return item


class _CallProjection:
    """只影响磁盘 V2 的图投影。其他消费者仍持有完整的封存证据。"""

    def __init__(self, source, required, macros, reserved, branches, overrides):
        # 实参命中也要求保留外围调用。只展开已命中的参数，无需加载整个附件集合。
        parents = {item.metadata.get("callEvidenceId") for item in source._items(
            kind="macro_argument_token", predicate=lambda key, *_: key in required)}
        self.required = required
        self.parents = parents
        self.macros = macros
        self.overrides = overrides
        self.reserved = reserved
        self.partial = False
        self.protected = {item.subject_id for item in selected_evidence(
            source, "selection_condition", "constexpr_condition")}
        self.anchored = GuardLines(record for record in branches
                                   if record.evidence.id in required or any(
                                       eid in required for eid in record.implementation.properties.get(
                                           "architectureEvidenceIds", ())))
        self.guards = GuardLines(branches)

    def __call__(self, key, kind, token, path, subject, traits, ordering):
        if kind not in _GRAPH_KINDS:
            return False
        if (kind != "call_expression" or token is None or key in self.required or key in self.parents
                or token in self.macros or token in self.overrides or subject in self.protected):
            return True
        if path is not None and path not in self.reserved:
            return False
        # 参数超限时只延迟无守卫的独立调用。完整简单调用可跳过无需求的守卫，
        # 但条件或其架构来源被引用时，检测器需要该分支全部关联。
        if traits & BUDGET_CALL:
            keep = self.guards.contains(ordering)
        elif traits & INTEGER_LITERAL or (traits & SIMPLE_CALL and token not in _INTEGER_WRAPPERS):
            keep = self.anchored.contains(ordering)
        else:
            return True
        if keep:
            return True
        # 即使省掉的 calls 是唯一一条 partial 关系，也不得将阶段升级为 complete。
        self.partial |= path is None
        return False


def _attach(bindings, evidence_id, *entities):
    if isinstance(bindings, Bindings):
        for item in entities:
            bindings.nodes.bind(evidence_id, item)
    else:
        bindings[evidence_id].extend(entities)


class GraphEntityIndexer:
    """把规范化快照归一为图实体：项目、实现、宏、调用点、枚举与分支。

    不变量：不修改输入快照；产出实体全部经 stable_id 生成（同类同名同位置 =>
    同 ID）；分支角色判定只依赖词表与知识库，不做编译器推理。
    """

    __slots__ = ()

    def index(
        self,
        context: ScanContext,
        snapshot: NormalizedSnapshot,
        knowledge: KnowledgeSnapshot,
        *,
        required_calls=None,
    ) -> GraphIndex:
        """构建 GraphIndex。

        参数：context 提供规则包 ID；snapshot 提供实体/证据；knowledge 用于
        分支角色判定。副作用：新建的实体（project/implementation/图实体/分支）
        写入 index.entities。返回的索引为后续关系构建的唯一数据源。
        """
        session = CURRENT.get()
        disk = isinstance(snapshot.evidence, Records) and session is not None
        entities = Nodes(session) if disk else {}
        for item in snapshot.entities:
            entities[item.id] = item
        files_by_id = {item.id: item for item in snapshot.entities if item.kind == "source_file"}
        files_by_path = {item.name: item for item in files_by_id.values()}
        project = Entity(
            stable_id("graph_entity", 1, "project", tuple(sorted(files_by_path)), context.rule_pack_id),
            "project",
            ".",
            properties={"identityVersion": 1, "rulePackId": context.rule_pack_id},
        )
        entities[project.id] = project
        implementations_by_file: dict[str, Entity] = {}
        # 每个源文件配一个 implementation 实体（角色初始 unknown，分支实现再细分）。
        for file_entity in files_by_id.values():
            implementation = Entity(
                stable_id("graph_entity", 1, "implementation", file_entity.name),
                "implementation",
                file_entity.name,
                properties={"identityVersion": 1, "sourceFileId": file_entity.id, "role": "unknown"},
            )
            entities[implementation.id] = implementation
            implementations_by_file[file_entity.id] = implementation

        evidence_entities = entities.links if disk else defaultdict(list)
        definitions_by_name = Definitions(entities) if disk else defaultdict(list)
        definition_by_evidence: dict[str, Entity] = {}
        definition_file: dict[str, str] = {}
        symbol_by_name: dict[str, Entity] = {}
        invocation_entities: list[Entity] = []

        # 先建立分支骨架，规则直接引用守卫或架构来源时保留支撑调用。
        source = snapshot.evidence
        projected = disk and not source.extra and required_calls is not None
        if projected:
            if any(subject not in files_by_id for subject in source.store.subjects(source.generation)):
                raise ValueError("Evidence references an unknown source file Entity")
            entities.batching = True
        overrides = {name for unit in context.compile_contexts for name, _ in unit.defines} if projected else None
        branches = _index_branches(source, entities, evidence_entities, knowledge,
                                   getattr(context, "source_arch", "x86"), files_by_id=files_by_id,
                                   overrides=overrides)
        reserved_files, macro_names = set(), set()
        if required_calls is not None:
            for item in selected_evidence(snapshot.evidence, "macro_definition", "preprocessor_condition",
                                          "preprocessor_branch", "selection_condition", "constexpr_condition"):
                if item.kind == "macro_definition":
                    macro_names.add(item.value)
                elif item.location:
                    reserved_files.add(item.location.start.path)

        projection = _CallProjection(source, required_calls, macro_names, reserved_files, branches, overrides) if projected else None
        records = source._items(predicate=projection, call_header=True) if projected else ordered_evidence(source)
        for evidence in records:
            if evidence.subject_id not in files_by_id:
                # 输入损坏：证据引用了不存在的源文件实体，直接拒绝整个分析。
                raise ValueError("Evidence references an unknown source file Entity")
            if not isinstance(evidence.value, str):
                # 非字符串值的证据（数值等）不参与图实体化。
                continue
            # 证据种类 -> 图实体种类的映射；不在表中的证据种类跳过。
            kind = _GRAPH_KINDS.get(evidence.kind)
            if kind is None:
                continue
            if (not projected and required_calls is not None and kind == "call_site" and evidence.confidence == "high"
                    and evidence.location and evidence.location.start.path not in reserved_files
                    and evidence.value not in macro_names and evidence.id not in required_calls):
                continue
            # 同一证据可挂多个实体（如调用点 + 符号）；ID 由种类/名称/位置/配置决定。
            entity = _entity_from_evidence(kind, evidence.value, evidence)
            entities[entity.id] = entity
            if projected and kind == "call_site":
                data = encode(evidence)
                entities.bind(evidence.id, entity, sha256(data).digest() + data)
            else:
                _attach(evidence_entities, evidence.id, entity)
            if kind == "macro_definition":
                if disk:
                    definitions_by_name.add(evidence, entity)
                else:
                    definitions_by_name[evidence.value].append(entity)
                    definition_by_evidence[evidence.id] = entity
                    definition_file[entity.id] = evidence.subject_id
            elif kind == "macro_invocation" and not disk:
                invocation_entities.append(entity)
            elif kind == "call_site":
                symbol = (_disk_symbol(entities, evidence.value) if disk
                          else symbol_by_name.get(evidence.value))
                if symbol is None:
                    symbol = _symbol_entity(evidence.value)
                    symbol_by_name[evidence.value] = symbol
                    entities[symbol.id] = symbol
                _attach(evidence_entities, evidence.id, symbol)
                if projected and evidence.value in macro_names:
                    invocation = _entity_from_evidence("macro_invocation", evidence.value, evidence)
                    entities[invocation.id] = invocation
                    _attach(evidence_entities, evidence.id, invocation)

        for evidence in selected_evidence(source, "call_expression") if definitions_by_name and not projected else ():
            # 第二遍：调用表达式若名字与某个宏定义同名，补挂宏调用实体，
            # 使"函数调用即宏调用"的路径可以被搜索到。
            if evidence.kind != "call_expression" or not isinstance(evidence.value, str):
                continue
            if evidence.value in definitions_by_name:
                invocation = _entity_from_evidence("macro_invocation", evidence.value, evidence)
                entities[invocation.id] = invocation
                _attach(evidence_entities, evidence.id, invocation)
                if not disk:
                    invocation_entities.append(invocation)

        # 输出统一按 ID 排序去重，保证相同快照产出相同索引。
        if disk:
            entities.index_links()
        return GraphIndex(
            entities=entities,
            project=project,
            files_by_id=files_by_id,
            files_by_path=files_by_path,
            implementations_by_file=implementations_by_file,
            evidence_entities=evidence_entities if disk else {key: tuple(sorted(value, key=lambda item: item.id)) for key, value in evidence_entities.items()},
            definitions_by_name=definitions_by_name if disk else {
                key: tuple(sorted(value, key=lambda item: item.id)) for key, value in definitions_by_name.items()},
            definition_by_evidence=definitions_by_name if disk else definition_by_evidence,
            definition_file=DefinitionFiles(definitions_by_name) if disk else definition_file,
            invocation_entities=GraphRows(entities, "macro_invocation") if disk else tuple(sorted({item.id: item for item in invocation_entities}.values(), key=lambda item: item.id)),
            symbol_entities=GraphRows(entities, "symbol") if disk else tuple(sorted(symbol_by_name.values(), key=lambda item: item.id)),
            branches=branches,
            deferred_partial=projected and projection.partial,
            guard_lines=projection.guards if projected else None,
        )


class IncludeResolver:
    """把 #include 值解析到授权文件清单内的实体（或外部头实体）。

    解析顺序：相对包含文件的父目录 -> 全路径精确匹配 -> 后缀唯一匹配 ->
    按公共目录前缀择优。歧义时返回全部候选并标 partial（ambiguous-include），
    解析不到则创建 external_header 实体并标 unknown。
    """

    __slots__ = ("_index",)

    def __init__(self, index: GraphIndex) -> None:
        self._index = index

    def resolve(self, including_file: Entity, include_value: str) -> tuple[tuple[Entity, ...], str, str | None]:
        """解析一条 include 值。

        返回 (候选实体元组, 状态, 原因)：状态为 complete/partial/unknown，
        原因在非 complete 时给出（unsafe-include-path/ambiguous-include/
        unresolved-include）。副作用：外部头实体写入 index.entities。
        """
        normalized = include_value.replace("\\", "/").strip('<>"')
        include_path = PurePosixPath(normalized)
        if include_path.is_absolute() or ".." in include_path.parts:
            # 绝对路径或含 .. 的 include 不参与项目内解析（安全边界）。
            return (self._external(normalized, "unsafe"),), "unknown", "unsafe-include-path"
        # 先试相对包含文件的父目录，再试按全路径直接命中。
        parent_candidate = (PurePosixPath(including_file.name).parent / include_path).as_posix()
        direct = self._index.files_by_path.get(parent_candidate) or self._index.files_by_path.get(include_path.as_posix())
        if direct is not None:
            return (direct,), "complete", None
        suffix = f"/{include_path.as_posix()}"
        candidates = tuple(
            sorted(
                (item for path, item in self._index.files_by_path.items() if path == include_path.as_posix() or path.endswith(suffix)),
                key=lambda item: item.id,
            )
        )
        if len(candidates) == 1:
            # 后缀匹配唯一命中：视为完整解析。
            return candidates, "complete", None
        if candidates:
            # 多候选：按公共目录前缀打分，唯最近的才算 complete，否则 partial。
            scored = tuple((self._common_prefix(including_file.name, item.name), item) for item in candidates)
            best = max(score for score, _ in scored)
            nearest = tuple(item for score, item in scored if score == best)
            if best > 0 and len(nearest) == 1:
                return nearest, "complete", None
            return candidates, "partial", "ambiguous-include"
        return (self._external(normalized, "external"),), "unknown", "unresolved-include"

    @staticmethod
    def _common_prefix(including: str, candidate: str) -> int:
        """两个路径的公共父目录段数（用于歧义 include 的就近打分）。"""
        left = PurePosixPath(including).parent.parts
        right = PurePosixPath(candidate).parent.parts
        score = 0
        for first, second in zip(left, right):
            if first != second:
                break
            score += 1
        return score

    def _external(self, name: str, resolution: str) -> Entity:
        """创建（或复用）外部头实体；resolution 为 external 或 unsafe。"""
        entity = Entity(
            stable_id("graph_entity", 1, "external_header", name, resolution),
            "external_header",
            name,
            properties={"identityVersion": 1, "resolution": resolution},
        )
        self._index.entities[entity.id] = entity
        return entity


class RelationBuilder:
    """在 GraphIndex 之上构建全部图关系。

    构建顺序（build()）：文件/宏定义 -> include -> 调用与宏调用 -> 宏展开 ->
    分支关系 -> 枚举关系。每个关系都经 _add() 统一去重合并（同键关系并证据），
    部分关系附 Diagnostic。构建完成后只读。
    """

    __slots__ = ("_context", "_snapshot", "_knowledge", "_index", "_relations", "_diagnostics",
                 "_evidence_by_id", "_first_evidence", "_relation_buckets", "_guard_lines",
                 "_knowledge_patterns", "_predicate_evidence", "_enum_conditions", "_enum_dependencies", "_enum_dependency_lines")

    def __init__(
        self,
        context: ScanContext,
        snapshot: NormalizedSnapshot,
        knowledge: KnowledgeSnapshot,
        index: GraphIndex,
        *,
        defer_edges: bool = False,
    ) -> None:
        """初始化各类查询索引（证据/谓词/分支/枚举依赖行号等），不产生关系。"""
        self._context = context
        self._snapshot = snapshot
        self._knowledge = knowledge
        self._index = index
        self._relations = Edges(index.entities.store, deferred=defer_edges) if isinstance(index.entities, Nodes) else {}
        self._diagnostics: list[Diagnostic] = []
        self._evidence_by_id = record_index(snapshot.evidence)
        self._first_evidence = self._evidence_by_id
        self._relation_buckets: dict[tuple, list[str]] = defaultdict(list)
        self._knowledge_patterns = {}
        self._predicate_evidence: dict[str, list[tuple[Entity, Evidence]]] = defaultdict(list)
        conditions = tuple(selected_evidence(snapshot.evidence, "constexpr_condition", "selection_condition"))
        self._enum_conditions = SpanLookup(iter(conditions))
        self._enum_dependencies = defaultdict(list)
        predicates = {item.subject_id for item in conditions}
        subset = snapshot.evidence
        if isinstance(subset, Records):
            subset = (item for subject in predicates for item in snapshot.evidence.subset(subject=subject))
        for item in subset if predicates else ():
            if item.subject_id in predicates and item.location is not None and item.kind in {"call_expression", "type_reference", "include", "inline_asm", "declaration_attribute"}:
                self._enum_dependencies[item.subject_id].append(item)
        self._enum_dependency_lines = {}
        for subject, items in self._enum_dependencies.items():
            items.sort(key=lambda item: item.location.start.line)
            self._enum_dependency_lines[subject] = [item.location.start.line for item in items]
        for item in conditions:
            for entity in index.evidence_entities.get(item.id, ()):
                if entity.kind == "selection_predicate":
                    self._predicate_evidence[entity.id].append((entity, item))
        self._guard_lines = index.guard_lines or GuardLines(index.branches)

    def build(self) -> tuple[tuple[Relation, ...], tuple[Diagnostic, ...]]:
        """构建全部关系；返回 (按 _relation_key 排序的关系元组, 诊断元组)。"""
        self._define_files_and_implementations()
        include_targets = self._includes()
        self._calls_and_macro_invocations(include_targets)
        self._macro_replacements()
        self._branch_relations()
        self._enum_relations()
        if isinstance(self._relations, Edges):
            self._relations.finish_batch(self._insert)
            self._index.entities.seal()
            self._relations.store.flush()
            return self._relations.values(), tuple(self._diagnostics)
        return tuple(sorted(self._relations.values(), key=_relation_key)), tuple(self._diagnostics)

    def _define_files_and_implementations(self) -> None:
        for file_id, implementation in self._index.implementations_by_file.items():
            self._add("defines", file_id, implementation.id, (), "complete")
        definitions = self._index.definition_by_evidence
        if isinstance(definitions, Definitions):
            bindings = definitions.sources()
        else:
            bindings = ((eid, item.id, self._index.definition_file[item.id]) for eid, item in definitions.items())
        for evidence_id, definition_id, file_id in bindings:
            self._add("defines", file_id, definition_id, (evidence_id,), "complete")

    def _includes(self) -> dict[str, set[str]]:
        """解析全部 include 证据并建立 includes 关系；返回 文件ID -> 可见文件ID 集合。

        可见集合供后续宏定义解析使用（宏只有经 include 链可见才可解析）。
        歧义/未解析的 include 记录诊断。
        """
        resolver = IncludeResolver(self._index)
        targets: dict[str, set[str]] = defaultdict(set)
        for evidence in selected_evidence(self._snapshot.evidence, "include"):
            if evidence.kind != "include" or not isinstance(evidence.value, str):
                continue
            including = self._index.files_by_id[evidence.subject_id]
            resolved, status, reason = resolver.resolve(including, evidence.value)
            for target in resolved:
                targets[including.id].add(target.id)
                self._add("includes", including.id, target.id, (evidence.id,), status, reason, known=evidence)
            if reason:
                self._diagnostics.append(relation_diagnostic("graph.include-" + reason, evidence, reason, "includes"))
        return targets

    def _calls_and_macro_invocations(self, include_targets: dict[str, set[str]]) -> None:
        """建立 calls 与 invokes_macro 关系。

        调用点 -> 符号 是无条件的；宏调用 -> 宏定义 须经 _visible_definitions
        判定"该位置可见的宏定义"（同名定义可能有多个，只有经 include 可见的才算）。
        找不到定义的宏调用记 unresolved-macro 诊断。
        """
        # 本轮包含关系固定，仅复用已证明无可见定义的文件和名称组合。
        # 正命中仍按调用位置、编译配置和定义顺序解析。
        namespace = object()
        budget = self._index.entities.store.budget if isinstance(self._index.entities, Nodes) else None
        for eid, evidence, high, attached in self._call_bindings():
            if evidence is not None and (evidence.kind not in {"call_expression", "macro_expansion"}
                                         or not isinstance(evidence.value, str)):
                continue
            symbols = [key for kind, key in attached if kind == "symbol"]
            for call_site in (key for kind, key in attached if kind == "call_site"):
                for symbol in symbols:
                    if evidence is None and high:
                        self._insert("calls", call_site, symbol, (eid,), "complete", {})
                    elif evidence is None:
                        self._insert("calls", call_site, symbol, (eid,), "partial", {"reason": "partial-evidence"})
                    else:
                        self._add("calls", call_site, symbol, (eid,), "complete", known=evidence)
            if evidence is None:
                continue
            invocations = [key for kind, key in attached if kind == "macro_invocation"]
            resolution = self._visible_definitions(evidence, include_targets, budget, namespace)
            definitions = resolution.definitions
            if definitions and not invocations:
                invocation = _entity_from_evidence("macro_invocation", evidence.value, evidence)
                self._index.entities[invocation.id] = invocation
                invocations = [invocation.id]
            status = resolution.status
            reason = resolution.reason
            for invocation in invocations:
                for definition in definitions:
                    self._add("invokes_macro", invocation, definition.id, (evidence.id,), status, reason, known=evidence)
            if invocations and not definitions:
                self._diagnostics.append(relation_diagnostic("graph.unresolved-macro", evidence, "unresolved-macro", "invokes_macro"))

    def _call_bindings(self):
        records = self._snapshot.evidence
        pairs = self._index.evidence_entities
        if isinstance(records, Records) and not records.extra and isinstance(self._index.entities, Nodes):
            for eid, token, high, attached, header in pairs.calls(records, projected=True):
                plain = (token is not None and token not in self._index.definitions_by_name
                         and all(kind != "macro_invocation" for kind, _ in attached))
                yield eid, None if plain else _call_record(eid, header, records.by_id), high, attached
            return
        for evidence in selected_evidence(records, "call_expression", "macro_expansion"):
            attached = (pairs.identities(evidence.id) if isinstance(pairs, Bindings) else
                        tuple((item.kind, item.id) for item in pairs.get(evidence.id, ())))
            if attached:
                yield evidence.id, evidence, False, attached

    def _visible_definitions(self, evidence: Evidence, include_targets: dict[str, set[str]], budget=None, namespace=None):
        """解析证据位置可见的宏定义（委托 MacroDefinitionResolver）。

        可见文件集合 = 所在文件 ∪ 直接 include 的文件；同名定义多于一个时
        由 resolver 决定状态（partial + ambiguous-macro-definition）。
        """
        slot = (namespace, evidence.subject_id, evidence.value)
        if budget and not budget.pressure and slot in budget.cache.entries:
            with budget.cache.borrow(slot, None, 0) as result:
                return result
        definitions = self._index.definitions_by_name.get(str(evidence.value), ())
        visible_files = {evidence.subject_id, *include_targets.get(evidence.subject_id, set())}
        if budget and not budget.pressure and not any(self._index.definition_file.get(d.id) in visible_files
                                                       for d in definitions):
            result = MacroResolution((), "unknown", "unresolved-macro")
            cost = 512 + 4 * (len(evidence.subject_id) + len(evidence.value))
            if cost <= budget.cache.capacity // 32:
                with budget.cache.borrow(slot, lambda: result, cost):
                    pass
            return result
        resolver = MacroDefinitionResolver(
            self._index.definition_file,
            self._evidence_by_id,
        )
        return resolver.resolve(evidence, definitions, visible_files)

    def _macro_replacements(self) -> None:
        """建立宏替换 token 的 expands_to（及必要时 calls）关系。

        只处理 tokenRole=call_candidate 的替换 token：定义 -> 目标定义（同名宏）
        或定义 -> 符号（展开后是普通标识符）。同名多定义或带不支持预处理器语义
        时降为 partial 并记原因。
        """
        for evidence in selected_evidence(self._snapshot.evidence, "macro_replacement_token"):
            if evidence.kind != "macro_replacement_token" or not isinstance(evidence.value, str):
                continue
            if evidence.metadata.get("tokenRole") != "call_candidate":
                continue
            definition_id = evidence.metadata.get("macroDefinitionEvidenceId")
            definitions = self._index.definition_by_evidence
            definition = (definitions.by_evidence(str(definition_id)) if isinstance(definitions, Definitions)
                          else definitions.get(str(definition_id)))
            if definition is None:
                raise ValueError("replacement token references an unknown macro definition")
            unsupported = tuple(evidence.metadata.get("unsupportedSemantics", ()))
            unsupported_reason = "unsupported-preprocessor-semantics" if unsupported else None
            targets = self._index.definitions_by_name.get(evidence.value, ())
            if targets:
                status = "complete" if len(targets) == 1 and not unsupported else "partial"
                reasons = tuple(
                    item
                    for item in ("ambiguous-macro-definition" if len(targets) != 1 else None, unsupported_reason)
                    if item
                )
                reason = ",".join(reasons) or None
                for target in targets:
                    self._add("expands_to", definition.id, target.id, (evidence.id,), status, reason, known=evidence)
                continue
            if isinstance(self._index.entities, Nodes):
                symbol = _disk_symbol(self._index.entities, evidence.value)
            else:
                symbol = _symbol_entity(evidence.value)
                self._index.entities[symbol.id] = symbol
            status = "partial" if unsupported else "complete"
            self._add("expands_to", definition.id, symbol.id, (evidence.id,), status, unsupported_reason, known=evidence)
            self._add("calls", definition.id, symbol.id, (evidence.id,), status, unsupported_reason, known=evidence)

    def _guard_candidates(self):
        bindings = self._index.evidence_entities
        records = self._snapshot.evidence
        if isinstance(bindings, Bindings) and isinstance(records, Records) and not records.extra:
            yield from bindings.guard_candidates(records, self._guard_lines)
            return
        for eid, attached in bindings.items():
            yield eid, (entity.id for entity in attached if entity.kind in {
                "macro_definition", "macro_invocation", "call_site", "include_site", "asm_site", "attribute_site"}), None

    def _branch_relations(self) -> None:
        """建立分支相关的三类关系：成员/定义/守卫 + 嵌套守卫 + x86 替代关系。

        has_branch 把分支挂到条件组；guarded_by 把实现与图实体挂到所在分支
        （嵌套时取最内层再补一层分支->分支守卫）；alternative_to 在同组的
        x86 分支与 riscv/generic/portable/scalar/fallback 分支之间建立。
        """
        by_group: dict[str, list[BranchRecord]] = defaultdict(list)
        guards = SpanLookup(self._index.branches, file_branches=True)
        for record in self._index.branches:
            # 组->分支 成员关系 + 文件->分支实现 定义关系 + 实现->分支 守卫关系。
            by_group[record.group.id].append(record)
            self._add("has_branch", record.group.id, record.branch.id, (record.evidence.id,), "complete", known=record.evidence)
            self._add("defines", record.evidence.subject_id, record.implementation.id, (record.evidence.id,), "complete", known=record.evidence)
            self._add("guarded_by", record.implementation.id, record.branch.id, tuple(sorted({record.evidence.id, *record.implementation.properties.get("architectureEvidenceIds", ())})), "complete")
            local = guards.containing(record.evidence)
            # 嵌套守卫：找包含本分支的其他组分支，取跨度最小者补 分支->分支 边。
            parents = [parent for parent in local if parent.group.id != record.group.id
                       and parent.evidence.location != record.evidence.location
                       and _contains(parent.evidence.location, record.evidence.location)]
            if parents:
                parent = min(parents, key=lambda item: (_span_size(item.evidence.location), item.branch.id))
                self._add("guarded_by", record.branch.id, parent.branch.id,
                          (record.evidence.id, parent.evidence.id), "complete", metadata={"nestedGuard": True})

        for evidence_id, attached, header in self._guard_candidates() if self._guard_lines.spans else ():
            # 非分支证据：挂到包含它的最内层分支（guarded_by），foreign 分支特殊标注。
            evidence = _call_record(evidence_id, header, self._first_evidence.get)
            if evidence is None or evidence.kind in {"preprocessor_condition", "preprocessor_branch"}:
                continue
            local_branches = guards.containing(evidence)
            branch = _innermost_branch(evidence, local_branches)
            if branch is None:
                continue
            for identifier in attached:
                self._add("guarded_by", identifier, branch.branch.id, tuple(sorted({evidence.id, branch.evidence.id, *branch.implementation.properties.get("architectureEvidenceIds", ())})), "complete", metadata={"architectureDisposition": "foreign" if branch.role == "foreign" else "unknown"}, known=evidence)

        alternatives = {"riscv", "generic", "portable", "scalar", "fallback"}
        # 同组内源架构分支 vs 各替代分支：分支级与实现级各建一条 alternative_to。
        source_family = getattr(self._context, "source_arch", "x86")
        for records in by_group.values():
            x86 = [item for item in records if item.role == source_family]
            siblings = [item for item in records if item.role in alternatives]
            for source in x86:
                for target in siblings:
                    self._add(
                        "alternative_to",
                        source.branch.id,
                        target.branch.id,
                        (source.evidence.id, target.evidence.id),
                        "complete",
                        metadata={
                            "sourceRole": source.role,
                            "targetRole": target.role,
                            "knowledgeIds": tuple(sorted(set(source.knowledge_ids + target.knowledge_ids))),
                        },
                    )
                    self._add(
                        "alternative_to",
                        source.implementation.id,
                        target.implementation.id,
                        (source.evidence.id, target.evidence.id),
                        "complete",
                        metadata={
                            "sourceRole": source.role,
                            "targetRole": target.role,
                            "knowledgeIds": tuple(sorted(set(source.knowledge_ids + target.knowledge_ids))),
                        },
                    )

    def _enum_relations(self) -> None:
        for evidence in selected_evidence(self._snapshot.evidence, "enum_declaration",
                                          "enum_member_declaration", "enum_member_reference"):
            attached = self._index.evidence_entities.get(evidence.id, ())
            if evidence.kind == "enum_declaration":
                for entity in attached:
                    if entity.kind == "enum_type":
                        self._add("defines", evidence.subject_id, entity.id, (evidence.id,), _binding_status(evidence))
            elif evidence.kind == "enum_member_declaration":
                member = next((item for item in attached if item.kind == "enum_member"), None)
                declaration_id = evidence.metadata.get("enumDeclarationEvidenceId")
                enum_type = next((item for item in self._index.evidence_entities.get(str(declaration_id), ()) if item.kind == "enum_type"), None)
                if member is not None:
                    self._add("defines", evidence.subject_id, member.id, (evidence.id,), _binding_status(evidence))
                if enum_type is not None and member is not None:
                    self._add("contains", enum_type.id, member.id, (str(declaration_id), evidence.id), _binding_status(evidence))
            elif evidence.kind == "enum_member_reference":
                reference = next((item for item in attached if item.kind == "enum_member_reference"), None)
                if reference is None:
                    continue
                member_ids = tuple(value for value in evidence.metadata.get("enumMemberDeclarationEvidenceIds", ()) if isinstance(value, str))
                status = _binding_status(evidence)
                for member_id in member_ids:
                    member = next((item for item in self._index.evidence_entities.get(member_id, ()) if item.kind == "enum_member"), None)
                    if member is not None:
                        self._add("contains", member.id, reference.id, (member_id, evidence.id), status)
                predicates = [
                    item
                    for candidate in self._enum_conditions.containing(evidence)
                    for item in self._index.evidence_entities.get(candidate.id, ())
                    if item.kind == "selection_predicate"
                ]
                for predicate in predicates:
                    for member_id in member_ids:
                        member = next((item for item in self._index.evidence_entities.get(member_id, ()) if item.kind == "enum_member"), None)
                        if member is not None:
                            condition = next(item for entity, item in self._predicate_evidence[predicate.id] if entity == predicate)
                            relation_status = "unknown" if condition.metadata.get("templateDependent") else status
                            self._add("selects", predicate.id, member.id, (condition.id, evidence.id, member_id), relation_status, metadata={"selectionContext": condition.metadata.get("selectionContext", "unknown"), "templateDependent": bool(condition.metadata.get("templateDependent"))})
                            self._guard_enum_downstream(predicate, condition, evidence, member_id, relation_status)

    def _guard_enum_downstream(self, predicate: Entity, condition: Evidence, reference: Evidence, member_id: str, status: str) -> None:
        end_line = condition.metadata.get("guardEndLine")
        if not isinstance(end_line, int) or condition.location is None:
            return
        start_line = condition.location.end.line
        items = self._enum_dependencies.get(condition.subject_id, ())
        lines = self._enum_dependency_lines.get(condition.subject_id, ())
        for candidate in items[bisect_left(lines, start_line):bisect_right(lines, end_line)]:
            dependency = _family_knowledge_ids(candidate, self._knowledge, self._knowledge_patterns, getattr(self._context, "source_arch", "x86"))
            for entity in self._index.evidence_entities.get(candidate.id, ()):
                if entity.kind not in {"call_site", "symbol", "include_site", "asm_site", "attribute_site"}:
                    continue
                details = {
                    "enumDependency": bool(dependency),
                    "itemKind": "source_x86_dependency" if dependency else "source_dependency",
                    "knowledgeIds": dependency,
                    "selectionContext": condition.metadata.get("selectionContext", "unknown"),
                }
                self._add("guarded_by", entity.id, predicate.id, (member_id, reference.id, condition.id, candidate.id), status, metadata=details)

    def _add(
        self,
        kind: str,
        source_id: str,
        target_id: str,
        evidence_ids: tuple[str, ...],
        status: str,
        reason: str | None = None,
        metadata: dict[str, object] | None = None,
        known: Evidence | None = None,
    ) -> None:
        details = dict(metadata or {})
        reasons = set(filter(None, reason.split(",") if reason else ()))
        referenced_evidence = ((known,) if known is not None and evidence_ids == (known.id,) else
                               (known if known is not None and identifier == known.id else self._evidence_by_id.get(identifier)
                                for identifier in evidence_ids))
        if any(
            item.confidence != "high" and not (
                kind == "guarded_by" and details.get("architectureDisposition") == "foreign"
                and item.metadata.get("structureComplete") is True
            ) for item in referenced_evidence if item is not None
        ):
            status = "partial"
            reasons.add("partial-evidence")
        if reasons:
            details["reason"] = ",".join(sorted(reasons))
        self._insert(kind, source_id, target_id, evidence_ids, status, details)

    def _insert(self, kind, source_id, target_id, evidence_ids, status, details):
        provenance = set(evidence_ids)
        bucket_key = (kind, source_id, target_id, status)
        if isinstance(self._relations, Edges):
            if self._relations.replay_is_dense():
                self._relations.finish_batch(self._insert)
            bucket = self._relations.bucket(*bucket_key)
        else:
            bucket = self._relation_buckets[bucket_key]
        for existing_id in tuple(bucket):
            existing = self._relations[existing_id]
            if (
                existing.kind == kind
                and existing.source_id == source_id
                and existing.target_id == target_id
                and existing.status == status
                and dict(existing.metadata) == details
            ):
                provenance.update(existing.evidence_ids)
                del self._relations[existing.id]
                bucket.remove(existing.id)
        stable_evidence_ids = tuple(sorted(provenance))
        relation_id = stable_id("relation", 1, kind, source_id, target_id, stable_evidence_ids, status, details)
        relation = Relation(
            relation_id,
            kind,
            source_id,
            target_id,
            stable_evidence_ids,
            "high" if status == "complete" else "medium",
            status,
            details,
        )
        self._relations[relation.id] = relation
        if relation.id not in bucket:
            bucket.append(relation.id)


class EvidenceGraphAnalyzer:
    __slots__ = ("_indexer", "_store_factory", "_budgets", "_demand_selector")

    def __init__(
        self,
        indexer: GraphEntityIndexer | None = None,
        store_factory: Callable[[], GraphStore] = NetworkXGraphStore,
        budgets: ProofBudgets = ProofBudgets(),
        demand_selector: Callable | None = None,
    ) -> None:
        self._indexer = indexer or GraphEntityIndexer()
        self._store_factory = store_factory
        self._budgets = budgets
        self._demand_selector = demand_selector

    def analyze(
        self,
        context: ScanContext,
        facts: NormalizedSnapshot,
        knowledge: KnowledgeSnapshot,
    ) -> StageResult[AnalysisSnapshot]:
        try:
            from ..progress import step
            step("analyzer", "entity_index")
            _validate_snapshot(facts)
            demand = None if self._demand_selector is None else self._demand_selector(facts, knowledge)
            if (isinstance(facts.evidence, Records) and demand is not None and type(self._indexer) is GraphEntityIndexer
                    and context.schema_version in {"2.0", "3.0"} and context.source_arch == "x86"):
                index = self._indexer.index(context, facts, knowledge, required_calls=demand)
            else:
                index = self._indexer.index(context, facts, knowledge)
            # 六个建边步骤只消费实体和证据。延迟去重必须在引用校验和证明搜索之前完成。
            step("analyzer", "relations")
            relations, diagnostics = RelationBuilder(context, facts, knowledge, index, defer_edges=True).build()
            _validate_relations(index, facts, relations)
            step("analyzer", "proof_paths")
            session = CURRENT.get()
            if session is not None and self._store_factory is NetworkXGraphStore:
                store = DiskGraph(session, index.entities, relations)
            else:
                store = self._store_factory()
                for entity in sorted(index.entities.values(), key=lambda item: item.id):
                    store.add_entity(entity)
                for relation in relations:
                    store.add_relation(relation)
            disk = isinstance(index.entities, Nodes)
            terminal_ids = index.entities.ids("symbol") if disk else tuple(
                item.id
                for item in index.entities.values()
                if item.kind == "symbol"
            )
            proof_source_ids = (key for kind in ("source_file", "macro_invocation")
                                for key in index.entities.ids(kind)) if disk else tuple(
                item.id
                for item in index.entities.values()
                if item.kind in {"source_file", "macro_invocation"}
            )
            if isinstance(relations, GraphRows):
                # 原始边在证明搜索期间只读，追加派生关系时自动结束这一缓存代次。
                relations.table.read_epoch = object()
            proofs = ProofPathResolver(store, self._budgets).resolve(
                proof_source_ids, terminal_ids, relations, required_evidence_ids=demand,
            )
            relations_by_id = lookup(relations)
            derived = []
            for proof in proofs:
                evidence_ids = tuple(
                    sorted(
                        {
                            evidence_id
                            for relation_id in proof.relation_ids
                            for relation in (relations_by_id.get(relation_id),)
                            if relation is not None
                            for evidence_id in relation.evidence_ids
                        }
                    )
                )
                derived.append(
                    Relation(
                        stable_id("relation", 1, "reachable_from", proof.source_id, proof.target_id, proof.id),
                        "reachable_from",
                        proof.source_id,
                        proof.target_id,
                        evidence_ids,
                        "medium",
                        "unknown",
                        {"reason": "build-selection-deferred", "proofPathId": proof.id},
                    )
                )
            if isinstance(relations, GraphRows):
                for item in derived:
                    relations.table[item.id] = item
                relations.table.seal()
                all_relations = relations
            else:
                all_relations = tuple(sorted({item.id: item for item in (*relations, *derived)}.values(), key=_relation_key))
            snapshot = AnalysisSnapshot(
                relations=all_relations,
                entities=index.entities.values() if disk else tuple(sorted(index.entities.values(), key=lambda item: item.id)),
                proof_paths=proofs,
            )
            partial = index.deferred_partial or diagnostics or any(item.status != "complete" for item in all_relations) or any(
                item.status != "complete" for item in proofs
            )
            return StageResult(
                value=snapshot,
                status=CompletionStatus.PARTIAL if partial else CompletionStatus.COMPLETE,
                diagnostics=diagnostics,
            )
        except (TypeError, ValueError, KeyError) as exc:
            diagnostic = Diagnostic(
                code="graph.invalid-analysis-input",
                stage="analyzer.evidence-graph",
                severity=DiagnosticSeverity.ERROR,
                message=f"Evidence Graph rejected invalid input: {type(exc).__name__}",
                producer="evidence-graph-analyzer",
                details={"reason": str(exc)[:256]},
                affects_exit_code=True,
            )
            return StageResult(value=None, status=CompletionStatus.FAILED, diagnostics=(diagnostic,))


def _entity_from_evidence(kind: str, name: str, evidence: Evidence) -> Entity:
    location = evidence.location
    entity_id = stable_id("graph_entity", 1, kind, name, location, evidence.metadata.get("compilationContextId"))
    return Entity(
        entity_id,
        kind,
        name,
        location,
        {"identityVersion": 1, "sourceEvidenceId": evidence.id},
    )


def _symbol_entity(name: str) -> Entity:
    return Entity(stable_id("graph_entity", 1, "symbol", name), "symbol", name, properties={"identityVersion": 1})


def _disk_symbol(nodes, name):
    """符号身份仅取决于名称。调用位置仍逐条绑定，淘汰后按稳定主键复用。"""
    def intern():
        symbol = _symbol_entity(name)
        row = next(nodes.query(f"SELECT rowid FROM {nodes.name} WHERE id=?", (symbol.id,)), None)
        if row is None:
            nodes[symbol.id] = symbol
            return symbol, nodes._recent[1]
        return symbol, row[0]

    budget = nodes.store.budget
    nodes.store._check_open()
    weight = 2048 + len(name) * 8
    if budget.pressure or weight > budget.cache.capacity // 32:
        symbol, rowid = intern()
    else:
        with budget.cache.borrow((nodes.cache_id, nodes.store.epoch, "symbol", name), intern, weight) as pair:
            symbol, rowid = pair
    nodes._recent = symbol.id, rowid
    return symbol


def _relation_key(relation: Relation) -> tuple[str, str, str, str]:
    return relation.kind, relation.source_id, relation.target_id, relation.id


def _contains(outer: SourceSpan | None, inner: SourceSpan | None) -> bool:
    if outer is None or inner is None or outer.start.path != inner.start.path:
        return False
    outer_start = (outer.start.line, outer.start.column or 1)
    outer_end = (outer.end.line, outer.end.column or 1)
    inner_start = (inner.start.line, inner.start.column or 1)
    inner_end = (inner.end.line, inner.end.column or 1)
    return outer_start <= inner_start and inner_end <= outer_end


def _span_size(span: SourceSpan | None) -> tuple[int, int]:
    if span is None:
        return (10**9, 10**9)
    return span.end.line - span.start.line, (span.end.column or 1) - (span.start.column or 1)


def _index_branches(
    evidence_items: tuple[Evidence, ...],
    entities: dict[str, Entity],
    evidence_entities: dict[str, list[Entity]],
    knowledge: KnowledgeSnapshot,
    architecture_family: str = "x86",
    *, files_by_id=None, overrides=None,
) -> tuple[BranchRecord, ...]:
    files = entities if files_by_id is None else files_by_id
    family = architecture_family.lower()
    # Query indexes live only for this snapshot; preserve order within each bucket.
    by_subject: dict[str, list[Evidence] | GuardIndex] = defaultdict(list)
    groups_by_path: dict[str, list[tuple[Evidence, Entity]]] = defaultdict(list)
    group_counts: dict[str, int] = defaultdict(int)
    candidates = evidence_items
    stored = isinstance(evidence_items, Records)
    if stored:
        kinds = {"macro_definition", "macro_expansion", "preprocessor_condition", "preprocessor_branch"}
        candidates = evidence_items.subset(predicate=lambda key, kind, token, ref: kind in kinds or ref == "undef")
        StoredGuards.build(evidence_items, candidates, overrides)
        from ..spool import RecordIndex
        lookup_guard = RecordIndex(evidence_items)
        candidates = ()
    for evidence in candidates:
        if overrides is not None and evidence.metadata.get("macroUndefName"):
            overrides.add(evidence.metadata["macroUndefName"])
        if evidence.kind in {"macro_definition", "macro_expansion", "preprocessor_condition", "preprocessor_branch"} or evidence.metadata.get("macroUndefName"):
            by_subject[evidence.subject_id].append(evidence)
    # 源族分支知识 + 目标族（riscv）平台宏：目标族供 _branch_role 的
    # 目标族预检消费（"已有 RISC-V 分支"判定），源族按 source_arch 过滤。
    branch_knowledge = replace(knowledge, entries=tuple(
        entry for entry in knowledge.entries
        if (entry.architecture_family.lower() == architecture_family
            and entry.fact_kind in {"architectureAliases", "platformMacros", "targetFeatures"})
        or (entry.architecture_family.lower() == "riscv" and entry.fact_kind == "platformMacros")
    ))
    from functools import lru_cache

    @lru_cache(maxsize=128)
    def guards(subject):
        if stored:
            return StoredGuards(subject, lookup_guard)
        current = by_subject[subject]
        if not isinstance(current, GuardIndex):
            current = by_subject[subject] = GuardIndex(subject, current)
        return current

    roots = [
        item
        for item in selected_evidence(evidence_items, "preprocessor_condition")
        if item.kind == "preprocessor_condition"
        and item.metadata.get("nodeType") in {"preproc_if", "preproc_ifdef", "preproc_ifndef"}
    ]
    records: list[BranchRecord] = []
    for root in roots:
        group = _entity_from_evidence("condition_group", str(root.value), root)
        branch = _entity_from_evidence("branch", f"if:{root.value}", root)
        entities[group.id] = group
        entities[branch.id] = branch
        _attach(evidence_entities, root.id, group, branch)
        role, knowledge_ids = _branch_role(
            str(root.value),
            branch_knowledge,
            fallback=False,
            negated=root.metadata.get("nodeType") == "preproc_ifndef" or bool(root.metadata.get("conditionNegated")) or bool(re.match(r"\s*!", str(root.value))),
            architecture_family=architecture_family,
        )
        foreign_proof = foreign_guard_proof(root, guards(root.subject_id))
        if foreign_proof and role != family:
            role = "foreign"
        implementation = _branch_implementation(files[root.subject_id], branch, role, knowledge_ids, foreign_proof)
        entities[implementation.id] = implementation
        records.append(BranchRecord(group, branch, implementation, root, role, knowledge_ids))
        if root.location is not None:
            groups_by_path[root.location.start.path].append((root, group))
        group_counts[group.id] += 1

    branch_evidence = [
        item
        for item in selected_evidence(evidence_items, "preprocessor_branch", "preprocessor_condition")
        if item.kind == "preprocessor_branch"
        or (
            item.kind == "preprocessor_condition"
            and item.metadata.get("nodeType") == "preproc_elif"
        )
    ]
    intervals = {path: Containment(group) for path, group in groups_by_path.items()}
    for item in branch_evidence:
        local = item.location and intervals.get(item.location.start.path)
        pair = local and local.closest(item.location)
        if not pair:
            continue
        root, group = pair
        ordinal = 1 + group_counts[group.id]
        fallback = item.kind == "preprocessor_branch" and str(item.value) == "else"
        role, knowledge_ids = _branch_role(str(item.value), branch_knowledge, fallback=fallback, architecture_family=architecture_family)
        branch = _entity_from_evidence("branch", f"{ordinal}:{item.value}", item)
        foreign_proof = () if fallback else foreign_guard_proof(item, guards(item.subject_id))
        if foreign_proof and role != family:
            role = "foreign"
        implementation = _branch_implementation(files[item.subject_id], branch, role, knowledge_ids, foreign_proof)
        entities[branch.id] = branch
        entities[implementation.id] = implementation
        _attach(evidence_entities, item.id, branch)
        records.append(BranchRecord(group, branch, implementation, item, role, knowledge_ids))
        group_counts[group.id] += 1
    return tuple(sorted(records, key=lambda item: (item.group.id, item.evidence.location.start.line if item.evidence.location else 0, item.branch.id)))


def _branch_role(
    value: str,
    knowledge: KnowledgeSnapshot,
    *,
    fallback: bool,
    negated: bool = False,
    architecture_family: str = "x86",
) -> tuple[str, tuple[str, ...]]:
    family = architecture_family.lower()
    if fallback:
        return "fallback", ()
    condition = re.sub(r"/\*.*?\*/|//[^\r\n]*", " ", value, flags=re.DOTALL)
    # 目标族预检：条件串命中 riscv 目标宏词表（__riscv*）即判为 riscv 分支并携带
    # 知识条目 ID。必须先于 _ROLE_PATTERNS 词形正则（"__riscv_xlen" 内的 "riscv"
    # 子串会被词形路径截胡且不带知识 ID）；negated 时返回 unknown（"未定义
    # __riscv"不构成"已移植"证据，五态纪律）。
    target_role, target_ids = _target_family_role(condition, knowledge)
    if target_role is not None:
        return ("unknown", ()) if negated else (target_role, target_ids)
    for role, pattern in _ROLE_PATTERNS.items():
        if pattern.search(condition):
            return ("unknown", ()) if negated else (role, ())
    matched = []
    lowered = condition.lower()
    for entry in knowledge.entries:
        if entry.architecture_family.lower() != family:
            continue
        if entry.fact_kind not in {"architectureAliases", "platformMacros", "targetFeatures"}:
            continue
        token = entry.canonical_value.lower()
        if token and token in lowered and re.search(rf"(?<![A-Za-z0-9_]){re.escape(token)}(?![A-Za-z0-9_])", lowered):
            matched.append(entry.id)
    family_hint = _family_hint_pattern(family)
    if matched or family_hint.search(condition):
        tokens = {entry.canonical_value.casefold() for entry in knowledge.entries if entry.id in matched}
        necessary = required_foreign(condition, lambda name: (name,) if name.casefold() in tokens or family_hint.search(name) else ())
        return ("unknown" if negated or not necessary else family), tuple(sorted(set(matched)))
    return "unknown", ()


def _target_family_role(
    condition: str,
    knowledge: KnowledgeSnapshot,
) -> tuple[str | None, tuple[str, ...]]:
    """目标族（riscv）角色预检：命中目标宏词表返回 ("riscv", 知识条目 ID)，否则 (None, ())。

    只消费 architecture_family=="riscv" 的 platformMacros 条目（collected-v1
    目标语料）；词边界正则与源族匹配一致。命中即"已有 RISC-V 分支"，
    不做 required_foreign 复核——目标宏（如 __riscv_xlen）不会被同一条件内
    的其他 token 削弱。
    """
    matched: list[str] = []
    lowered = condition.lower()
    for entry in knowledge.entries:
        if entry.architecture_family.lower() != "riscv":
            continue
        if entry.fact_kind != "platformMacros":
            continue
        token = entry.canonical_value.lower()
        if token and token in lowered and re.search(rf"(?<![A-Za-z0-9_]){re.escape(token)}(?![A-Za-z0-9_])", lowered):
            matched.append(entry.id)
    if not matched:
        return None, ()
    return "riscv", tuple(sorted(set(matched)))


# 源架构族的启发式词元正则：无知识库命中时兜底判定分支属于源架构。
_FAMILY_HINT_PATTERNS = {
    "x86": re.compile(r"(?i)(?<![A-Za-z0-9])(?:x86(?:_64)?|i[3-6]86|sse|avx)(?![A-Za-z0-9])"),
    "arm64": re.compile(r"(?i)(?<![A-Za-z0-9])(?:aarch64|arm64|armv[4-9][a-z]?|__arm(?:__[a-z0-9_]*)?)(?![A-Za-z0-9])"),
}


def _family_hint_pattern(family: str) -> re.Pattern[str]:
    return _FAMILY_HINT_PATTERNS.get(family, _FAMILY_HINT_PATTERNS["x86"])


def _branch_implementation(
    source_file: Entity,
    branch: Entity,
    role: str,
    knowledge_ids: tuple[str, ...],
    architecture_evidence_ids: tuple[str, ...] = (),
) -> Entity:
    return Entity(
        stable_id("graph_entity", 1, "branch_implementation", source_file.id, branch.id),
        "implementation",
        f"{source_file.name}#{branch.name}",
        branch.location,
        {
            "identityVersion": 1,
            "sourceFileId": source_file.id,
            "branchId": branch.id,
            "role": role,
            "knowledgeIds": knowledge_ids,
            "architectureEvidenceIds": architecture_evidence_ids,
        },
    )


def _innermost_branch(evidence: Evidence, branches: tuple[BranchRecord, ...]) -> BranchRecord | None:
    candidates = [item for item in branches if _contains(item.evidence.location, evidence.location)]
    return min(candidates, key=lambda item: _span_size(item.evidence.location), default=None)


def _binding_status(evidence: Evidence) -> str:
    value = evidence.metadata.get("bindingStatus", "unknown")
    return value if value in {"complete", "partial", "ambiguous", "unknown"} else "unknown"


def _family_knowledge_ids(
    evidence: Evidence,
    knowledge: KnowledgeSnapshot,
    patterns: dict | None = None,
    architecture_family: str = "x86",
) -> tuple[str, ...]:
    if not isinstance(evidence.value, str):
        return ()
    kinds = {
        "call_expression": {"intrinsics", "builtins", "cpuPlatformApis"},
        "type_reference": {"vectorTypes"},
        "include": {"headers"},
        "inline_asm": {"assemblyInstructions", "registerNames"},
        "declaration_attribute": {"targetFeatures", "architectureAliases"},
    }.get(evidence.kind, set())
    lowered = evidence.value.casefold()
    family = architecture_family.casefold()
    cache = patterns if patterns is not None else {}
    cache_key = f"{family}:{evidence.kind}"
    if cache_key not in cache:
        # 原边界只认 ASCII 标识符字符。普通词条一次分词后查字典，带标点的词条仍按原式匹配。
        words, special = defaultdict(list), []
        for entry in knowledge.entries:
            if entry.architecture_family.casefold() != family or entry.fact_kind not in kinds:
                continue
            token = entry.canonical_value.casefold()
            if re.fullmatch(r"[a-z0-9_]+", token):
                words[token].append(entry.id)
            else:
                special.append((entry.id, re.compile(rf"(?<![A-Za-z0-9_]){re.escape(token)}(?![A-Za-z0-9_])")))
        cache[cache_key] = words, special
    words, special = cache[cache_key]
    matches = {identifier for identifier, pattern in special if pattern.search(lowered)}
    for word in re.finditer(r"[a-z0-9_]+", lowered):
        matches.update(words.get(word[0], ()))
    return tuple(sorted(matches))


def _validate_snapshot(snapshot: NormalizedSnapshot) -> None:
    entity_ids = {item.id for item in snapshot.entities}
    evidence_ids = record_index(snapshot.evidence).keys()
    evidence = snapshot.evidence
    if isinstance(evidence, Records) and not evidence.extra:
        subjects = evidence.store.subjects(evidence.generation)
    else:
        subjects = (item.subject_id for item in evidence)
    if any(subject not in entity_ids for subject in subjects):
        raise ValueError("Evidence references an unknown Entity")
    if not valid_links(snapshot, entity_ids, evidence_ids):
        raise ValueError("NormalizedFact references unknown Entity or Evidence")


def _validate_relations(index: GraphIndex, snapshot: NormalizedSnapshot, relations: tuple[Relation, ...]) -> None:
    entity_ids = index.entities
    if isinstance(relations,GraphRows):
        from ..graph.catalog import valid_edges
        if not valid_edges(relations,entity_ids,snapshot.evidence):
            raise ValueError("Relation references an unknown Entity or Evidence")
        return
    evidence_ids = record_index(snapshot.evidence).keys()
    for relation in relations:
        if relation.source_id not in entity_ids or relation.target_id not in entity_ids:
            raise ValueError("Relation references an unknown Entity")
        if any(eid not in evidence_ids for eid in relation.evidence_ids):
            raise ValueError("Relation references unknown Evidence")
