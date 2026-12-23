package cn.rvport.backend.kb;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import org.jooq.DSLContext;

/** 一个批次的预算包括父记录、扩展和长文本块。按依赖顺序分组发送。 */
public final class KbWriteBatch {
    public enum Target {
        FILE("kb_version_files","version_id,file_path,byte_count,sha256"),
        DEFINITION("kb_definitions","version_id,section,ref,seq"),
        STEP_CHECK("kb_step_checks","version_id,finding_id,role,step_id,ordinal"),
        ENTITY("kb_evidence_entities", "version_id,finding_id,seq,section,field_name,value_seq,owner_type,owner_id,local_id,ordinal,file_path,line_start,column_start,line_end,column_end,kind,status,selection_status,configuration,from_step,to_step"),
        MEMBER("kb_members","version_id,finding_id,seq,section,ref,ordinal"),
        VALUE("kb_evidence_values","version_id,finding_id,seq,position,parent,section,field_name,value_type,scalar_value"),
        TEXT("kb_evidence_text","version_id,finding_id,seq,position,chunk_no,content,sha256"),
        INDEX("kb_finding_index","version_id,finding_id,ordinal,scanner_id,category,severity,title,description,file_path,line_start,line_end,symbol,suggestion,fingerprint,primary_occurrence_id,matched_text,occurrence_count,fact_kind,confidence,finding_type,actionable,blocking,reachability,conclusion_status,policy_version,disposition,uncertain,evidence_sha256");
        final String sql;
        Target(String table, String fields) {
            sql = "insert into " + table + "(" + fields + ") values (" +
                    String.join(",", Collections.nCopies(fields.split(",").length, "?")) + ")";
        }
    }

    private final Consumer<Map<Target,List<Object[]>>> sink;
    private Map<Target,List<Object[]>> rows = new EnumMap<>(Target.class);
    private int size;
    private int bytes;
    private int batches;

    public KbWriteBatch(Consumer<Map<Target,List<Object[]>>> sink) { this.sink = sink; }

    public int batches() { return batches; }

    public void add(Target target, Object... fields) {
        int n = 0;
        for (Object value : fields) {
            n = Math.addExact(n, 4 + (value == null ? 0 : value.toString().getBytes(StandardCharsets.UTF_8).length));
        }
        if (n > 4194304) throw new IllegalArgumentException("KB_BIND_LIMIT");
        if (bytes + n > 4194304 || size == 500) flush();
        rows.computeIfAbsent(target, key -> new ArrayList<>()).add(fields);
        size++;
        bytes += n;
    }

    public void flush() {
        if (size == 0) return;
        sink.accept(rows);
        batches++;
        rows = new EnumMap<>(Target.class);
        size = bytes = 0;
    }

    public static void write(DSLContext dsl, Map<Target,List<Object[]>> batch) {
        dsl.connection(connection -> {
            for (var entry : batch.entrySet()) {
                try (var statement = connection.prepareStatement(entry.getKey().sql)) {
                    for (var fields : entry.getValue()) {
                        for (int i=0; i<fields.length; i++) statement.setObject(i+1,fields[i]);
                        statement.addBatch();
                    }
                    verify(statement.executeBatch(), entry.getValue().size());
                }
            }
        });
    }

    static void verify(int[] counts, int expected) throws SQLException {
        if (counts.length != expected) throw new SQLException("KB_BATCH_INCOMPLETE");
        for (int n : counts) {
            if (n != 1 && n != Statement.SUCCESS_NO_INFO) throw new SQLException("KB_BATCH_ROW_INVALID");
        }
    }
}
