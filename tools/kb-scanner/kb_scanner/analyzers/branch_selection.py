"""将有序宏会话的守卫结果绑定到引用实例，不推测编译器预定义宏。"""
from ..graph import catalog as graph_catalog
from ..core.metadata import freeze_shared_metadata
from ..spool import record_index, build_partition
from collections import defaultdict
from dataclasses import replace
from pathlib import PurePosixPath

from ..core import Entity, Relation, ProofPath, Diagnostic, DiagnosticSeverity, stable_id
from ..normalization.build_effects import validate_effects
from .macro_session import MacroSession
from .macro_state import MacroState
from .architecture_constraints import ConstraintEnvironment, ARCHES, VERSION
from ..normalization.known_headers import VERSION as HEADER_VERSION, STANDARD_HEADERS


REFERENCES = frozenset({'call_expression', 'type_reference', 'inline_asm', 'macro_expansion', 'preprocessor_condition'})


def bind_branch_selection(facts, snapshot, *, limit=100000, target_arch='unknown', source_root=None):
    """每个 TU/构建使用点独立回放；不完整使用点也参与合流，防止选择性排除。"""
    files = {e.name: e for e in facts.entities if e.kind == 'source_file'}
    evidence = record_index(facts.evidence)
    if not any(e.kind in REFERENCES and e.location for e in facts.evidence):
        return snapshot, ()
    recipes, arguments = defaultdict(list), {}
    build = build_partition(facts.evidence)
    for item in build:
        data = item.metadata.get('sourceChain', {})
        if data.get('role') == 'recipe':
            parent = PurePosixPath(data.get('workingDirectory', str(PurePosixPath(item.location.start.path).parent)))
            recipes[(parent / data['source']).as_posix() if data.get('source') else None].append(item)
        elif data.get('role') == 'argument':
            arguments[data['key'], data['recipeLine'], data['order'], data.get('useId')] = item
    invalid = validate_effects(build)
    entities, relations, proofs, diagnostics = {}, {}, {}, []
    seen, visited = {}, set()
    session = MacroSession(facts.evidence, files, source_root=source_root)
    exhausted = False
    occurrences = 0

    def node(item, scope, terminal=False):
        # 条件的分支节点与其自身候选使用点分开，避免 condition -> condition 自环。
        identity = (scope, 'condition-use') if terminal and item.kind == 'preprocessor_condition' else (scope,)
        identifier = stable_id('branch-occurrence', item.id, *identity)
        entities[identifier] = Entity(identifier, 'source_occurrence', str(item.value), item.location,
                                      {'sourceEvidenceId': item.id, 'configuration': scope})
        return identifier

    def run(source, recipe=None):
        nonlocal exhausted
        # 同一 CMake 配置可为两个 target 使用相反宏；配置名不能代替使用点身份。
        config = str(recipe.metadata.get('configuration', recipe.id)) if recipe else 'source:' + source.name
        if recipe and len((*recipes.get(source.name, ()), *recipes.get(None, ()))) > 1:
            config += ':use:' + recipe.id
        scope = stable_id('branch-context', source.id, recipe.id if recipe else config, target_arch)
        env = ConstraintEnvironment() if target_arch in ARCHES - {'other'} else {}
        if isinstance(env, ConstraintEnvironment) and recipe and not recipe.metadata['sourceChain']['proven']:
            env.opaque = True
        session.include_directories = ()
        if recipe and recipe.metadata['sourceChain'].get('includeDirectories'):
            session.include_directories = tuple(d['path'] for d in recipe.metadata['sourceChain']['includeDirectories']) if recipe.metadata['sourceChain']['proven'] else (None,)
        session.project_macros = session.supplied_project_macros(source) if not recipe or recipe.metadata['sourceChain']['proven'] else ()
        if isinstance(env, ConstraintEnvironment):
            # 无证据 ID：这是已提供输入范围的初始边界，不是伪造的 #undef。
            env.update(dict.fromkeys(session.project_macros, MacroState(False, None, '')))
        if recipe and recipe.metadata['sourceChain']['proven']:
            for value in recipe.metadata['sourceChain']['arguments']:
                argument = arguments.get((value['key'], recipe.location.start.line, value['order'], value.get('useId')))
                if argument is not None:
                    env[value['macro']] = MacroState(value['operation'] == '-D' if argument.id not in invalid else None,
                                                   value['value'], argument.id)
                else:
                    env[value['macro']] = MacroState(None, None, '')
        session.events = session.visits = 0
        session.reasons, session.processed, session.invalidations = set(), set(), {}
        session.header_records = {}
        scope_revision, input_scope = -1, None

        def observe(item, active, guards, trail, reasons):
            nonlocal exhausted, occurrences, scope_revision, input_scope
            if exhausted or item.kind not in REFERENCES or not item.location:
                return
            if occurrences >= limit:
                exhausted = True
                return
            occurrences += 1
            architecture_excluded = bool(guards) and active is not False and target_arch not in session.observed_arches and target_arch in ARCHES - {'other'}
            if architecture_excluded:
                active = False
                condition_ids = tuple(sorted(session.observed_origins))
                last, evaluation = guards[-1]
                guards = (*guards[:-1], (last, replace(evaluation,
                    evidence_ids=tuple(sorted({*evaluation.evidence_ids, *condition_ids})))))
            count, excluded = seen.get(item.id, (0, True))
            seen[item.id] = count + 1, excluded and active is False and bool(guards)
            if not guards:
                return
            # 同一头文件的重复包含保留独立访问身份，不能以最后一次访问覆盖前次。
            occurrence = stable_id(scope, trail, session.visits, item.id)
            # 同一翻译单元在两次头文件更新之间可共享深冻结的输入范围。
            if scope_revision != session.header_revision:
                input_scope = freeze_shared_metadata({
                    'policyVersion': HEADER_VERSION, 'mode': 'supplied-project-inputs',
                    'projectMacros': session.project_macros,
                    'headers': tuple(session.header_records[key] for key in sorted(session.header_records)),
                    'description': '结论限定于已提供的源码及适用构建输入；不假定编译器宏或特性支持。',
                    'description_en': 'The conclusion is scoped to supplied source and applicable build inputs; compiler macros and feature support are not assumed.',
                })
                scope_revision = session.header_revision
            ordered = []
            for guard, evaluation in guards:
                for eid in evaluation.evidence_ids:
                    if eid in evidence:
                        origin = evidence[eid]
                        left, right = node(origin, scope), node(guard, scope)
                        if left != right:
                            rid = stable_id('branch-origin', left, right)
                            relations[rid] = Relation(rid, 'defines', left, right, (eid, guard.id), 'high', 'complete',
                                                       {'configuration': config})
                if guard.id not in {g.id for g in ordered}:
                    ordered.append(guard)
            ordered.append(item)
            state = 'inactive' if active is False else 'selected' if active is True else 'unknown'
            path = []
            for index, (left_item, right_item) in enumerate(zip(ordered, ordered[1:])):
                is_terminal = index == len(ordered) - 2
                left, right = node(left_item, scope), node(right_item, scope, is_terminal)
                rid = stable_id('branch-selection', left, right, occurrence, state)
                metadata = {'configuration': config, 'branchSelection': {
                    'occurrence': occurrence, 'evidenceId': item.id, 'translationUnit': source.name,
                    'scope': scope, 'active': active, 'terminal': is_terminal,
                    'targetArchitecture': target_arch,
                    'reasonCodes': reasons if active is None else (),
                    'inputScope': input_scope,
                    **({'architectureConstraint': {'policyVersion': VERSION,
                        'targetArchitecture': target_arch, 'allowedArchitectures': tuple(sorted(session.observed_arches)),
                        'conditionEvidenceIds': condition_ids,
                        'description': '目标架构与源码必要条件不相容；未判断编译器宏定义或特性支持。',
                        'description_en': 'The target architecture conflicts with necessary source conditions; compiler macros and feature support were not assumed.'}}
                       if architecture_excluded else {}),
                }}
                relations[rid] = Relation(rid, 'selects', left, right, (left_item.id, right_item.id),
                                           'high' if active is not None else 'medium', state, metadata)
                path.append(rid)
            pid = stable_id('branch-proof', occurrence, tuple(path))
            proofs[pid] = ProofPath(pid, node(ordered[0], scope), node(item, scope, True), tuple(path),
                                    'complete' if active is not None else 'unknown',
                                    None if active is not None else 'branch-condition-unknown', len(path) + 1, False)
            exhausted |= len(relations) + len(proofs) > limit

        session.observe = observe
        session.run(source, env, lambda *args: None)
        if isinstance(env, ConstraintEnvironment):
            for reason, (used, budget) in sorted(env.diagnostics.items()):
                session.reasons.add(reason)
                diagnostics.append(Diagnostic('branch-selection.' + reason, 'analysis.build-selection', DiagnosticSeverity.WARNING,
                    '架构约束未闭合 / Architecture constraints are incomplete', producer='branch-selection',
                    details={'translationUnit': source.name, 'configuration': config, 'used': used, 'limit': budget}))
        visited.update(session.processed)
        if session.reasons:
            diagnostics.append(Diagnostic('branch-selection.input-gap', 'analysis.build-selection', DiagnosticSeverity.WARNING,
                '分支输入存在缺口 / Branch inputs contain gaps', producer='branch-selection',
                details={'translationUnit': source.name, 'configuration': config, 'reasonCodes': tuple(sorted(session.reasons))}))
        for item, reason in session.invalidations.values():
            diagnostics.append(Diagnostic('branch-selection.' + reason, 'analysis.build-selection', DiagnosticSeverity.WARNING,
                '宏输入在此失效 / Macro inputs invalidated here', producer='branch-selection', location=item.location.start,
                details={'evidenceId': item.id, 'reasonCode': 'missing_input', 'macroReason': reason,
                         'translationUnit': source.name, 'configuration': config}))
        exhausted |= any('budget' in reason for reason in session.reasons)

    for name, source in sorted(files.items()):
        applicable = (*recipes.get(name, ()), *recipes.get(None, ()))
        if applicable:
            for recipe in sorted(applicable, key=lambda e: e.id):
                run(source, recipe)
        elif PurePosixPath(name).suffix.lower() not in {'.h', '.hh', '.hpp', '.hxx', '.inc'} and PurePosixPath(name).name not in STANDARD_HEADERS:
            run(source)
        if exhausted:
            break
    if not exhausted:
        for source in sorted(files.values(), key=lambda e: e.name):
            if source.id not in visited:
                run(source)
            if exhausted:
                break
    if exhausted:
        # 未遍历的配置可能活动；不能发布已遍历子集的排除证明。
        diagnostic = Diagnostic('branch-selection.budget', 'analysis.build-selection', DiagnosticSeverity.WARNING,
            '分支证明预算耗尽 / Branch proof budget exhausted', producer='branch-selection',
            details={'limit': limit, 'relations': len(relations), 'proofs': len(proofs)})
        return snapshot, (*diagnostics, diagnostic)
    for rid, relation in tuple(relations.items()):
        data = relation.metadata.get('branchSelection')
        if data and data['terminal']:
            count, all_excluded = seen[data['evidenceId']]
            relations[rid] = replace(relation, metadata={**relation.metadata,
                'branchSelection': {**data, 'allExcluded': all_excluded, 'instances': count}})
    return replace(snapshot, entities=graph_catalog.extend(snapshot.entities, entities),
                   relations=graph_catalog.extend(snapshot.relations, relations),
                   proof_paths=(*snapshot.proof_paths, *sorted(proofs.values(), key=lambda p:p.id))), tuple(diagnostics)
