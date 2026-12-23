package cn.rvport.backend.kb;

import cn.rvport.backend.common.web.PageResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;

/** 所有读请求的版本来自已授权的 finding 摘要，不接受客户端传入版本。 */
public final class KbEvidenceReader {
    private final DSLContext db;
    private final ObjectMapper mapper;
    public String fileDigest(UUID version, String file) {
        return db.fetchSingle("""
            select f.sha256 from kb_version_files f join kb_result_versions v on v.id=f.version_id
            where v.id=? and v.state='PUBLISHED' and f.file_path=?
            """,version,file).get(0,String.class);
    }
    public KbPinnedSource location(FindingView finding, String type, String id) {
        String section=KbPinnedSource.section(type,id);
        var row=db.fetchOptional("""
            select e.file_path,e.line_start,e.column_start,e.line_end,e.column_end,f.sha256
            from kb_evidence_entities e
            join kb_result_versions v on v.id=e.version_id and v.state='PUBLISHED'
            join kb_version_files f on f.version_id=e.version_id and f.file_path=e.file_path
            where v.id=? and v.project_id=? and v.scan_run_id=? and v.source_revision_id=?
              and e.finding_id=? and e.section=? and (e.section='FACT' or e.local_id=?)
            """,UUID.fromString((String)finding.evidence().get("storageVersion")),finding.projectId(),
                finding.scanRunId(),finding.sourceRevisionId(),finding.id(),section,id)
                .orElseThrow(KbPinnedSource::unavailable);
        return new KbPinnedSource(row.get(0,String.class),row.get(1,Integer.class),row.get(2,Integer.class),
                row.get(3,Integer.class),row.get(4,Integer.class),row.get(5,String.class));
    }
    public KbEvidenceReader(DSLContext db,ObjectMapper mapper) { this.db=db; this.mapper=mapper; }

    public static final Set<String> PARTS=Set.of("STEPS","EDGES","BREAKS","PATHS","PROVENANCE",
            "REASONS","CONTEXT","EXTENSIONS","TEXT","OCCURRENCES");

    private static final String SOURCE="""
            from kb_evidence_entities e join kb_result_versions r on r.id=e.version_id and r.state='PUBLISHED'
            """;
    private static final String OWNER="""
            case e.section when 'OCCURRENCES' then 'OCCURRENCE' when 'STEPS' then 'STEP'
            when 'EDGES' then 'EDGE' when 'BREAKS' then 'BREAK' else e.owner_type end
            """;

