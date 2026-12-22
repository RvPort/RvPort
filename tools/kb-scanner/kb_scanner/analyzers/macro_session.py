"""One translation-unit/configuration state walk over immutable frontend records."""
# 宏会话（macro session）：对单个翻译单元/配置做一次预处理状态遍历。
# 输入是 frontend 阶段产出的不可变 Evidence 记录；本模块按 include 链
# 展开文件、按 #if/#elif/#else 分支合并宏环境，并通过回调把每条证据的
# 活跃性（active）与求值结果交给调用方。不执行任何输入代码。
from collections import defaultdict
from ..spool import Attachments, Records, event_order as order
from pathlib import Path, PurePosixPath
import posixpath

from .macro_state import MacroState, Evaluation, evaluate, join, join_states
from .architecture_constraints import ConstraintEnvironment, ARCHES, possible
from ..normalization.known_headers import header_kind, project_owned, scope_record


def condition_text(item):
    text = str(item.value)
    kind = item.metadata.get('nodeType')
    if kind in {'preproc_ifdef', 'preproc_ifndef'}:
        text = f'defined({text})'
        if kind == 'preproc_ifndef' or item.metadata.get('conditionNegated'):
            text = '!' + text
    return text


def condition(item, environment):
    """把预处理条件证据转成可求值文本并求值。

    ifdef/ifndef 分别改写为 defined(X)/!defined(X)（含 conditionNegated
    取反标记）；结构不完整（structureComplete=False）时强制返回
    partial-condition-structure 的 Evaluation，不做猜测。
    """
    result = evaluate(condition_text(item), environment)
    if item.metadata.get('structureComplete') is False:
        return Evaluation(None, result.evidence_ids, result.names, 'partial-condition-structure')
    return result


def conjunction(left, right):
    """三值逻辑与：任一为 False 得 False，任一为 None（未知）得 None，
    否则 True。用于分支可行性与守卫条件的外层合并。"""
    return False if left is False or right is False else None if left is None or right is None else True


class _ValueEnvironment(dict):
    """构建绑定与测试内容只需普通值。每个条件组仅合并分支写过的名字。"""
    changed = None

    def copy(self):
        result = _ValueEnvironment(self)
        if self.changed is not None:
            result.changed = self.changed.copy()
        return result

    def fork(self):
        result = _ValueEnvironment(self)
        result.changed = set()
        return result

    def define(self, name, state):
        self[name] = state
        if self.changed is not None:
            self.changed.add(name)

    def converge(self, outcomes):
        # 未知 include 或超限使整份环境失效，不能按局部写集处理。
        if any(arm.changed is None for arm in outcomes):
            return _ValueEnvironment(join(outcomes))
        result = self.copy()
        if len(outcomes) == 1:
            arm = outcomes[0]
            for name in sorted(arm.changed):
                result.define(name, arm.get(name))
        else:
            for name in sorted(set().union(*(arm.changed for arm in outcomes))):
                result.define(name, join_states([arm.get(name) for arm in outcomes]))
        return result


