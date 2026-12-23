package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;

/** 版本与子行在同一事务发布。旧 manifest 仅作为旧格式的读取入口。 */
final class ReportSnapshotStore {
    private final DSLContext db;
    private final ObjectMapper mapper;

    ReportSnapshotStore(DSLContext db,ObjectMapper mapper) {
        this.db=db;
        this.mapper=mapper;
    }

    private String encode(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch(IOException ex) { throw new IllegalArgumentException("REPORT_SNAPSHOT_INVALID",ex); }
    }

    private <T> T read(Record row,String key,Class<T> type) {
        try { return mapper.readValue(row.get(key,JSONB.class).data(),type); }
        catch(IOException ex) { throw new IllegalStateException("REPORT_SNAPSHOT_INVALID",ex); }
    }

    static UUID reference(Map<String,Object> raw) {
        if (raw!=null && raw.get("evidence") instanceof Map<?,?> e && e.get("storageVersion") instanceof String v)
            return UUID.fromString(v);
        return null;
    }

    static Map<String,Object> header(ReportReviewManifest m) {
        var header=new LinkedHashMap<String,Object>();
        header.put("projectId",m.projectId());
        header.put("sourceRevisionId",m.sourceRevisionId());
        header.put("contextHash",m.contextHash());
        header.put("mode",m.mode());
        header.put("source",new ReportSourceSnapshotService.Manifest(m.sourceRevisionId(),m.source().sourceDigest(),
                List.of(),m.source().reasonCode()));
        header.put("baseReportId",m.baseReportId());
        header.put("baseReviewRevision",m.baseReviewRevision());
        header.put("sourceMetadata",m.sourceMetadata());
        header.put("baseMigrationProjectionVersion",m.baseMigrationProjectionVersion());
        header.put("policyVersion",m.policyVersion());
        return header;
    }

    void freeze(UUID report,UUID version,ReportReviewManifest m) {
        var header=header(m);
        var display=new LinkedHashMap<String,Object>();
        if (m.displayEvidence()!=null) display.putAll(m.displayEvidence());
        Map<?,?> itemEvidence=display.remove("items") instanceof Map<?,?> map ? map : Map.of();
        if (m.displayEvidence()!=null) header.put("displayHeader",display);
        db.execute("""
                insert into report_storage_versions(id,report_id,project_id,source_revision_id,state,header)
                values (?,?,?,?,'STAGING',?::jsonb)
                """,version,report,m.projectId(),m.sourceRevisionId(),encode(header));
        int ordinal=0;
        for (var source:m.selection().sources()) {
            var metadata=new LinkedHashMap<String,Object>();
            metadata.put("status",source.status());
            metadata.put("resultVersion",source.resultVersion());
            metadata.put("reasonCode",source.reasonCode());
            metadata.put("execution",source.execution());
            UUID kb=source.findings().isEmpty()?null:reference(source.findings().getFirst());
            db.execute("""
                    insert into report_snapshot_sources(version_id,ordinal,source_type,run_id,kb_version,raw_count,candidate_count,metadata)
                    values (?,?,?,?,?,?,?,?::jsonb)
                    """,version,ordinal,source.type(),source.runId(),kb,source.findings().size(),source.candidates().size(),encode(metadata));
            var deltas=new HashMap<String,Map<String,Object>>();
            for (var candidate:source.candidates()) deltas.put(candidate.get("sourceRefId").toString(),candidate);
            int seq=0;
            for (var raw:source.findings()) {
                UUID id=UUID.fromString(raw.getOrDefault("id",raw.get("sourceRefId")).toString());
                var candidate=deltas.get(id.toString());
                db.execute("""
                        insert into report_snapshot_inputs(version_id,source_ordinal,ordinal,input_id,candidate_delta,metadata)
                        values (?,?,?,?,?::jsonb,?::jsonb)
                        """,version,ordinal,seq++,id,candidate==null?null:encode(delta(raw,candidate)),encode(raw));
            }
            ordinal++;
        }
        ordinal=0;
        for (var file:m.source().files()) db.execute("""
                insert into report_snapshot_files(version_id,ordinal,file_key,content_hash,artifact_id,metadata)
                values (?,?,?,?,?,?::jsonb)
                """,version,ordinal++,file.fileKey(),file.contentHash(),file.artifactId(),encode(file));
        ordinal=0;
        for (var item:m.items()) db.execute("""
                insert into report_snapshot_items(version_id,ordinal,item_id,source_type,source_ref_id,kb_version,
                    identity_hash,evidence_hash,metadata,display_evidence) values (?,?,?,?,?,?,?,?,?::jsonb,?::jsonb)
                """,version,ordinal++,item.id(),item.sourceType(),item.sourceRefId(),reference(item.originalSnapshot()),
                item.identityHash(),item.evidenceHash(),encode(item),encode(itemEvidence.get(item.id().toString())));
        if (db.execute("update report_storage_versions set state='PUBLISHED' where id=? and state='STAGING'",version)!=1)
            throw new IllegalStateException("REPORT_STORAGE_CONFLICT");
    }