    public PageResponse<Map<String,Object>> page(FindingView finding,String section,String owner,String key,int page,int size) {
        String version=(String)finding.evidence().get("storageVersion");
        long offset=(long)(page-1)*size;
        if (version==null) return legacy(finding,section,owner,key,page,size,offset);
        boolean chunks="TEXT".equals(section);
        boolean nested=chunks || Set.of("PROVENANCE","REASONS","CONTEXT","EXTENSIONS").contains(section);
        String table=SOURCE;
        if (nested) table+="""
                join kb_evidence_values v on (v.version_id,v.finding_id,v.seq)=(e.version_id,coalesce(e.value_owner,e.finding_id),e.value_seq)
                """;
        if (chunks) table+="""
                join kb_evidence_text t on (t.version_id,t.finding_id,t.seq,t.position)=(v.version_id,v.finding_id,v.seq,v.position)
                """;
        table+=" where e.version_id=? and e.finding_id=? ";
        List<Object> args=new ArrayList<>(List.of(UUID.fromString(version),finding.id()));
        if (!chunks) {
            table+=nested?" and v.section=?":" and e.section=?";
            args.add(section);
        }
        if (owner!=null) {
            table+=" and "+OWNER+"=? and e.owner_id=?";
            args.add(owner);
            args.add(key);
        }
        long total=db.fetchSingle("select count(*) "+table,args.toArray()).get(0,Long.class);
        if (offset>=total) return PageResponse.of(List.of(),page,size,total);
        args.add(size);
        args.add(offset);
        String order=" order by e.seq"+(nested?",v.position":"")+(chunks?",t.chunk_no":"")+" limit ? offset ?";
        String columns="""
                select e.seq,e.ordinal,e.owner_type as "ownerType",e.owner_id as "ownerId",e.local_id as id,
                 e.file_path as "filePath",e.line_start as "lineStart",e.column_start as "columnStart",
                 e.line_end as "lineEnd",e.column_end as "columnEnd",e.kind,e.status,e.selection_status as "selectionStatus",
                 e.configuration,e.from_step as "fromStepId",e.to_step as "toStepId",e.field_name as field
                """;
        columns=columns.replace("e.owner_type",OWNER);
        if (nested) columns+=",v.position,v.parent,v.field_name as property,v.value_type as type,v.scalar_value as value ";
        if (chunks) columns+="""
                ,t.content,t.sha256,t.chunk_no as "chunkNo",not exists(select 1 from kb_evidence_text n where
                (n.version_id,n.finding_id,n.seq,n.position,n.chunk_no)=(t.version_id,t.finding_id,t.seq,t.position,t.chunk_no+1)) as "lastChunk"
                """;
        List<Map<String,Object>> data=db.fetch(columns+table+order,args.toArray()).map(Record::intoMap);
        if (!nested && !section.equals("OCCURRENCES")) {
            var details=values(UUID.fromString(version),finding.id(),data.stream().map(x->(Long)x.get("seq")).toList());
            data.forEach(x->x.put("detail",details.get(x.get("seq"))));
        }
        if ("3.0".equals(finding.evidence().get("schemaVersion")) && ("STEPS".equals(section) || "OCCURRENCES".equals(section))) {
            for (var item:data) {
                boolean present=item.get("filePath")!=null;
                item.put("canLocate",present);
                if (present) item.put(section.equals("STEPS")?"source":"location",Map.of(
                        "file",item.get("filePath"),"span",new FindingCodeContextResponse.MapSpan(
                        new FindingCodeContextResponse.Point((Integer)item.get("lineStart"),(Integer)item.get("columnStart")),
                        new FindingCodeContextResponse.Point((Integer)item.get("lineEnd"),(Integer)item.get("columnEnd")))));
            }
        }
        return PageResponse.of(data,page,size,total);
    }

    @SuppressWarnings("unchecked")
    static PageResponse<Map<String,Object>> legacy(FindingView view,String section,String owner,String key,int page,int size,long offset) {
        var data=new ArrayList<Map<String,Object>>();
        if (view.evidence().get("finding") instanceof Map<?,?> root) {
            var sources=new ArrayList<Map<?,?>>();
            sources.add(root);
            if (root.get("evidenceChain") instanceof Map<?,?> chain) sources.add(chain);
            for (var source:sources) for(var entry:source.entrySet()) {
                if (!section.equals(KbEvidenceRows.section(entry.getKey().toString())) || !(entry.getValue() instanceof List<?> values)) continue;
                for (Object v:values) {
                    var item=new LinkedHashMap<String,Object>();
                    if (v instanceof Map<?,?> m) item.putAll((Map<String,Object>)m);
                    else item.put("detail",v);
                    if (owner==null || (owner.equals(source==root?"FINDING":"CHAIN") && key.equals(item.get("id")))) data.add(item);
                }
            }
        }
        return PageResponse.of(data.stream().skip(offset).limit(size).toList(),page,size,data.size());
    }

    private Map<Long,Object> values(UUID version,UUID id,List<Long> keys) {
        var rows=db.fetch("""
                select e.seq,e.local_id,e.configuration,e.section,v.position,v.parent,v.field_name,v.value_type,
                  coalesce(v.scalar_value,(select string_agg(t.content,'' order by t.chunk_no) from kb_evidence_text t
                  where (t.version_id,t.finding_id,t.seq,t.position)=(v.version_id,v.finding_id,v.seq,v.position))) as val
                from kb_evidence_entities e join kb_evidence_values v on
                 (v.version_id,v.finding_id,v.seq)=(e.version_id,coalesce(e.value_owner,e.finding_id),e.value_seq)
                where e.version_id=? and e.finding_id=? and e.seq=any(?::bigint[]) order by e.seq,v.position
                """,version,id,keys.toArray(Long[]::new));
        return decode(rows);
    }

