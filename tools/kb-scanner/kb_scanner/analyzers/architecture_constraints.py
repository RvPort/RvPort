"""有界必要架构条件；不为编译器宏赋值，也不证明工具链能力。"""
from dataclasses import dataclass
from .macro_state import MacroState, _TOKEN, integer, join_states

ARCHES = frozenset(('x86', 'x86_64', 'arm64', 'riscv32', 'riscv64', 'other'))
IDENTITIES = {
    '__x86_64__': frozenset(('x86_64',)), '__amd64__': frozenset(('x86_64',)),
    '_M_X64': frozenset(('x86_64',)), '__i386__': frozenset(('x86',)),
    '_M_IX86': frozenset(('x86',)), '__aarch64__': frozenset(('arm64',)),
    '_M_ARM64': frozenset(('arm64',)), '__riscv': frozenset(('riscv32', 'riscv64')),
    '__riscv__': frozenset(('riscv32', 'riscv64')),
}
VERSION = 'architecture-constraints-v1'
UNKNOWN = (ARCHES, ARCHES)


class _OriginIndex:
    """只在一个翻译单元及其分支中共享编号。新编号追加，不改变已有来源。"""
    def __init__(self):
        self.ids = {}
        self.names = []
        self.snapshots = {}

    def encode(self, origins):
        if isinstance(origins, _OriginMask) and origins.index is self:
            return origins.bits
        bits = 0
        for origin in origins:
            if origin not in self.ids:
                self.ids[origin] = len(self.names)
                self.names.append(origin)
            bits |= 1 << self.ids[origin]
        return bits

    def snapshot(self, bits):
        # 来源很少或编号分散时保留紧凑元组，避免一个很高的置位占用整个位图。
        if bits in self.snapshots:
            return self.snapshots[bits]
        mask = _OriginMask(self, bits)
        count = bits.bit_count()
        if count <= 4 or bits.bit_length() > 64 * count:
            mask = tuple(sorted(mask))
        # 稀疏高位不应通过字典键重新常驻。快照只在本 TU 内共享。
        if bits.bit_length() <= 4096:
            if len(self.snapshots) == 256:
                self.snapshots.clear()
            self.snapshots[bits] = mask
        return mask


@dataclass(frozen=True, slots=True)
class _OriginMask:
    """合并期间只做位运算，求值使用证据时才还原 ID。"""
    index: _OriginIndex
    bits: int

    def __iter__(self):
        remaining = self.bits
        while remaining:
            bit = remaining & -remaining
            yield self.index.names[bit.bit_length() - 1]
            remaining ^= bit


class ConstraintEnvironment(dict):
    """普通宏状态之外保存当前路径的必要条件；未知 include 独立污染来源。"""
    def __init__(self, values=(), *, region=ARCHES, origins=(), opaque=False, diagnostics=None, index=None):
        super().__init__(values)
        self.index = index if index is not None else _OriginIndex()
        self.region, self.origins, self.opaque = region, origins, opaque
        self.diagnostics = diagnostics if diagnostics is not None else {}
        # 只在宏回放的分支内部使用。每次汇合共享一条来源增量，
        # 写过的宏从对应偏移开始回放，不能带入写入前的路径。
        self.pending = ()
        self.positions = {}
        self.changed = None

    def copy(self):
        result = ConstraintEnvironment(self, region=self.region, origins=self.origins,
                                       opaque=self.opaque, diagnostics=self.diagnostics, index=self.index)
        result.pending = self.pending
        result.positions = self.positions.copy()
        result.changed = self.changed.copy() if self.changed is not None else None
        return result

    def define(self, name, state):
        self[name] = state
        self.positions[name] = len(self.pending)
        if self.changed is not None:
            self.changed.add(name)

    def resolved(self, name):
        state = self.get(name)
        start = self.positions.get(name, 0)
        if state is None or start == len(self.pending):
            return state
        bits = 0
        for delta in self.pending[start:]:
            bits |= delta
        return self._project(state, bits)

    def _project(self, state, bits):
        # 所有延迟的合流都覆盖完整架构域，因此来源取并集即可。
        # 将这些新增守卫一次投影到原有的每个来源，保留原顺序。
        alternatives = []
        for region, source in state.alternatives or ((ARCHES, state),):
            mask = self.index.encode(source.constraint_origins) | bits
            origins = self.index.snapshot(mask)
            projected = source
            if source.alternatives or source.constraint_origins != origins:
                projected = MacroState(source.defined, source.value, source.evidence_id, source.origins,
                                       source.function_like, (), origins)
            alternatives.append((region, projected))
        return _with_alternatives(state, tuple(alternatives))

    def flush(self):
        if self.pending:
            suffix = [0] * (len(self.pending) + 1)
            for i in reversed(range(len(self.pending))):
                suffix[i] = suffix[i + 1] | self.pending[i]
            for name in self:
                start = self.positions.get(name, 0)
                if start < len(self.pending):
                    self[name] = self._project(self[name], suffix[start])
            self.pending = ()
            self.positions.clear()
            self.changed = None
        return self

    def fork(self, region, origin):
        result = self.copy()
        result.changed = set()
        result.region &= region
        result.origins = _OriginMask(self.index, self.index.encode(self.origins) | self.index.encode((origin,)))
        return result

    def invalidate(self, values):
        return ConstraintEnvironment(values, region=self.region, origins=self.origins,
                                     opaque=True, diagnostics=self.diagnostics, index=self.index)

    def converge(self, arms):
        """仅延迟无架构裁剪的共同增量。失效、架构域变化和长历史走完整合流。"""
        if len(self.pending) >= 256 or any(a.region != ARCHES or a.changed is None for a in arms):
            return merge([a.flush() for a in arms])
        writes = set().union(*(a.changed for a in arms))
        parts = []
        bits = 0
        for arm in arms:
            bits |= self.index.encode(arm.origins)
            for delta in arm.pending[len(self.pending):]:
                bits |= delta
            parts.append(ConstraintEnvironment(
                {k: arm.resolved(k) for k in writes if k in arm},
                origins=arm.origins, index=self.index, diagnostics=self.diagnostics))
        changes = merge(parts)
        result = self.copy()
        result.origins = changes.origins
        result.pending = (*self.pending, bits)
        for name, state in changes.items():
            result.define(name, state)
        return result


