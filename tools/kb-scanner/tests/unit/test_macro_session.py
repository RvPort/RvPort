from dataclasses import replace
import unittest

from kb_scanner.core import Entity, stable_id
from kb_scanner.analyzers.macro_session import MacroSession, condition, conjunction
from kb_scanner.analyzers.macro_state import MacroState, evaluate
from tests.unit.test_build_macro_binding import ev


def event(name, kind, value, line, **metadata):
    return ev(name, kind, value, line, sourceOrder=line*10, **metadata)


def definition(name, value, line, **metadata):
    return (event(name + str(line), 'macro_definition', name, line, **metadata),
            event('token' + str(line), 'macro_replacement_token', value, line,
                  macroDefinitionEvidenceId=name + str(line), ordinal=0))


def branch(name, kind, value, line, start=10, end=70):
    return event(name, 'preprocessor_branch' if kind == 'preproc_else' else 'preprocessor_condition', value, line,
                 nodeType=kind, preprocessorRegion={'groupStart': start, 'groupEnd': end})


class MacroSessionTests(unittest.TestCase):
    def test_header_scope_budget_is_local_to_each_root_but_shared_with_includes(self):
        main = Entity(stable_id('cpp'), 'source_file', 'x.cpp')
        header = Entity(stable_id('header'), 'source_file', 'h.h')
        include = event('inc', 'include', 'h.h', 1)
        nested = event('nested', 'include', '<stddef.h>', 1, subject='header')
        session = MacroSession((include, nested), {main.name: main, header.name: header})
        session.header_records = dict.fromkeys(range(128))
        session.invalidations = {'old': None}
        session.run(main, {}, lambda *args: None)
        self.assertEqual({include.id, nested.id}, set(session.header_records))
        self.assertNotIn('macro-header-scope-budget', session.reasons)
        self.assertEqual({}, session.invalidations)
        session.run(header, {}, lambda *args: None)
        self.assertEqual({nested.id}, set(session.header_records))

    def test_cached_structure_keeps_configuration_and_generation_separate(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from kb_scanner.intermediate import IntermediateStore
        from kb_scanner.spool import Records, put
        from tests.unit.test_memory_bounded import budget
        source = Entity(stable_id('cpp'), 'source_file', 'x.cpp')
        store = self.enterContext(IntermediateStore(Path(self.enterContext(TemporaryDirectory())), budget()))

        def make_session(value):
            with store.write() as gen:
                for item in (branch('guard', 'preproc_if', 'X', 1), *definition('A', value, 2),
                             branch('else', 'preproc_else', 'else', 4), *definition('A', '0', 5),
                             event('use', 'call_expression', 'A', 8)):
                    put(store, gen, item)
            return MacroSession(Records(store, gen, False), {source.name: source})

        def run(session, value):
            return session.run(source, {'X': MacroState(True, value, 'flag')}, lambda *args: None)['A'].value

        session = make_session('1')
        self.assertEqual('1', run(session, '1'))
        self.assertEqual('0', run(session, '0'))
        hits = store.budget.cache.hits
        self.assertEqual('1', run(session, '1'))
        self.assertGreaterEqual(store.budget.cache.hits - hits, 2)
        self.assertEqual('2', run(make_session('2'), '1'))
        store.budget.cache.trim()
        self.assertEqual('1', run(session, '1'))
        store.budget.pressure = True
        self.assertEqual('bypass', session._structure(('key',), lambda: 'bypass', lambda _: 1))
        store.budget.pressure = False
        self.assertEqual('large', session._structure(('key',), lambda: 'large', lambda _: 1 << 30))
        self.assertEqual('fresh', session._structure(('key',), lambda: 'fresh', lambda _: 1))

    def test_unknown_header_invalidates_unchanged_macros_within_nested_branch(self):
        items = (branch('if', 'preproc_if', 'FLAG', 1),
                 event('missing', 'include', '<thirdparty_unknown.h>', 2))
        result, _, session = self.run_session(items, {'X': MacroState(True, '1', 'original')})
        self.assertIsNone(result['X'].defined)
        self.assertEqual(('original',), result['X'].evidence_ids)
        self.assertIn('macro-include-unresolved', session.reasons)

    def test_invalidation_preserves_observed_origins_and_shares_only_anonymous_unknowns(self):
        session = MacroSession((), {})
        values = session.invalidate({'X': MacroState(False, None, ''),
                                     'Y': MacroState(True, '1', ''),
                                     'Z': MacroState(True, '1', 'z', ('origin',))}, 'gap')
        self.assertIs(values['X'], values['Y'])
        self.assertEqual(('origin', 'z'), values['Z'].evidence_ids)
        self.assertIsNone(values['Z'].defined)
        self.assertEqual({'gap'}, session.reasons)

    def run_session(self, items, env=None, **budgets):
        source = Entity(stable_id('cpp'), 'source_file', 'x.cpp')
        header = Entity(stable_id('header'), 'source_file', 'h.h')
        session = MacroSession(items, {'x.cpp': source, 'h.h': header}, **budgets)
        seen = []
        result = session.run(source, env or {}, lambda item, env, active, result: seen.append((item, active, result)))
        return result, seen, session

    def test_unknown_same_value_conflict_and_missing_else_join(self):
        for second, expected in (('1', True), ('0', None)):
            items = (branch('if', 'preproc_if', 'X', 1), *definition('A', '1', 2),
                     branch('else', 'preproc_else', 'else', 4), *definition('A', second, 5),
                     event('use', 'call_expression', 'USE', 8))
            env, seen, session = self.run_session(items)
            self.assertIs(expected, evaluate('A', env).truth)
            self.assertEqual(2, len(env['A'].evidence_ids))
            self.assertEqual([None, None, True], [state for _, state, _ in seen])
            self.assertFalse(session.reasons)
        env, _, _ = self.run_session((branch('if', 'preproc_if', 'X', 1), *definition('A', '1', 2)))
        self.assertIsNone(evaluate('defined(A)', env).truth)

    def test_elif_and_inactive_arms_do_not_apply_side_effects(self):
        items = (branch('if', 'preproc_if', '0', 1), *definition('A', '0', 2),
                 branch('elif', 'preproc_elif', '1', 3), *definition('A', '1', 4),
                 branch('else', 'preproc_else', 'else', 5), *definition('A', '0', 6))
        env, seen, _ = self.run_session(items)
        self.assertIs(True, evaluate('A', env).truth)
        self.assertEqual([False, True, False], [state for _, state, _ in seen])
        self.assertEqual((stable_id('A4'),), env['A'].evidence_ids)

    def test_nested_unknown_conditions_join_from_pre_branch_environment(self):
        items = (branch('outer', 'preproc_if', 'X', 1, end=100),
                 branch('inner', 'preproc_if', '1', 2, start=20, end=50), *definition('A', '1', 3),
                 branch('else', 'preproc_else', 'else', 6, end=100), *definition('A', '1', 7))
        env, seen, _ = self.run_session(items)
        self.assertIs(True, evaluate('A', env).truth)
        self.assertEqual([None, None, None], [state for _, state, _ in seen])

    def test_include_order_reentry_undef_and_separate_tu_state(self):
        header = event('headerdef', 'macro_definition', 'A', 1, subject='header')
        token = event('headertoken', 'macro_replacement_token', 'X', 1, subject='header', macroDefinitionEvidenceId='headerdef')
        items = (event('include', 'include', '"h.h"', 1), header, token,
                 event('undef', 'macro_expansion', '#undef X', 3, macroUndefName='X'),
                 event('second-include', 'include', '"h.h"', 5))
        env, _, session = self.run_session(items, {'X': MacroState(True, '1', 'initial')})
        self.assertIs(False, evaluate('A', env).truth)
        self.assertEqual(3, session.visits)
        env2, _, _ = self.run_session(items[:3], {'X': MacroState(True, '1', 'other')})
        self.assertIs(True, evaluate('A', env2).truth)

    def test_unsupported_includes_cycles_budgets_and_partial_definitions(self):
        for include in ('<h.h>', 'missing.h', '../h.h', '/h.h', 'x.cpp'):
            env, _, session = self.run_session((event('inc', 'include', include, 1),), {'X': MacroState(True, '1', 'initial')})
            self.assertIsNone(evaluate('X', env).truth)
            self.assertTrue(session.reasons)
        for budget in ({'include_limit': 0}, {'include_depth': 0}, {'event_limit': 0}):
            _, _, session = self.run_session((event('call', 'call_expression', 'F', 1),), **budget)
            self.assertTrue(session.reasons)
        env, _, _ = self.run_session(definition('X', '1', 1, structureComplete=False))
        self.assertIsNone(evaluate('defined(X)', env).truth)
        env, _, _ = self.run_session(definition('F', '1', 1, functionLike=True))
        self.assertIsNone(evaluate('F', env).truth)
        env, _, _ = self.run_session((event('orphan', 'preprocessor_branch', 'else', 1),), {'X': MacroState(True, '1', 'initial')})
        self.assertIsNone(evaluate('X', env).truth)

    def test_native_enrichment_does_not_override_ordered_baseline(self):
        original = definition('X', '1', 1)
        baseline = tuple(replace(item, parse_mode='tree_sitter_baseline') for item in original)
        clang = tuple(replace(item, parse_mode='clang_enrichment') for item in definition('X', '0', 2))
        env, _, session = self.run_session((*clang, *baseline))
        self.assertIs(True, evaluate('X', env).truth)
        source = session.files['x.cpp']
        self.assertEqual({}, session.run(source, {}, lambda *args: self.fail('inactive callback'), active=False))
        self.assertIsNone(condition(event('partial', 'preprocessor_condition', '1', 1, structureComplete=False), {}).truth)
        self.assertIsNone(conjunction(True, None))

    def test_inactive_occurrences_are_visible_without_side_effects_and_budgeted(self):
        items = (branch('if','preproc_if','0',1), *definition('X','0',2),
                 event('call','call_expression','F',3), event('include','include','missing.h',4))
        env, seen, session = self.run_session(items, {'X':MacroState(True,'1','initial')})
        self.assertIs(True,evaluate('X',env).truth)
        self.assertEqual([False,False],[active for _,active,_ in seen])
        self.assertFalse(session.reasons)
        _, _, limited = self.run_session(items,event_limit=1)
        self.assertIn('macro-event-budget',limited.reasons)
        env, _, _ = self.run_session((event('pragma','macro_expansion','#pragma',1,
            unsupportedMacroStateDirective=True),),{'X':MacroState(True,'1','initial')})
        self.assertIsNone(evaluate('X',env).truth)

    def test_nested_branch_budget_fails_closed_before_recursion(self):
        items=(branch('if','preproc_if','1',1),event('call','call_expression','F',3))
        _, seen, session=self.run_session(items,branch_depth=0)
        self.assertIn('macro-branch-budget',session.reasons)
        self.assertFalse(any(item.kind=='call_expression' for item,_,_ in seen))

class IncludeSearchTests(unittest.TestCase):
    def test_order_boundary_unknown_and_budget(self):
        source = Entity(stable_id('s'), 'source_file', 'src/x.cpp')
        files = {p: Entity(stable_id(p), 'source_file', p) for p in
                 ('src/h.h', 'inc/h.h', 'second/h.h', 'inc/nested/h.h')}
        session = MacroSession((), files)
        session.include_directories = ('missing', 'inc', 'second')
        self.assertEqual('src/h.h', session.resolve_include(source, '"h.h"').name)
        self.assertEqual('inc/h.h', session.resolve_include(source, '<h.h>').name)
        self.assertEqual('inc/nested/h.h', session.resolve_include(source, '"nested/h.h"').name)
        for value in ('plain', '""', '"/h.h"', '"C:/h.h"', '"a\\h.h"', '"../../h.h"', '<absent>'):
            self.assertIsNone(session.resolve_include(source, value), value)
        for roots in ((None, 'inc'), ('/inc',), ('C:/inc',), ('a\\inc',), ('..',), ('missing',)*64+('inc',)):
            session.include_directories = roots
            self.assertIsNone(session.resolve_include(source, '<h.h>'), roots)
