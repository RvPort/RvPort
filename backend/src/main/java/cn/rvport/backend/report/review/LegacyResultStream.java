package cn.rvport.backend.report.review;

import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.jooq.DSLContext;
import org.postgresql.PGConnection;

/** 单列 JSONB 文本不含裸控制字符，使用非打印 CSV 分隔和引用字符，避免 COPY 文本转义二次膨胀。 */
final class LegacyResultStream {
    private final DSLContext db;
    private final ObjectMapper mapper;

    LegacyResultStream(DSLContext db,ObjectMapper mapper) { this.db=db;this.mapper=mapper; }

    @FunctionalInterface interface Read<T> { T apply(JsonParser parser) throws IOException; }

    <T> T read(UUID id,boolean report,Read<T> action) throws IOException {
        String query=report?"select manifest from report_review_runs where report_id=":
                "select evidence->'finding' from findings where id=";
        String copy="copy ("+query+"'"+id+"') to stdout with (format csv, delimiter E'\\x01', quote E'\\x02')";
        Path file=Files.createTempFile("rvport-legacy-", ".json");
        try {
            try (OutputStream target=Files.newOutputStream(file)) {
                db.connection(connection -> {
                    try {
                        if (connection.unwrap(PGConnection.class).getCopyAPI().copyOut(copy,target)!=1)
                            throw new java.sql.SQLException("LEGACY_SOURCE_MISSING");
                    } catch(IOException ex) { throw new UncheckedIOException(ex); }
                });
            }
            try (var parser=mapper.getFactory().createParser(file.toFile())) {
                if(parser.nextToken()!=JsonToken.START_OBJECT) throw new IOException("LEGACY_INVALID");
                T value=action.apply(parser);
                if (parser.nextToken()!=null) throw new IOException("LEGACY_TRAILING");
                return value;
            }
        } finally { Files.deleteIfExists(file); }
    }

    record Ref(UUID version,String hash) {}

    /** 仅替换同一项目及源码中经内容摘要核对的旧证据。无法核实时不允许改用当前分析。 */
    @FunctionalInterface interface Freeze { Ref store(UUID finding,String digest,Path file) throws IOException; }

    ReportReviewManifest manifest(UUID report,UUID project,UUID source,Freeze freeze) throws IOException {
        var refs=new HashMap<String,Ref>();
        for(var row:db.fetch("""
                select i.finding_id,i.legacy_sha256,i.version_id,i.evidence_sha256 from kb_finding_index i
                join kb_result_versions v on i.version_id=v.id and v.state='PUBLISHED'
                where v.project_id=? and v.source_revision_id=? and i.legacy_sha256 is not null
                """,project,source)) {
            refs.put(row.get("finding_id")+":"+row.get("legacy_sha256"),new Ref(row.get("version_id",UUID.class),row.get("evidence_sha256",String.class)));
        }
        Path compact=Files.createTempFile("rvport-manifest-", ".json");
        try {
            read(report,true,parser -> {
                try (var writer=mapper.getFactory().createGenerator(Files.newOutputStream(compact))) {
                    transcode(parser,writer,refs,null,freeze);
                }
                return null;
            });
            return mapper.readValue(compact.toFile(),ReportReviewManifest.class);
        } finally { Files.deleteIfExists(compact); }
    }

    static void transcode(JsonParser parser,JsonGenerator writer,Map<String,Ref> refs,String evidenceOwner,Freeze freeze) throws IOException {
        if (parser.currentToken()==JsonToken.START_OBJECT) {
            writer.writeStartObject();
            String id=null;
            while (parser.nextToken()!=JsonToken.END_OBJECT) {
                String name=parser.currentName();
                var token=parser.nextToken();
                if (name.equals("id") && token==JsonToken.VALUE_STRING) id=parser.getText();
                if (evidenceOwner!=null && name.equals("finding") && token==JsonToken.START_OBJECT) {
                    var ref=resolve(parser,evidenceOwner,refs,freeze);
                    writer.writeStringField("storageVersion",ref.version().toString());
                    writer.writeStringField("evidenceSha256",ref.hash());
                } else {
                    writer.writeFieldName(name);
                    // PostgreSQL jsonb 的短键 id 先于 evidence，缺失身份时不得凭相同内容串用其他发现。
                    transcode(parser,writer,refs,name.equals("evidence")?Objects.toString(id,""):null,freeze);
                }
            }
            writer.writeEndObject();
        } else if (parser.currentToken()==JsonToken.START_ARRAY) {
            writer.writeStartArray();
            while(parser.nextToken()!=JsonToken.END_ARRAY) transcode(parser,writer,refs,null,freeze);
            writer.writeEndArray();
        } else writer.copyCurrentEvent(parser);
    }

    private static Ref resolve(JsonParser parser,String owner,Map<String,Ref> refs,Freeze freeze) throws IOException {
        if(owner.isEmpty()) throw new IOException("LEGACY_EVIDENCE_OWNER_MISSING");
        Path file=Files.createTempFile("rvport-legacy-evidence-", ".json");
        try {
            var digest=KbEvidenceRows.digest();
            try(var hash=parser.getCodec().getFactory().createGenerator(new DigestOutputStream(Files.newOutputStream(file),digest))) {
                hash.copyCurrentStructure(parser);
            }
            String sha=HexFormat.of().formatHex(digest.digest()),key=owner+":"+sha;
            var ref=refs.get(key);
            if(ref==null) {
                ref=freeze.store(UUID.fromString(owner),sha,file);
                refs.put(key,ref);
            }
            return ref;
        } finally { Files.deleteIfExists(file); }
    }
}