def _with_alternatives(state, alternatives):
    if state.alternatives == alternatives:
        return state
    return MacroState(state.defined, state.value, state.evidence_id, state.origins,
                      state.function_like, alternatives, state.constraint_origins)


def merge(environments, values=None, *, limit=64):
    """把分支可见来源保留到使用点；缺失来源是未知，不是 undef。"""
    first = environments[0]
    result = ConstraintEnvironment(index=first.index, diagnostics=first.diagnostics)
    result.region = frozenset().union(*(env.region for env in environments))
    shared = first.index.encode(first.origins)
    for env in environments[1:]:
        shared &= first.index.encode(env.origins)
    result.origins = _OriginMask(first.index, shared)
    result.opaque = any(env.opaque for env in environments)
    # 相同分支环境共享冻结值。仅在去除旧约束或合并新来源时复制宏状态。
    missing = MacroState(None, None, '')
    index = result.index
    paths = [(i, env.region, index.encode(env.origins)) for i, env in enumerate(environments) if env.region]
    empty = frozenset(), 0
    # 本次合并内，上下文固定，输入由 environments 持有。即使各臂取值
    # 不同，只要两个名字对应的有序状态完全相同，就能共用合并结果。
    common = {}
    names = values if values is not None else sorted(set().union(*environments))
    for name in names:
        states = [env.get(name) for env in environments]
        signature = tuple(map(id, states)) if values is None and len(states) <= 8 else None
        if signature in common:
            result[name] = common[signature]
            continue
        state = join_states(states) if values is None else values[name]
        if (paths and limit > 0 and not state.alternatives
                and all(states[i] is state for i, _, _ in paths)):
            # 架构域仍按全部可达臂取并集，不能仅检查分支是否写过这个宏。
            bits = index.encode(state.constraint_origins)
            for _, _, origins in paths:
                bits |= origins
            mask = index.snapshot(bits) if bits else ()
            source = state if mask == state.constraint_origins else MacroState(
                state.defined, state.value, state.evidence_id, state.origins, state.function_like, (), mask)
            output = _with_alternatives(state, ((result.region, source),))
            if signature is not None and len(common) < 1024:
                common[signature] = output
            result[name] = output
            continue
        alternatives = {}
        for i, path_region, origins in paths:
            current = states[i] or missing
            for region, source in current.alternatives or ((ARCHES, current),):
                allowed = region & path_region
                if allowed:
                    key = (source.defined, source.value, source.evidence_id, source.origins, source.function_like)
                    old_region, old_origins = alternatives.get(key, empty)
                    alternatives[key] = (old_region | allowed, old_origins | index.encode(source.constraint_origins) | origins)
        if len(alternatives) > limit:
            result.diagnostics['architecture-alternative-budget'] = (len(alternatives), limit)
            output = MacroState(None, None, state.evidence_id, state.origins)
        else:
            if len(paths) == 1 and not state.alternatives and not state.constraint_origins and not paths[0][2] and states[paths[0][0]] is state:
                merged = ((paths[0][1], state),)
            else:
                merged = tuple((region, MacroState(*key, (), index.snapshot(bits) if bits else ()))
                               for key, (region, bits) in alternatives.items())
            output = _with_alternatives(state, merged)
        if signature is not None and len(common) < 1024:
            common[signature] = output
        result[name] = output
    return result


