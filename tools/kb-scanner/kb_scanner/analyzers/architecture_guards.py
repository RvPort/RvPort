"""Conservative necessary ARM conditions, not an instruction vocabulary.

Compiler platform selectors are syntax attribution only. Unknown expressions,
negation, redefinition and missing macro provenance never prove exclusion.
"""
# 架构守卫判定：只识别"必要的 ARM 条件"，而非指令词表。
# 位于 analyzer 阶段，服务于跨架构守卫证明：判断某个预处理条件是否
# 保守地依赖于 ARM 平台宏。编译器平台选择宏只做语法归属，不做语义执行；
# 未知表达式、取反、宏重定义、溯源缺失一律不得证明"排除"。
from __future__ import annotations

import re
from bisect import bisect_right

ARM_SELECTORS = frozenset({'__aarch64__', '__arm__', '_M_ARM', '_M_ARM64'})
# 已知的 ARM 平台选择宏（frozen，不可变集合）。


def required_foreign(expression: str, resolve=lambda name: ()) -> tuple[str, ...]:
    """解析条件表达式，返回其依赖的"外架构（ARM）宏"名集合。

    算法：先剥离注释与续行符、去掉最外层括号；再按 || / && 拆分——
    || 分支只要有一个分支无证明则整体无证明（保守），&& 则合并各分支证明；
    最后匹配 defined(X)/defined X/裸标识符三种原子形式。
    原子是 ARM_SELECTORS 中的宏直接返回；否则交给 resolve 回调
    （通常由调用方提供，用于沿宏定义链追溯）进一步判定。
    无法解析时返回空元组（视为无证明）。
    """
    text = re.sub(r'/\*.*?\*/|//[^\r\n]*', ' ', expression, flags=re.S).replace('\\\n', ' ').strip()
    while text.startswith('(') and _matching_end(text) == len(text) - 1:
        text = text[1:-1].strip()
    for operator in ('||', '&&'):
        pieces = _split(text, operator)
        if len(pieces) > 1:
            proofs = [required_foreign(piece, resolve) for piece in pieces]
            if operator == '||' and not all(proofs):
                return ()
            return tuple(sorted({item for proof in proofs for item in proof}))
    atom = re.fullmatch(r'(?:defined\s*\(\s*([A-Za-z_]\w*)\s*\)|defined\s+([A-Za-z_]\w*)|([A-Za-z_]\w*))', text)
    if atom is None:
        return ()
    name = next(value for value in atom.groups() if value is not None)
    return (name,) if name in ARM_SELECTORS else resolve(name)


def _matching_end(text: str) -> int:
    """返回首个与位置 0 的 '(' 配对的 ')' 下标；不配对返回 -1。"""
    depth = 0
    for index, char in enumerate(text):
        depth += (char == '(') - (char == ')')
        if depth == 0:
            return index
    return -1


def _split(text: str, operator: str) -> list[str]:
    """在深度为 0 处按指定运算符（|| 或 &&）切分表达式，忽略括号内的出现。"""
    depth, start = 0, 0
    result = []
    for index, char in enumerate(text):
        depth += (char == '(') - (char == ')')
        if depth == 0 and text.startswith(operator, index):
            result.append(text[start:index])
            start = index + len(operator)
    return [*result, text[start:]]


class Containment:
    """起点二分，前缀最大终点剪枝。跨度相同仍按输入顺序选取。"""

    def __init__(self, pairs):
        self.rows = sorted((self.point(item.location.start), i, item, value)
                           for i, (item, value) in enumerate(pairs))
        self.ends = []
        latest = ()
        for _, _, item, _ in self.rows:
            latest = max(latest, self.point(item.location.end))
            self.ends.append(latest)

    @staticmethod
    def point(location):
        return location.line, location.column or 1

    def closest(self, span, exclude=None):
        i = bisect_right(self.rows, (self.point(span.start), len(self.rows))) - 1
        end = self.point(span.end)
        best = result = None
        while i >= 0 and self.ends[i] >= end:
            _, order, item, value = self.rows[i]
            outer = item.location
            if item.id != exclude and self.point(outer.end) >= end:
                rank = (outer.end.line - outer.start.line,
                        (outer.end.column or 1) - (outer.start.column or 1), order)
                if best is None or rank < best:
                    best, result = rank, (item, value)
            i -= 1
        return result


class GuardIndex:
    """本文件的歧义定义和 undef 只需存在性，保留唯一的定义位置。"""

    def __init__(self, subject, items):
        self.subject = subject
        self.definitions = {}
        self.undefined = set()
        self.ambiguous = self.overridden = False
        conditions = []
        for item in items:
            if item.subject_id != subject or not item.location:
                continue
            name = item.metadata.get("macroUndefName")
            if name in ARM_SELECTORS:
                self.overridden = True
            if item.kind == "macro_definition":
                if item.value in ARM_SELECTORS:
                    self.overridden = True
                self.definitions[item.value] = None if item.value in self.definitions else item
            elif item.kind == "macro_expansion":
                if name:
                    self.undefined.add(name)
                elif item.value == "#undef":
                    self.ambiguous = True
            elif item.kind in {"preprocessor_condition", "preprocessor_branch"}:
                conditions.append((item, None))
        self.parents = Containment(conditions)

    def definition(self, name):
        return None if self.ambiguous or name in self.undefined else self.definitions.get(name)

    def closest(self, definition, exclude):
        return self.parents.closest(definition.location, exclude)