class MacroSession:
    """预处理状态遍历器：按文件顺序回放宏定义/条件/include 事件。

    构造时把证据按 subject（文件）分组并排序，重复出现的文件以
    tree_sitter_baseline 解析结果为准（非基线记录仅在该文件无基线时保留）。
    不变式：只读输入证据；遍历受三类预算约束（event_limit 事件数、
    include_depth 包含深度、include_limit 访问文件数），超限通过
    invalidate 把所有宏状态降为未知并记录原因，绝不虚构状态。
    """
    def __init__(self, evidence, files, *, event_limit=100000, include_depth=16, include_limit=128, branch_depth=32, observe=None, source_root=None):
        """evidence: 全量证据；files: 文件名 → 实体映射，用于解析 include。"""
        self.files = files
        self._scope = object()
        self.source_root = Path(source_root).resolve() if source_root is not None else None
        self.header_records = {}
        self.header_revision = 0
        self.project_macros = ()
        self.include_blocked = False
        self.observe = observe
        self.branch_depth = branch_depth
        self.event_limit, self.include_depth, self.include_limit = event_limit, include_depth, include_limit
        self.events, self.visits, self.reasons = 0, 0, set()
        self.invalidations = {}
        self.processed = set()
        self.include_directories = ()
        self.observed_arches, self.observed_origins = ARCHES, ()
        if isinstance(evidence, Records):
            self.by_subject = evidence
            self.overlay_subjects = evidence.event_overlays()
            self.replacements = Attachments(evidence, "macro_replacement_token")
            return
        self.by_subject, self.replacements = defaultdict(list), defaultdict(list)
        baseline = {item.subject_id for item in evidence if item.parse_mode == 'tree_sitter_baseline'}
        for item in evidence:
            if item.kind == 'macro_replacement_token':
                self.replacements[item.metadata.get('macroDefinitionEvidenceId')].append(item)
            if item.location and (item.subject_id not in baseline or item.parse_mode == 'tree_sitter_baseline'):
                if item.kind in {'preprocessor_condition', 'preprocessor_branch', 'macro_definition', 'include', 'call_expression', 'macro_expansion', 'type_reference', 'inline_asm'}:
                    self.by_subject[item.subject_id].append(item)
        for items in self.by_subject.values():
            items.sort(key=lambda item: (order(item), item.id))
        for items in self.replacements.values():
            items.sort(key=lambda item: item.metadata.get('ordinal', 0))

    def _events(self, subject, *, project_only=False):
        if not isinstance(self.by_subject, Records):
            return self.by_subject[subject]
        if subject not in self.overlay_subjects:
            return self.by_subject.event_sequence(subject, project_only)
        # 一个文件内的基线优先级取决于全部记录，包括没有位置的证据。
        events, baseline = [], False
        for item in self.by_subject.macro_events(subject, project_only):
            if item.parse_mode == "tree_sitter_baseline" and not baseline:
                events.clear()
                baseline = True
            if baseline and item.parse_mode != "tree_sitter_baseline":
                continue
            if item.location and item.kind in {"preprocessor_condition", "preprocessor_branch",
                    "macro_definition", "include", "call_expression", "macro_expansion",
                    "type_reference", "inline_asm"}:
                events.append(item)
        events.sort(key=lambda item: (order(item), item.id))
        return events

    def invalidate(self, environment, reason, evidence=None):
        """把环境中所有宏状态降为未知（defined/value 置 None，保留溯源）
        并记录原因；返回降级后的新环境，原环境不被修改。"""
        self.reasons.add(reason)
        if evidence is not None:
            self.invalidations[evidence.id] = (evidence, reason)
        unknown = MacroState(None, None, '')
        values = {name: MacroState(None, None, state.evidence_id, state.origins)
                  if state.evidence_id or state.origins else unknown for name, state in environment.items()}
        return environment.invalidate(values) if isinstance(environment, ConstraintEnvironment) else _ValueEnvironment(values)

    def _structure(self, key, load, weight):
        """按会话隔离不可变的文件结构，不缓存任何宏值判断或活动性。"""
        if not isinstance(self.by_subject, Records):
            return load()
        store = self.by_subject.store
        store._check(self.by_subject.generation)
        budget = store.budget
        slot = (self._scope, self.by_subject.generation, *key)
        if not budget.pressure and slot in budget.cache.entries:
            with budget.cache.borrow(slot, None, 0) as value:
                return value
        value = load()
        size = weight(value)
        if not budget.pressure and size + 512 <= budget.cache.capacity // 32:
            with budget.cache.borrow(slot, lambda: value, size) as cached:
                return cached
        return value

    def _definition(self, item, kind):
        def load():
            tokens = self.replacements.get(item.id, ())
            supported = item.metadata.get('structureComplete') is not False and not any(
                t.metadata.get('unsupportedSemantics') for t in tokens)
            value = ' '.join(str(token.value) for token in tokens) if supported else None
            return MacroState(not bool(item.metadata.get('macroUndefName')) if supported else None,
                              value, item.id,
                              function_like=bool(item.metadata.get('functionLike') or kind == 'preproc_function_def'))
        return self._structure(('definition', item.id), load, lambda state: 640 + 4 * len(state.value or ''))

    def _arms(self, items, item, index, last):
        def load():
            region = item.metadata.get('preprocessorRegion', {})
            end = region.get('groupEnd', (item.location.end.line + 1) * 1000000)
            finish, alternatives = index, []
            while finish < last:
                candidate = items[finish]
                if order(candidate) >= end:
                    break
                other = candidate.metadata.get('preprocessorRegion', {})
                if region and other.get('groupStart') == region.get('groupStart'):
                    alternatives.append(finish)
                finish += 1
            return finish, tuple(alternatives)
        return self._structure(('arms', item.id, index, last), load, lambda pair: 384 + 40 * len(pair[1]))

    def notify(self, item, active, guards, trail, env):
        if self.observe is not None:
            self.observed_arches = env.region if isinstance(env, ConstraintEnvironment) else ARCHES
            self.observed_origins = env.origins if isinstance(env, ConstraintEnvironment) else ()
            self.observe(item, active, guards, trail, tuple(sorted(self.reasons)))

    def resolve_include(self, file, path):
        """仅在已收集项目文件内按顺序查找；未知搜索项不得被跳过。"""
        self.include_blocked = True
        quoted = path.startswith('"') and path.endswith('"')
        angled = path.startswith('<') and path.endswith('>')
        if not (quoted or angled):
            return None
        relative = path[1:-1]
        if not relative or PurePosixPath(relative).is_absolute() or '\\' in relative or ':' in relative:
            return None
        roots = ((str(PurePosixPath(file.name).parent),) if quoted else ()) + self.include_directories
        for root in roots[:64]:
            if root is None or PurePosixPath(root).is_absolute() or '\\' in root or ':' in root:
                return None
            target = posixpath.normpath(str(PurePosixPath(root) / relative))
            if target == '..' or target.startswith('../'):
                return None
            if self.source_root is not None:
                candidate = self.source_root / target
                try:
                    candidate.resolve().relative_to(self.source_root)
                    if candidate.exists():
                        with candidate.open('rb') as stream:
                            stream.read(1)
                        if target not in self.files:
                            return None  # 同名项目文件存在但未纳入 parser，不能当成标准头。
                    elif target in self.files:
                        return None  # 已收集文件消失，输入不再闭合。
                except (OSError, ValueError):
                    return None
            if target in self.files:
                self.include_blocked = False
                return self.files[target]
        self.include_blocked = len(roots) > 64
        return None

    def supplied_project_macros(self, source):
        """仅收集当前 TU 可搜索到的项目来源，预算不足不建立缺省边界。"""
        pending, visited, names = [source], set(), set()
        while pending:
            file = pending.pop()
            if file.id in visited:
                continue
            visited.add(file.id)
            if len(visited) > self.include_limit:
                return ()
            for item in self._events(file.id, project_only=True):
                name = item.metadata.get('macroUndefName') or (str(item.value) if item.kind == 'macro_definition' else None)
                if name and project_owned(name):
                    names.add(name)
                if item.kind == 'include':
                    included = self.resolve_include(file, self.include_path(item))
                    if included is not None:
                        pending.append(included)
        return tuple(sorted(names))

    @staticmethod
    def include_path(item):
        path = item.metadata.get('includeSpelling', str(item.value))
        return '"' + path + '"' if 'includeSpelling' not in item.metadata and not path.startswith(('"', '<')) else path

    def run(self, file, environment, callback, *, active=True, trail=(), guards=()):
        """从 file 开始按序回放预处理事件；返回遍历结束时的宏环境。

        callback(item, environment, active, evaluation) 在每个活跃事件处
        被调用；include 环（trail 中重复出现）、深度或访问数超限时整环境
        降级。inactive 分支中的事件仍以 active=False 回调（保序），
        但不真正执行其中的 define/include。trail 记录 include 路径防环。
        """
        if not trail:
            # 文件结构可以复用，头文件覆盖记录及其预算只能属于本次 TU。
            self.header_records = {}
            self.header_revision = 0
            self.invalidations = {}
        self.processed.add(file.id)
        if not isinstance(environment, (ConstraintEnvironment, _ValueEnvironment)):
            environment = _ValueEnvironment(environment)
        self.visits += 1
        if len(trail) >= self.include_depth or file.id in trail or self.visits > self.include_limit:
            return self.invalidate(environment, 'macro-include-cycle-or-budget')
        trail = (*trail, file.id)
        items = self._events(file.id)

        def sequence(first, last, env, outer, guard_path):
            """回放 items[first:last) 区间：处理条件组分支合并与普通事件。

            条件组：先据 preprocessorRegion 定位 #if/#elif/#else 各分支的
            边界；对每个分支求条件可行性（三值），可行分支用副本环境递归
            回放；不可行分支内的事件仅以 active=False 回调不执行。
            各分支出口环境经 join() 合并（分歧宏降为未知）。
            """
            if len(guard_path) > self.branch_depth:
                return self.invalidate(env, 'macro-branch-budget')
            index = first
            while index < last:
                item = items[index]
                index += 1
                self.events += 1
                if self.events > self.event_limit:
                    return self.invalidate(env, 'macro-event-budget')
                kind = item.metadata.get('nodeType')
                if item.kind == 'preprocessor_condition' and kind not in {'preproc_call', 'preproc_elif'}:
                    finish, alternatives = self._arms(items, item, index, last)
                    starts = [index - 1, *alternatives]
                    outcomes, remaining, previous = [], True, []
                    remaining_arches = ARCHES
                    # remaining 累积"前面分支都不可行"的三值判断：
                    # else 分支（is_else）视为恒真，普通分支求条件值。
                    for arm, stop in zip(starts, [*alternatives, finish]):
                        branch = items[arm]
                        is_else = branch.kind == 'preprocessor_branch'
                        result = Evaluation(1) if is_else else condition(branch, env)
                        arm_env = env
                        if isinstance(env, ConstraintEnvironment):
                            if is_else or result.truth is not None:
                                yes, no = (ARCHES, frozenset()) if result.truth else (frozenset(), ARCHES)
                                constraint_origins = ()
                            elif branch.metadata.get('structureComplete') is False:
                                yes, no, constraint_origins = ARCHES, ARCHES, ()
                            else:
                                (yes, no), constraint_origins = possible(condition_text(branch), env, compact=True)
                            arm_env = env.fork(remaining_arches & yes, branch.id)
                            if constraint_origins:
                                arm_env.origins = env.index.snapshot(arm_env.origins.bits | constraint_origins.bits)
                            remaining_arches &= no
                        feasible = conjunction(remaining, result.truth)
                        current_guards = (*guard_path, *previous, (branch, result))
                        # 条件自身也是候选事实；使用该分支的约束域，不借用分支内部引用。
                        self.notify(branch, conjunction(outer, feasible), current_guards, trail, arm_env)
                        callback(branch, env, conjunction(outer, feasible), result)
                        if feasible is not False:
                            if arm_env is env:
                                arm_env = env.fork()
                            outcomes.append(sequence(arm + 1, stop, arm_env, conjunction(outer, feasible), current_guards))
                        else:
                            # Preserve occurrence activity without executing any inactive define/include.
                            for inactive in items[arm+1:stop]:
                                self.events += 1
                                if self.events > self.event_limit:
                                    return self.invalidate(env, 'macro-event-budget')
                                if inactive.kind == 'call_expression':
                                    callback(inactive, env, False, None)
                                self.notify(inactive, False, current_guards, trail, arm_env)
                        remaining = conjunction(remaining, None if result.truth is None else not result.truth)
                        previous.append((branch, result))
                    if remaining is not False:
                        outcomes.append(env.fork(remaining_arches, item.id) if isinstance(env, ConstraintEnvironment) else env.fork())
                    env = env.converge(outcomes)
                    index = finish
                    continue
                self.notify(item, outer, guard_path, trail, env)
                if item.metadata.get('unsupportedMacroStateDirective'):
                    env = self.invalidate(env, 'unsupported-macro-state-directive', item)
                elif item.kind == 'preprocessor_branch' or kind == 'preproc_elif':
                    env = self.invalidate(env, 'unbound-preprocessor-alternative', item)
                elif item.kind == 'macro_definition' or item.metadata.get('macroUndefName'):
                    # 宏定义/#undef：结构完整且替换 token 语义受支持时记录
                    # 布尔值与展开文本；否则 defined=None（未知），不猜测。
                    name = item.metadata.get('macroUndefName') or str(item.value)
                    env.define(name, self._definition(item, kind))
                elif item.kind == 'include':
                    path = self.include_path(item)
                    included = self.resolve_include(file, path)
                    kind = 'project' if included is not None else 'unknown' if self.include_blocked else header_kind(path[1:-1])
                    name = path[1:-1] if path.startswith(('"', '<')) and path.endswith(('"', '>')) else path
                    self.header_records[item.id] = scope_record(item, kind, name)
                    if self.include_blocked:
                        self.header_records[item.id]['projectSearch'] = 'incomplete'
                    self.header_revision += 1
                    if len(self.header_records) > 128:
                        return self.invalidate(env, 'macro-header-scope-budget', item)
                    if kind == 'unknown':
                        env = self.invalidate(env, 'macro-include-unresolved', item)
                    elif included is not None:
                        callback(item, env, outer, None)
                        env = self.run(included, env, callback, active=outer, trail=trail, guards=guard_path)
                else:
                    callback(item, env, outer, None)
            return env

        if active is False:
            return environment.copy()
        result = sequence(0, len(items), environment.copy(), active, guards)
        return result.flush() if isinstance(result, ConstraintEnvironment) and len(trail) == 1 else result
