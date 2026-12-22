package cn.rvport.backend.kb;

import cn.rvport.backend.migration.NodeReportInclusionState;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record FindingResponse(
        UUID id,
        UUID projectId,
        UUID scanRunId,
        UUID sourceRevisionId,
        String ruleId,
        String category,
        String severity,
        String title,
        String description,
        String filePath,
        Integer lineStart,
        Integer lineEnd,
        String symbol,
        Map<String, Object> fact,
        Map<String, Object> conclusion,
        List<Map<String, Object>> occurrences,
        Map<String, Object> evidenceChain,
        Map<String, Object> evidence,
        String suggestion,
        String status,
        boolean includedInLatestReport,
        UUID latestReportId,
        OffsetDateTime createdAt
) {
    @com.fasterxml.jackson.annotation.JsonProperty("schemaVersion")
    public String schemaVersion() { return String.valueOf(evidence.getOrDefault("schemaVersion","2.0")); }

    @com.fasterxml.jackson.annotation.JsonProperty("contextMode")
    public String contextMode() { return "3.0".equals(schemaVersion()) ? "onDemand" : "embedded"; }

    static FindingResponse from(FindingView view) {
        return from(view, null);
    }

    @com.fasterxml.jackson.annotation.JsonProperty("occurrenceCount")
    public long occurrenceCount() {
        return evidence.get("occurrenceCount") instanceof Number n ? n.longValue() : occurrences.size();
    }

    @com.fasterxml.jackson.annotation.JsonProperty("primaryOccurrenceId")
    public Object primaryOccurrenceId() { return evidence.get("primaryOccurrenceId"); }

    @com.fasterxml.jackson.annotation.JsonProperty("truncatedFields")
    public Object truncatedFields() { return evidence.getOrDefault("truncatedFields", List.of()); }

    static FindingResponse summary(FindingView v,NodeReportInclusionState state) {
        var fields=new java.util.ArrayList<String>();
        var ev=new java.util.LinkedHashMap<String,Object>();
        v.evidence().forEach((key,value)->{
            if (value instanceof Number || value instanceof Boolean) ev.put(key,value);
            if (value instanceof String text) ev.put(key,clip(key,text,fields));
        });
        var oldFact=fact(v.evidence());
        var fact=new java.util.LinkedHashMap<String,Object>();
        var conclusion=new java.util.LinkedHashMap<String,Object>();
        if (ev.get("factKind")!=null || oldFact.get("kind")!=null)
            fact.put("kind",ev.getOrDefault("factKind",oldFact.get("kind")));
        if (ev.get("matchedText")!=null) fact.put("matchedText",ev.get("matchedText"));
        conclusion.put("severity",v.severity());
        for (String key:List.of("confidence","findingType","actionable","blocking","archReachability","conclusionStatus"))
            if (ev.containsKey(key)) conclusion.put(key.equals("conclusionStatus")?"status":key,ev.get(key));
        if (finding(v.evidence()).get("occurrences") instanceof List<?> entries) ev.putIfAbsent("occurrenceCount",entries.size());
        ev.put("truncatedFields",fields);
        return new FindingResponse(v.id(),v.projectId(),v.scanRunId(),v.sourceRevisionId(),clip("ruleId",v.ruleId(),fields),
                clip("category",v.category(),fields),v.severity(),clip("title",v.title(),fields),
                clip("description",v.description(),fields),clip("filePath",v.filePath(),fields),v.lineStart(),v.lineEnd(),
                clip("symbol",v.symbol(),fields),fact,conclusion,List.of(),Map.of(),ev,clip("suggestion",v.suggestion(),fields),
                v.status(),false,null,v.createdAt()).withInclusion(state);
    }

    private static String clip(String key,String text,List<String> fields) {
        if (text==null || text.length()<=384) return text;
        fields.add(key);
        return text.substring(0,Character.isHighSurrogate(text.charAt(383))?383:384);
    }

    static FindingResponse detailSummary(FindingView v,NodeReportInclusionState state) {
        var preview=summary(v,state);
        var fact=new java.util.LinkedHashMap<>(preview.fact());
        var location=fact(v.evidence()).get("primaryLocation");
        if (location instanceof Map<?,?>) fact.put("primaryLocation",location);
        var chain=new java.util.LinkedHashMap<String,Object>();
        evidenceChain(v.evidence()).forEach((k,value)->{
            if (value instanceof String text) chain.put(k,clip(k,text,new java.util.ArrayList<>()));
            else if(value instanceof Boolean || value instanceof Number) chain.put(k,value);
        });
        return new FindingResponse(preview.id,preview.projectId,preview.scanRunId,preview.sourceRevisionId,preview.ruleId,
                preview.category,preview.severity,preview.title,preview.description,preview.filePath,preview.lineStart,
                preview.lineEnd,preview.symbol,fact,preview.conclusion,List.of(),chain,preview.evidence,preview.suggestion,
                preview.status,preview.includedInLatestReport,preview.latestReportId,preview.createdAt);
    }

    static FindingResponse from(FindingView view, NodeReportInclusionState inclusion) {
        NodeReportInclusionState state = inclusion == null ? NodeReportInclusionState.empty() : inclusion;
        return new FindingResponse(
                view.id(),
                view.projectId(),
                view.scanRunId(),
                view.sourceRevisionId(),
                view.ruleId(),
                view.category(),
                view.severity(),
                view.title(),
                view.description(),
                view.filePath(),
                view.lineStart(),
                view.lineEnd(),
                view.symbol(),
                fact(view.evidence()),
                conclusion(view.evidence()),
                occurrences(view.evidence()),
                evidenceChain(view.evidence()),
                view.evidence(),
                view.suggestion(),
                view.status(),
                state.includedInLatestReport(),
                state.latestReportId(),
                view.createdAt()
        );
    }

    FindingResponse withInclusion(NodeReportInclusionState inclusion) {
        NodeReportInclusionState state = inclusion == null ? NodeReportInclusionState.empty() : inclusion;
        return new FindingResponse(
                id,
                projectId,
                scanRunId,
                sourceRevisionId,
                ruleId,
                category,
                severity,
                title,
                description,
                filePath,
                lineStart,
                lineEnd,
                symbol,
                fact,
                conclusion,
                occurrences,
                evidenceChain,
                evidence,
                suggestion,
                status,
                state.includedInLatestReport(),
                state.latestReportId(),
                createdAt
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fact(Map<String, Object> evidence) {
        Map<String, Object> finding = finding(evidence);
        Object fact = finding.get("fact");
        return fact instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> conclusion(Map<String, Object> evidence) {
        Map<String, Object> finding = finding(evidence);
        Object conclusion = finding.get("conclusion");
        return conclusion instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> occurrences(Map<String, Object> evidence) {
        Map<String, Object> finding = finding(evidence);
        Object occurrences = finding.get("occurrences");
        if (!(occurrences instanceof List<?> list)) {
            return List.of();
        }
        if (evidence.containsKey("storageVersion")) return (List<Map<String,Object>>)list;
        return list.stream().filter(Map.class::isInstance).map(item -> (Map<String,Object>)item).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evidenceChain(Map<String, Object> evidence) {
        Map<String, Object> finding = finding(evidence);
        Object evidenceChain = finding.get("evidenceChain");
        return evidenceChain instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> finding(Map<String, Object> evidence) {
        if (evidence == null) {
            return Map.of();
        }
        Object finding = evidence.get("finding");
        return finding instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