class StoredGuards(GuardIndex):
    """按封存记录分区，SQL 只保存判定需要的键和区间，正文按需回读。"""

    @staticmethod
    def build(records, candidates, overrides):
        from ..intermediate import database_errors
        store = records.store
        with database_errors():
            db = store.db
            db.execute("DROP TABLE IF EXISTS guard_rows")
            db.execute("CREATE TABLE guard_rows(subject, name, key, line, col, last, tail)")
            for item in candidates:
                name = item.metadata.get("macroUndefName")
                if overrides is not None and name:
                    overrides.add(name)
                if not item.location:
                    continue
                if name in ARM_SELECTORS or item.kind == "macro_definition" and item.value in ARM_SELECTORS:
                    tag = "!"
                elif item.kind == "macro_definition":
                    tag = "=" + str(item.value)
                elif item.kind == "macro_expansion" and (name or item.value == "#undef"):
                    tag = "-" + (name or "")
                elif item.kind in {"preprocessor_condition", "preprocessor_branch"}:
                    tag = "?"
                else:
                    continue
                store._account(256 + len(tag) * 4)
                db.execute("INSERT INTO guard_rows VALUES(?,?,?,?,?,?,?)",
                           (item.subject_id, tag, item.id, *Containment.point(item.location.start),
                            *Containment.point(item.location.end)))
            store.flush()
            db.execute("CREATE INDEX guard_key ON guard_rows(subject, name, line, col)")

    def __init__(self, subject, records):
        from ..spool import RecordIndex, Records
        self.records = RecordIndex(records) if isinstance(records, Records) else records
        self.subject = subject
        self.overridden = bool(self._query("name='!' LIMIT 1"))

    def _query(self, clause, *args):
        from ..intermediate import database_errors
        with database_errors():
            return self.records.records.store.db.execute(
                "SELECT key FROM guard_rows WHERE subject=? AND " + clause,
                (self.subject, *args)).fetchall()

    def definition(self, name):
        rows = self._query("name IN ('-',?,?) LIMIT 2", "-" + name, "=" + name)
        if len(rows) == 1:
            item = self.records[rows[0][0]]
            if item.kind == "macro_definition" and item.value == name:
                return item
        return None

    def closest(self, definition, exclude):
        span = definition.location
        rows = self._query("name='?' AND (line,col)<=(?,?) AND (last,tail)>=(?,?) AND key<>? "
                           "ORDER BY last-line, tail-col, rowid LIMIT 1",
                           *Containment.point(span.start), *Containment.point(span.end), exclude)
        return (self.records[rows[0][0]], None) if rows else None


def foreign_guard_proof(condition, evidence_items, seen=frozenset()) -> tuple[str, ...]:
    """Return defining Evidence IDs for a same-file, unambiguous selector.

Definitions under else/elif, forward definitions, undef and cycles are rejected.
No project preprocessing or expression execution is performed.
"""
    # 给定一条预处理条件证据，返回能证明它依赖 ARM 宏的"定义类证据 ID"集合。
    # 只接受同文件、无歧义的选择器：else/elif 分支下的定义、前向定义、
    # #undef、环状引用一律拒绝；不执行任何项目预处理或表达式求值。
    # seen 记录递归路径以防环，深度超过 8 层即放弃。
    if condition.id in seen or len(seen) >= 8 or condition.location is None:
        return ()
    if condition.metadata.get('nodeType') == 'preproc_ifndef' or condition.metadata.get('conditionNegated'):
        return ()
    index = (evidence_items if isinstance(evidence_items, GuardIndex)
             else GuardIndex(condition.subject_id, evidence_items))
    if index.overridden or index.subject != condition.subject_id:
        return ()
    provenance = {condition.id}

    def resolve(name):
        # 宏名追溯回调：检查同文件内该宏是否被 #undef；要求恰好一处
        # 位置在条件之前的定义，且该定义被一个 if（非 else/elif）守卫包裹，
        # 再递归证明外层守卫，逐步收集 provenance 证据。
        definition = index.definition(name)
        if definition is None:
            return ()
        if definition.location.start.line >= condition.location.start.line:
            return ()
        match = index.closest(definition, condition.id)
        if not match:
            return ()
        parent, _ = match
        if parent.kind == 'preprocessor_branch' or parent.metadata.get('nodeType') == 'preproc_elif':
            return ()
        proof = foreign_guard_proof(parent, index, seen | {condition.id})
        if proof:
            provenance.update((*proof, definition.id))
        return proof

    return tuple(sorted(provenance)) if required_foreign(str(condition.value), resolve) else ()