    @SuppressWarnings("unchecked")
    Map<Long,Object> decode(Iterable<Record> rows) {
        var result=new LinkedHashMap<Long,Object>();
        var stack=new ArrayList<Object>();
        for (Record row:rows) {
            String value=row.get("val",String.class);
            Object child=switch(row.get("value_type",String.class)) {
                case "OBJECT" -> new LinkedHashMap<String,Object>();
                case "ARRAY" -> new ArrayList<>();
                case "STRING" -> value;
                case "NULL" -> null;
                case "BOOLEAN" -> Boolean.valueOf(value);
                default -> parseNumber(value);
            };
            Integer parent=row.get("parent",Integer.class);
            if (parent==null) {
                stack.clear();
                result.put(row.get("seq",Long.class),child);
                if ("OCCURRENCES".equals(row.get("section")) && row.get("configuration")!=null && row.get("local_id")!=null) {
                    var occurrence=(Map<String,Object>)child;
                    occurrence.put("id",row.get("local_id"));
                    occurrence.put("configuration",row.get("configuration"));
                }
            } else if (stack.get(parent) instanceof List<?> list) ((List<Object>)list).add(child);
            else ((Map<String,Object>)stack.get(parent)).put(row.get("field_name",String.class),child);
            stack.add(child);
        }
        return result;
    }

    private Object parseNumber(String value) {
        try { return mapper.readValue(value,Number.class); }
        catch(IOException ex) { throw new IllegalStateException("KB_VALUE_INVALID",ex); }
    }

    public Map<String,Object> full(UUID version,UUID id) {
        return reconstruct(version,id,false);
    }

    @SuppressWarnings("unchecked")
    public Map<String,Object> reconstruct(UUID version,UUID id,boolean headerOnly) {
        var parts=db.fetch("""
                select seq,section,field_name from kb_evidence_entities where version_id=? and finding_id=?
                 and section in ('ROOT','FACT','CONCLUSION','CHAIN') order by seq
                """,version,id);
        var fields=values(version,id,parts.getValues("seq",Long.class));
        Map<String,Map<String,Object>> owners=new HashMap<>();
        for (var row:parts) owners.put(row.get("section",String.class),(Map<String,Object>)fields.get(row.get("seq")));
        var root=Objects.requireNonNull(owners.get("ROOT"),"KB_ROOT_MISSING");
        for (var row:parts) if (!"ROOT".equals(row.get("section"))) root.put(row.get("field_name",String.class),owners.get(row.get("section")));
        if (headerOnly) return root;
        owners.put("FINDING",root);
        for (var group:db.fetch("""
                select owner_type,field_name,count(*) as n from kb_evidence_entities where version_id=? and finding_id=?
                 and section not in ('ROOT','FACT','CONCLUSION','CHAIN') group by owner_type,field_name
                """,version,id)) {
            String owner=group.get("owner_type",String.class);
            String name=group.get("field_name",String.class);
            int n=group.get("n",Integer.class);
            owners.get(owner).put(name,new AbstractList<Object>() {
                int start=-1;
                List<Object> window=List.of();
                public int size() { return n; }
                public Object get(int index) {
                    Objects.checkIndex(index,n);
                    if (index<start || index>=start+window.size()) {
                        var keys=db.fetch("""
                                select seq from kb_evidence_entities where version_id=? and finding_id=? and owner_type=?
                                 and field_name=? and ordinal>=? order by ordinal limit 32
                                """,version,id,owner,name,index).getValues("seq",Long.class);
                        window=new ArrayList<>(values(version,id,keys).values());
                        start=index;
                    }
                    return window.get(index-start);
                }
            });
        }
        return root;
    }
}
