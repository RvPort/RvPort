"""引用证明与排除索引的隔离测试，不加载真实 parser。"""
from dataclasses import replace
from types import SimpleNamespace as NS
import unittest

from kb_scanner.core import AnalysisSnapshot, Entity, NormalizedSnapshot, stable_id
from kb_scanner.analyzers.branch_selection import bind_branch_selection
from kb_scanner.classifiers.branch_selection import BranchExclusionIndex
from tests.unit.test_macro_session import event, definition, branch
from tests.unit.test_build_macro_binding import facts


def local(items, headers=()):
    return NormalizedSnapshot((Entity(stable_id('cpp'), 'source_file', 'x.cpp'), *headers), tuple(items))


def terminal(snapshot, name='use'):
    return tuple(r for r in snapshot.relations if r.metadata.get('branchSelection', {}).get('terminal')
                 and r.metadata['branchSelection']['evidenceId'] == stable_id(name))


class BranchSelectionTests(unittest.TestCase):
    def test_condition_terminal_has_its_own_node_and_all_configuration_proof(self):
        for expression, excluded in (('defined(__x86_64__)', True),
                                      ('defined(__x86_64__) || FEATURE', False),
                                      ('defined(__riscv_v_intrinsic)', False)):
            items = (branch('guard', 'preproc_if', expression, 1),)
            graph, _ = bind_branch_selection(local(items), AnalysisSnapshot(), target_arch='riscv64')
            self.assertEqual(excluded, stable_id('guard') in BranchExclusionIndex(graph).excluded)
            self.assertTrue(terminal(graph, 'guard'))
            self.assertTrue(all(r.source_id != r.target_id for r in graph.relations))
        for name, expression in (('elif', 'defined(__x86_64__)'), ('inner', '0')):
            items = (branch('outer', 'preproc_if', 'FEATURE', 1),
                     branch(name, 'preproc_elif' if name == 'elif' else 'preproc_if', expression, 3,
                            start=10 if name == 'elif' else 30, end=60))
            graph, _ = bind_branch_selection(local(items), AnalysisSnapshot(), target_arch='riscv64')
            self.assertIn(stable_id(name), BranchExclusionIndex(graph).excluded)

    def bind(self, items, **kwargs):
        return bind_branch_selection(local(items), AnalysisSnapshot(), **kwargs)

    def assert_excluded(self, graph, name='use', expected=True):
        self.assertEqual(expected, BranchExclusionIndex(graph).excludes(NS(evidence_ids=(stable_id(name),))))

    def test_local_defines_types_asm_calls_and_origins(self):
        for kind in ('call_expression', 'type_reference', 'inline_asm', 'macro_expansion'):
            graph, diagnostics = self.bind((*definition('USE_RVV','1',1),
                branch('if','preproc_if','USE_RVV',2,start=20),
                branch('else','preproc_else','else',4,start=20),event('use',kind,'AVX',5)))
            self.assertFalse(diagnostics)
            self.assertEqual('inactive', terminal(graph)[0].status)
            self.assert_excluded(graph)
            self.assertTrue(any(r.kind == 'defines' and stable_id('USE_RVV1') in r.evidence_ids for r in graph.relations))

    def test_header_scope_is_shared_only_until_next_include(self):
        graph, _ = self.bind((branch("if", "preproc_if", "1", 1),
                              event("first", "call_expression", "A", 2),
                              event("second", "call_expression", "B", 3),
                              event("header", "include", "<stdint.h>", 4),
                              event("third", "call_expression", "C", 5)))
        first, second, third = (terminal(graph, name)[0].metadata["branchSelection"]["inputScope"]
                                for name in ("first", "second", "third"))
        self.assertIs(first, second)
        self.assertEqual(first["headers"], ())
        self.assertEqual(len(third["headers"]), 1)
        self.assertIsNot(first, third)
        with self.assertRaises(TypeError):
            first["headers"] = third["headers"]

    def test_activity_unknown_and_unguarded_are_not_excluded(self):
        for condition in ('1', 'MISSING', 'defined(__riscv_v_intrinsic)', 'sizeof(int)'):
            graph, _ = self.bind((branch('if','preproc_if',condition,1), event('use','call_expression','AVX',3)))
            self.assert_excluded(graph, expected=False)
        graph, diagnostics = self.bind((event('use','call_expression','AVX',3),))
        self.assertFalse(graph.relations)
        self.assertFalse(diagnostics)
        self.assert_excluded(graph, expected=False)
        original = AnalysisSnapshot()
        self.assertEqual((original, ()), bind_branch_selection(local(()), original))

    def test_classifier_respects_proof_and_explicit_active_arch_macro(self):
        from kb_scanner.classifiers.migration import MigrationClassifier
        from kb_scanner.core import Observation, DetectionSnapshot
        from tests.unit.classification_assessment.support import context
        for value, expected in (('0','guarded_inactive'),('1','actionable_non_blocking')):
            graph, _ = self.bind((*definition('__x86_64__',value,1),
                branch('if','preproc_if','__x86_64__',2,start=20),event('use','call_expression','AVX',3)))
            observation=Observation(stable_id('obs'),'test','x86_intrinsic',(stable_id('use'),),
                tuple(r.id for r in terminal(graph)),status='confirmed_local',metadata={'branchRole':'x86'})
            result=MigrationClassifier().classify(context(),DetectionSnapshot((observation,)),graph)
            self.assertEqual(expected,result.value.classifications[0].impact)
        # 局部条件为真不应推翻独立的枚举选择排除证明。
        enum=replace(observation,kind='architecture_enum_candidate',metadata={
            'bindingStatus':'complete','enumSelectionStatus':'inactive'})
        result=MigrationClassifier().classify(context(),DetectionSnapshot((enum,)),graph)
        self.assertEqual('guarded_inactive',result.value.classifications[0].impact)
        self.assertEqual('x86-enum-path-statically-excluded',result.value.classifications[0].reason)

    def test_undef_zero_alias_elif_and_nested_guards(self):
        for prefix, expr, excluded in (
            (definition('A','0',1),'defined(A)',False),
            (definition('A','0',1),'A',True),
            ((event('undef','macro_expansion','#undef A',1,macroUndefName='A'),),'defined(A)',True),
            ((*definition('B','0',1),*definition('A','B',2)),'A',True)):
            graph, _ = self.bind((*prefix,branch('if','preproc_if',expr,3,start=30),event('use','call_expression','AVX',4)))
            self.assert_excluded(graph, expected=excluded)
        graph, _ = self.bind((branch('if','preproc_if','1',1),branch('elif','preproc_elif','1',3),
                             event('use','call_expression','AVX',4)))
        self.assert_excluded(graph)
        graph, _ = self.bind((branch('outer','preproc_if','0',1,end=100),
                             branch('inner','preproc_if','UNKNOWN',2,start=20,end=50),event('use','inline_asm','asm',3)))
        self.assert_excluded(graph)

    def test_unknown_include_taints_and_dominating_definition_restores(self):
        for restore, expected in (((),False),(definition('A','0',3),True)):
            graph, diagnostics = self.bind((*definition('A','0',1),event('inc','include','<vendor.h>',2),
                *restore,branch('if','preproc_if','A',4,start=40),event('use','call_expression','AVX',5)))
            self.assert_excluded(graph, expected=expected)
            self.assertIn('macro-include-unresolved', diagnostics[0].details['reasonCodes'])
            self.assertEqual(stable_id('inc'),diagnostics[1].details['evidenceId'])
            self.assertEqual(2,diagnostics[1].location.line)
        graph, _ = self.bind((event('inc','include','missing.h',1),branch('if','preproc_if','0',2,start=20),
                             event('use','call_expression','AVX',3)))
        self.assert_excluded(graph)

    def test_recipe_configuration_and_unknown_configuration_prevent_suppression(self):
        items = (branch('if','preproc_if','X',4,start=40),event('use','call_expression','AVX',5))
        for flags, excluded in (('-DX=0',True),('-DX=1',False),('-march=rv64gcv',False)):
            graph, _ = bind_branch_selection(facts(items,flags=flags), AnalysisSnapshot())
            self.assert_excluded(graph,expected=excluded)
        first = facts(items, flags='-DX=0')
        second = facts((), recipe='cc $(UNKNOWN) -c x.cpp')
        second_evidence = tuple(replace(e,id=stable_id('other',e.id),metadata={**e.metadata,'configuration':'other'})
                                for e in second.evidence)
        graph, _ = bind_branch_selection(replace(first,evidence=(*first.evidence,*second_evidence)),AnalysisSnapshot())
        self.assertEqual(2,len(terminal(graph)))
        self.assert_excluded(graph,expected=False)

    def test_headers_repeated_includes_and_unreferenced_header_fallback(self):
        header = Entity(stable_id('header'),'source_file','h.h')
        condition = replace(branch('if','preproc_if','A',1),subject_id=header.id)
        use = event('use','call_expression','AVX',3,subject='header')
        prefix = (*definition('A','0',1),event('inc','include','"h.h"',2))
        graph, _ = bind_branch_selection(local((*prefix,condition,use), (header,)),AnalysisSnapshot())
        self.assert_excluded(graph)
        graph, _ = bind_branch_selection(local((*prefix,*definition('A','1',4),
                          event('inc2','include','"h.h"',5),condition,use),(header,)),AnalysisSnapshot())
        self.assertEqual(2,len(terminal(graph)))
        self.assert_excluded(graph,expected=False)
        graph, _ = bind_branch_selection(local((condition,use),(header,)),AnalysisSnapshot())
        self.assert_excluded(graph,expected=False)

    def test_global_budget_discards_incomplete_configuration_proofs(self):
        items = (branch('if','preproc_if','0',1),event('use','call_expression','AVX',3))
        original = AnalysisSnapshot()
        graph, diagnostics = bind_branch_selection(local(items),original,limit=1)
        self.assertEqual(original,graph)
        self.assertEqual('branch-selection.budget',diagnostics[-1].code)
        # 一个条件终端和一个调用终端，共两条关系、两条 proof。
        exact, diagnostics = bind_branch_selection(local(items),original,limit=4)
        self.assertFalse(diagnostics)
        self.assert_excluded(exact)
        unguarded = tuple(event('u'+str(i),'call_expression','AVX',i+1) for i in range(3))
        graph, diagnostics = bind_branch_selection(local(unguarded),original,limit=2)
        self.assertEqual(original,graph)
        self.assertEqual('branch-selection.budget',diagnostics[-1].code)
        graph, diagnostics = self.bind((event('inc','include','"x.cpp"',1),
            branch('if','preproc_if','0',2,start=20),event('use','call_expression','AVX',3)))
        self.assertEqual(original,graph)
        self.assertEqual('branch-selection.budget',diagnostics[-1].code)

    def test_target_identity_is_part_of_scope_but_does_not_define_macros(self):
        items=(branch('if','preproc_if','__riscv_v_intrinsic',1),event('use','call_expression','AVX',3))
        first,_=bind_branch_selection(local(items),AnalysisSnapshot(),target_arch='riscv64')
        second,_=bind_branch_selection(local(items),AnalysisSnapshot(),target_arch='arm64')
        self.assertNotEqual(terminal(first)[0].metadata['branchSelection']['scope'],
                            terminal(second)[0].metadata['branchSelection']['scope'])
        self.assertEqual('unknown',terminal(first)[0].status)
        self.assertEqual('riscv64',terminal(first)[0].metadata['branchSelection']['targetArchitecture'])

    def test_scale_uses_one_session_per_tu_and_retains_all_references(self):
        from unittest.mock import patch
        from kb_scanner.analyzers.macro_session import MacroSession
        items=(branch('if','preproc_if','0',1,end=10000),
               *(event('use'+str(i),'call_expression','AVX',i+2) for i in range(800)))
        original=MacroSession.run
        calls=[]
        def run(session,*args,**kwargs):
            calls.append(args[0].name)
            return original(session,*args,**kwargs)
        with patch.object(MacroSession,'run',run):
            graph, diagnostics=self.bind(items)
        self.assertEqual(['x.cpp'],calls)
        self.assertFalse(diagnostics)
        excluded=BranchExclusionIndex(graph).excluded
        self.assertEqual(801,len(excluded))
        self.assertTrue(all(stable_id('use'+str(i)) in excluded for i in range(800)))

    def test_tampered_incomplete_or_cross_scope_proofs_are_rejected(self):
        graph, _ = self.bind((branch('if','preproc_if','0',1),event('use','call_expression','AVX',3)))
        self.assert_excluded(graph)
        edge = terminal(graph)[0]
        proof = graph.proof_paths[0]
        variants = [replace(graph,proof_paths=()),replace(graph,entities=()),
            replace(graph,proof_paths=(replace(proof,status='unknown'),)),
            replace(graph,proof_paths=(replace(proof,status='unknown',truncated=True),)),
            replace(graph,proof_paths=(replace(proof,relation_ids=()),)),
            replace(graph,proof_paths=(replace(proof,relation_ids=(stable_id('missing'),)),)),
            replace(graph,proof_paths=(replace(proof,source_id=stable_id('wrong')),)),
            replace(graph,proof_paths=(replace(proof,target_id=stable_id('wrong')),))]
        for key,value in (('instances',True),('instances',0),('instances',2),('scope',None),
                          ('allExcluded',False),('occurrence',None),('evidenceId','wrong')):
            variants.append(replace(graph,relations=(replace(edge,metadata={**edge.metadata,
                            'branchSelection':{**edge.metadata['branchSelection'],key:value}}),)))
        variants.append(replace(graph,relations=(replace(edge,status='selected'),)))
        for variant in variants:
            self.assert_excluded(variant,expected=False)
        self.assertFalse(BranchExclusionIndex(graph).excludes(NS(evidence_ids=())))
        self.assertFalse(BranchExclusionIndex(graph).excludes(NS(evidence_ids=(stable_id('use'),'absent'))))