    static Map<String,Object> delta(Map<String,Object> raw,Map<String,Object> candidate) {
        var result=new LinkedHashMap<>(candidate);
        result.entrySet().removeIf(e->raw.containsKey(e.getKey()) && Objects.equals(raw.get(e.getKey()),e.getValue()));
        return result;
    }

    @SuppressWarnings("unchecked")
    ReportReviewManifest load(UUID version,JSONB header) throws IOException {
        var tree=mapper.readTree(header.data());
        var display=tree.has("displayHeader")?mapper.convertValue(tree.get("displayHeader"),LinkedHashMap.class):null;
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree).remove("displayHeader");
        var h=mapper.treeToValue(tree,ReportReviewManifest.class);
        var sources=new ArrayList<ReportInputSelectionPolicy.Source>();
        for (var row:db.fetch("select * from report_snapshot_sources where version_id=? order by ordinal",version)) {
            Map<String,Object> meta=read(row,"metadata",Map.class);
            var raw=new ArrayList<Map<String,Object>>();
            var candidates=new ArrayList<Map<String,Object>>();
            for (var input:db.fetch("""
                    select metadata,candidate_delta from report_snapshot_inputs where version_id=? and source_ordinal=? order by ordinal
                    """,version,row.get("ordinal"))) {
                Map<String,Object> original=read(input,"metadata",Map.class);
                raw.add(original);
                if (input.get("candidate_delta")!=null) {
                    var candidate=new LinkedHashMap<>(original);
                    candidate.putAll(read(input,"candidate_delta",Map.class));
                    candidates.add(candidate);
                }
            }
            if (raw.size()!=row.get("raw_count",Long.class) || candidates.size()!=row.get("candidate_count",Long.class))
                throw new IllegalStateException("REPORT_SOURCE_COUNT_MISMATCH");
            sources.add(new ReportInputSelectionPolicy.Source(row.get("source_type",String.class),row.get("run_id",UUID.class),
                    (String)meta.get("status"),(String)meta.get("resultVersion"),(String)meta.get("reasonCode"),
                    (Map<String,Object>)meta.get("execution"),raw,candidates));
        }
        var files=db.fetch("select metadata from report_snapshot_files where version_id=? order by ordinal",version)
                .map(r->read(r,"metadata",ReportSourceSnapshotService.File.class));
        var items=new ArrayList<ReviewItemSnapshot>();
        var itemDisplay=new LinkedHashMap<String,Object>();
        for (var row:db.fetch("select metadata,display_evidence from report_snapshot_items where version_id=? order by ordinal",version)) {
            var item=read(row,"metadata",ReviewItemSnapshot.class);
            items.add(item);
            Object value=read(row,"display_evidence",Object.class);
            if(value!=null) itemDisplay.put(item.id().toString(),value);
        }
        if (display!=null) display.put("items",itemDisplay);
        return new ReportReviewManifest(h.projectId(),h.sourceRevisionId(),h.contextHash(),h.mode(),
                new ReportInputSelectionPolicy.Selection(h.projectId(),h.sourceRevisionId(),h.contextHash(),sources),
                new ReportSourceSnapshotService.Manifest(h.sourceRevisionId(),h.source().sourceDigest(),files,h.source().reasonCode()),
                items,h.baseReportId(),h.baseReviewRevision(),h.sourceMetadata(),display,h.baseMigrationProjectionVersion(),h.policyVersion());
    }
}
