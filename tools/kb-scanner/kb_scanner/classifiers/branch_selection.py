"""校验引用级排除证明；不把某个配置的 inactive 推广到所有配置。"""


from ..graph import catalog as graph_catalog
class BranchExclusionIndex:
    def __init__(self, analysis):
        entities = graph_catalog.lookup(analysis.entities)
        relations = graph_catalog.lookup(analysis.relations)
        closed = set()
        for proof in analysis.proof_paths:
            if proof.status != 'complete' or proof.truncated or not proof.relation_ids:
                continue
            current = proof.source_id
            scope = None
            for rid in proof.relation_ids:
                edge = relations.get(rid)
                if edge is None:
                    break
                data = edge.metadata.get('branchSelection', {})
                if (edge.source_id != current or edge.source_id not in entities or edge.target_id not in entities
                        or edge.status != 'inactive' or not data.get('scope')
                        or entities[edge.source_id].properties.get('configuration') != data['scope']
                        or entities[edge.target_id].properties.get('configuration') != data['scope']
                        or scope is not None and scope != data['scope']):
                    break
                scope = data['scope']
                current = edge.target_id
            else:
                if current == proof.target_id:
                    closed.add(proof.relation_ids[-1])
        candidates = {}
        self.reachable = set()
        self.uncertain = set()
        for edge in graph_catalog.marked(analysis.relations, "branchSelection"):
            data = edge.metadata.get('branchSelection', {})
            if not data.get('terminal'):
                continue
            eid = data.get('evidenceId')
            target = entities.get(edge.target_id)
            if (data.get('active') is None and edge.status == 'unknown' and target is not None
                    and target.properties.get('sourceEvidenceId') == eid and eid in edge.evidence_ids):
                self.uncertain.add(eid)
            if (data.get('active') is True and edge.status == 'selected' and target is not None
                    and target.properties.get('sourceEvidenceId') == eid and eid in edge.evidence_ids):
                self.reachable.add(eid)
            valid = (edge.id in closed and data.get('allExcluded') is True
                     and target is not None and target.properties.get('sourceEvidenceId') == eid
                     and eid in edge.evidence_ids and isinstance(data.get('instances'), int)
                     and not isinstance(data['instances'], bool) and data['instances'] > 0)
            candidates.setdefault(eid, []).append((edge, data, valid))
        self.excluded = {}
        for eid, items in candidates.items():
            counts = {data.get('instances') for _, data, _ in items}
            occurrences = {data.get('occurrence') for _, data, _ in items}
            if all(valid for _, _, valid in items) and counts == {len(occurrences)} and None not in occurrences:
                self.excluded[eid] = tuple(edge.id for edge, _, _ in items)

    def excludes(self, observation):
        return bool(observation.evidence_ids) and all(eid in self.excluded for eid in observation.evidence_ids)