def possible(text, environment, *, node_limit=4096, compact=False):
    """返回为真/为假的可能架构上界；任一集合包含目标都不意味着实际可达。"""
    visited, origins, consumed = set(), 0, 0
    ledger = environment.index

    def record(state):
        nonlocal origins
        origins |= ledger.encode(state.evidence_ids) | ledger.encode(state.constraint_origins)

    def value(name, defined, depth):
        nonlocal consumed
        consumed += 1
        if consumed > node_limit:
            raise ValueError('architecture-formula-budget')
        state = environment.resolved(name)
        if state is None:
            return (IDENTITIES[name], ARCHES) if name in IDENTITIES and not environment.opaque else UNKNOWN
        record(state)
        if state.alternatives:
            yes, no = frozenset(), frozenset()
            for region, source in state.alternatives:
                a, b = state_value(source, defined, depth)
                yes |= a & region
                no |= b & region
            return yes, no
        return state_value(state, defined, depth)

    def state_value(state, defined, depth):
        record(state)
        if state.defined is None:
            return UNKNOWN
        if not state.defined:
            return frozenset(), ARCHES
        if defined:
            return ARCHES, frozenset()
        if state.value is None or state.function_like or state.value in visited:
            return UNKNOWN
        visited.add(state.value)
        try:
            return parse(state.value, depth + 1)
        finally:
            visited.remove(state.value)

    def parse(source, depth):
        nonlocal consumed
        if depth > 32:
            environment.diagnostics['architecture-depth-budget'] = (depth, 32)
            raise ValueError('architecture-depth-budget')
        tokens, offset = [], 0
        source = source.strip()
        while offset < len(source):
            match = _TOKEN.match(source, offset)
            if match is None:
                raise ValueError('architecture-expression-unsupported')
            consumed += 1
            if consumed > node_limit:
                raise ValueError('architecture-formula-budget')
            tokens.append(match[1])
            offset = match.end()
        index = 0

        def expression(minimum=0):
            nonlocal index
            token = tokens[index]
            index += 1
            if token == '!':
                yes, no = expression(3)
                left = no, yes
            elif token == '(':
                left = expression()
                if tokens[index] != ')':
                    raise ValueError('architecture-expression-unsupported')
                index += 1
            elif token == 'defined':
                wrapped = tokens[index] == '('
                index += int(wrapped)
                name = tokens[index]
                index += 1
                if not name.isidentifier():
                    raise ValueError('architecture-expression-unsupported')
                if wrapped:
                    if tokens[index] != ')':
                        raise ValueError('architecture-expression-unsupported')
                    index += 1
                left = value(name, True, depth)
            elif token.isidentifier():
                left = value(token, False, depth)
            else:
                number = integer(token)
                left = (ARCHES, frozenset()) if number else (frozenset(), ARCHES)
            precedence = {'||':1, '&&':2}
            while index < len(tokens) and precedence.get(tokens[index], -1) >= minimum:
                operator = tokens[index]
                index += 1
                right = expression(precedence[operator] + 1)
                left = (left[0] & right[0], left[1] | right[1]) if operator == '&&' else (
                    left[0] | right[0], left[1] & right[1])
            return left

        result = expression()
        if index != len(tokens):
            raise ValueError('architecture-expression-unsupported')
        return result

    try:
        result = parse(text, 0)
    except (ValueError, IndexError, RecursionError) as exc:
        reason = str(exc) if str(exc) in ('architecture-formula-budget','architecture-depth-budget') else 'architecture-expression-unsupported'
        if reason != 'architecture-depth-budget':
            environment.diagnostics[reason] = (consumed, node_limit)
        result = UNKNOWN
    mask = _OriginMask(ledger, origins)
    return result, mask if compact else tuple(sorted(mask))