if __name__ == '__main__':
    unittest.main()

class BranchConsistencyTests(unittest.TestCase):
    bind = BranchSelectionTests.bind
    assert_excluded = BranchSelectionTests.assert_excluded
    def test_unknown_guard_cannot_be_overridden_by_file_membership(self):
        from kb_scanner.classifiers.migration import MigrationClassifier
        from kb_scanner.core import Observation, DetectionSnapshot
        from tests.unit.classification_assessment.support import context, proof_analysis
        for kind in ('x86_intrinsic_reference','x86_vector_type_reference','x86_assembly_instruction'):
            branch_graph,_=self.bind((branch('if','preproc_if','UNKNOWN',1),event('use','type_reference','AVX',3)))
            base,_=proof_analysis()
            dependency=replace(base.relations[0],metadata={'itemKind':'source_x86_dependency'})
            graph=replace(branch_graph,entities=(*branch_graph.entities,*base.entities),
                          relations=(*branch_graph.relations,dependency),proof_paths=(*branch_graph.proof_paths,*base.proof_paths))
            obs=Observation(stable_id(kind),'test',kind,(stable_id('use'),),(dependency.id,),knowledge_ids=(stable_id('kb'),),status='confirmed_local')
            result=MigrationClassifier().classify(context(),DetectionSnapshot((obs,)),graph).value.classifications[0]
            self.assertEqual('actionable_non_blocking',result.impact)
            forged=replace(branch_graph.relations[-1],target_id=stable_id('missing'))
            self.assertFalse(BranchExclusionIndex(replace(branch_graph,relations=(forged,))).uncertain)

    def test_recipe_include_directories_and_unproven_recipe(self):
        header=Entity(stable_id('header'),'source_file','inc/h.h')
        definitions=tuple(replace(e,subject_id=header.id) for e in definition('A','0',1))
        data=facts((event('inc','include','"h.h"',1),branch('if','preproc_if','A',4,start=40),event('use','call_expression','AVX',5)))
        for proven in (True,False):
            items=tuple(replace(e,metadata={**e.metadata,'sourceChain':{**e.metadata['sourceChain'],
                'proven':proven,'includeDirectories':({'path':'inc','key':'dir'},)}})
                if e.metadata.get('sourceChain',{}).get('role')=='recipe' else e for e in data.evidence)
            graph,_=bind_branch_selection(replace(data,entities=(*(e for e in data.entities if e.name != 'h.h'),header),evidence=(*items,*definitions)),AnalysisSnapshot())
            self.assert_excluded(graph,expected=proven)
