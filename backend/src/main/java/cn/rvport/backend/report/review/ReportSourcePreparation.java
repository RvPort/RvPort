package cn.rvport.backend.report.review;

import cn.rvport.backend.artifact.*;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.report.ReportGenerateInput;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.archive.SourceArchiveException;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static cn.rvport.backend.report.review.ReportSourceSnapshotService.*;
import cn.rvport.backend.report.review.ReportSourceSnapshotService.File;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** 每次尝试独占一个新工作区，绝不把恢复目录直接挂给执行器。 */
@Component
final class ReportSourcePreparation {
    private static final int LIMIT = 10 * 1024 * 1024;
    private static final String INVALID = "REPORT_SOURCE_MANIFEST_INVALID";
    private static final String PATH = "REPORT_SOURCE_PATH_UNSAFE";
    private static final String CHANGED = "SOURCE_CONTENT_CHANGED";
    private static final Set<String> PROBE = Set.of("INVALID_UTF8","BINARY_FILE");
    private final StoredArtifactService artifacts;
    private final SourceRepository revisions;
    private final ReportSourceMaterializer materializer;
    private final ObjectMapper mapper;

    ReportSourcePreparation(StoredArtifactService artifacts, SourceRepository revisions,
                            ReportSourceMaterializer materializer, ObjectMapper mapper) {
        this.artifacts = artifacts;
        this.revisions = revisions;
        this.materializer = materializer;
        this.mapper = mapper;
    }

    record Prepared(Map<String,Object> summary, Set<String> gaps, Set<String> raw, Path source, boolean uncaptured) {
        boolean special(String path) { return uncaptured || gaps.contains(path) || raw.contains(path); }
    }

    private static final class Counts {
        final long start = System.nanoTime();
        final Map<String,Integer> reasons = new TreeMap<>();
        final Set<String> gaps = new HashSet<>(), raw = new HashSet<>();
        int regular;
        long rawBytes;

        Map<String,Object> summary(TaskExecutionContext context, int total) {
            var stats = new LinkedHashMap<String,Object>();
            stats.put("phase","SOURCE_PREPARE");
            stats.put("taskId",context.task().id());
            stats.put("attemptId",context.attemptId());
            var input = context.input(ReportGenerateInput.class);
            if (input != null) stats.put("reportId",input.reportId());
            stats.put("elapsedMs",(System.nanoTime()-start)/1_000_000);
            counts(stats,total);
            return stats;
        }

        void counts(Map<String,Object> stats,int total) {
            stats.put("total",total);
            stats.put("artifactFiles",regular);
            stats.put("rawFiles",raw.size());
            stats.put("rawBytes",rawBytes);
            stats.put("skipped",gaps.size());
            stats.put("unprocessed",total-regular-raw.size()-gaps.size());
            stats.put("reasons",reasons);
        }
    }

    Prepared prepare(ReportReviewManifest report, Path workspace, TaskExecutionContext context)
            throws IOException, InterruptedException {
        var counts = new Counts();
        var manifest = report.source();
        int total = manifest.files().size();
        try {
            if (!report.sourceRevisionId().equals(manifest.sourceRevisionId())) throw failure(CHANGED);
            boolean recover = validate(manifest.files(),context);
            Path root = Files.createDirectory(workspace.resolve("source"));
            var digest = sha256();
            Path metadata = workspace.resolve("input/source-metadata.json");
            try (var fixed = recover ? recover(report) : null;
                 var stream = new DigestOutputStream(Files.newOutputStream(metadata,CREATE_NEW),digest);
                 var json = mapper.getFactory().createGenerator(stream)) {
                json.writeStartObject();
                json.writeNumberField("version",1);
                json.writeStringField("policy","raw-v1");
                json.writeStringField("sourceRevisionId",report.sourceRevisionId().toString());
                json.writeStringField("sourceDigest",manifest.sourceDigest());
                json.writeStringField("reasonCode",manifest.reasonCode());
                json.writeArrayFieldStart("files");
                for (var file : manifest.files()) {
                    if ((counts.regular+counts.gaps.size()+counts.raw.size())%64==0 || context.isCancellationRequested())
                        context.throwIfCancellationRequested();
                    if (file.contextAvailable()) {
                        copyArtifact(report,file,root,context);
                        counts.regular++;
                    } else {
                        special(file,fixed,root,counts,json,context);
                    }
                }
                json.writeEndArray();
                var stats = new LinkedHashMap<String,Object>();
                counts.counts(stats,total);
                json.writeObjectField("counts",stats);
                json.writeEndObject();
            }
            context.throwIfCancellationRequested();
            var stats = counts.summary(context,total);
            stats.put("metadataSha256",HexFormat.of().formatHex(digest.digest()));
            context.log(TaskLogType.STDOUT,"复核源码已准备 / Review sources prepared "+stats);
            return new Prepared(stats,counts.gaps,counts.raw,root,manifest.reasonCode()!=null);
        } catch (ReportAiFailure ex) {
            throw ex.context(counts.summary(context,total));
        } catch (IOException ex) {
            throw failure("REPORT_SOURCE_IO_FAILED").context(counts.summary(context,total));
        }
    }

    private boolean validate(List<File> files, TaskExecutionContext context) throws ReportAiFailure {
        var paths = new HashSet<String>();
        boolean recover = false;
        for (var file : files) {
            if (context.isCancellationRequested()) context.throwIfCancellationRequested();
            String name = file.path();
            if (name == null || name.isBlank() || name.contains("\\") || name.indexOf('\0')>=0
                    || name.matches("(?s)^[A-Za-z]:.*") || !paths.add(name)) throw failure(PATH);
            for (String part : name.split("/",-1))
                if (part.isEmpty() || part.equals(".") || part.equals("..")) throw failure(PATH);
            if (!SourceSelection.hash(name.getBytes(StandardCharsets.UTF_8)).equals(file.fileKey())) throw failure(INVALID);
            if (file.contextAvailable()) {
                if (file.artifactId()==null || file.contentHash()==null) throw failure(INVALID);
            } else if (PROBE.contains(Objects.toString(file.reasonCode(),""))) recover = true;
        }
        for (String path : paths)
            for (int i=path.indexOf('/'); i>=0; i=path.indexOf('/',i+1))
                if (paths.contains(path.substring(0,i))) throw failure(PATH);
        return recover;
    }

    private ReportSourceMaterializer.Materialized recover(ReportReviewManifest report)
            throws IOException,InterruptedException {
        String expected = report.source().sourceDigest();
        if (expected == null || expected.isBlank()) return null;
        var revision = revisions.findById(report.sourceRevisionId()).orElse(null);
        if (revision == null) return null;
        if (!report.projectId().equals(revision.projectId()) || !report.sourceRevisionId().equals(revision.id()))
            throw failure(CHANGED);
        ReportSourceMaterializer.Materialized fixed;
        try {
            fixed = materializer.prepare(revision);
        } catch (IOException ex) {
            if ("SOURCE_OBJECT_IDENTITY_MISMATCH".equals(ex.getMessage())) throw failure(CHANGED);
            if (Set.of("SOURCE_ARCHIVE_UNAVAILABLE","SOURCE_COMMIT_UNAVAILABLE","SOURCE_REPOSITORY_UNAVAILABLE")
                    .contains(Objects.toString(ex.getMessage(),""))) return null;
            throw ex;
        } catch (IllegalStateException git) {
            // 固定对象不可取时保留缺口，绝不换用当前树；已取得但身份不匹配仍是硬错误。
            if ("SOURCE_GIT_FAILED".equals(git.getMessage())) return null;
            throw git;
        } catch (SourceArchiveException ex) {
            throw failure(CHANGED);
        }
        if (!expected.equals(fixed.sourceDigest())) {
            fixed.close();
            throw failure(CHANGED);
        }
        return fixed;
    }

    private void copyArtifact(ReportReviewManifest report,File file,Path root,TaskExecutionContext context)
            throws IOException {
        try {
            var resource = artifacts.openReportSource(file.artifactId());
            var view = resource.artifact();
            var info = view.summary();
            if (!file.artifactId().equals(view.id()) || !report.projectId().equals(view.projectId())
                    || view.ownerType()!=StoredArtifactOwnerType.SOURCE_REVISION
                    || !("SOURCE_"+file.fileKey()).equals(view.artifactType())
                    || !report.sourceRevisionId().toString().equals(String.valueOf(info.get("sourceRevisionId")))
                    || !file.fileKey().equals(info.get("fileKey")) || !file.contentHash().equals(info.get("contentHash"))
                    || !file.contentHash().equals(view.sha256()) || view.sizeBytes()>LIMIT) throw failure(CHANGED);
            try (var stream = resource.resource().getInputStream()) {
                var bytes = read(stream,context);
                if (bytes.length>LIMIT || bytes.length!=view.sizeBytes()
                        || !file.contentHash().equals(SourceSelection.hash(bytes))) throw failure(CHANGED);
                write(root,file,bytes);
            }
        } catch (ApiException ex) {
            throw failure("ARTIFACT_NOT_FOUND");
        } catch (ObjectStorageException ex) {
            if (ex.getCause() instanceof software.amazon.awssdk.services.s3.model.NoSuchKeyException
                    || ex.getCause() instanceof S3Exception s3 && s3.statusCode()==404)
                throw failure("ARTIFACT_OBJECT_NOT_FOUND");
            throw failure("REPORT_SOURCE_STORAGE_FAILED");
        }
    }

    private void special(File file, ReportSourceMaterializer.Materialized fixed, Path root, Counts counts,
                         JsonGenerator json,TaskExecutionContext context) throws IOException {
        String reason = Objects.toString(file.reasonCode(),"");
        String action = switch (reason) {
            case "FILE_TOO_LARGE" -> "SKIP_SIZE";
            case "PATH_UNSAFE" -> "SKIP_UNSAFE";
            case "INVALID_UTF8","BINARY_FILE" -> "SOURCE_UNAVAILABLE";
            default -> "SKIP_UNKNOWN";
        };
        json.writeStartObject();
        json.writeStringField("path",file.path());
        json.writeStringField("fileKey",file.fileKey());
        json.writeStringField("reasonCode",file.reasonCode());
        if (PROBE.contains(reason) && fixed!=null)
            action = recoverFile(file,fixed.sourceRoot(),root,counts,json,context);
        boolean available = action.equals("RAW_TEXT");
        if (!available) counts.gaps.add(file.path());
        counts.reasons.merge(action,1,Integer::sum);
        json.writeStringField("action",action);
        json.writeBooleanField("available",available);
        json.writeEndObject();
    }

    private String recoverFile(File file,Path dir,Path root,Counts counts,JsonGenerator json,TaskExecutionContext context)
            throws IOException {
        Path path = dir;
        for (String part : file.path().split("/")) {
            path = path.resolve(part);
            if (Files.isSymbolicLink(path)) return "SKIP_UNSAFE";
        }
        if (!Files.isRegularFile(path,NOFOLLOW_LINKS)) return "SOURCE_UNAVAILABLE";
        if (Files.size(path)>LIMIT) return "SKIP_SIZE";
        byte[] bytes;
        try (var input=Files.newInputStream(path,NOFOLLOW_LINKS)) {
            bytes=read(input,context);
        }
        if (bytes.length>LIMIT) return "SKIP_SIZE";
        String hash=SourceSelection.hash(bytes);
        if (file.contentHash()!=null && !hash.equals(file.contentHash())) throw failure(CHANGED);
        var type=SourceTextProbe.classify(bytes);
        if (type==SourceTextProbe.BINARY) return "SKIP_BINARY";
        if (type==SourceTextProbe.AMBIGUOUS) return "SKIP_AMBIGUOUS";
        write(root,file,bytes);
        counts.raw.add(file.path());
        counts.rawBytes+=bytes.length;
        json.writeStringField("encoding",switch(type) {
            case UTF16_LE -> "UTF-16LE";
            case UTF16_BE -> "UTF-16BE";
            default -> "unknown";
        });
        json.writeNumberField("sizeBytes",bytes.length);
        json.writeStringField("sha256",hash);
        return "RAW_TEXT";
    }

    static byte[] read(InputStream stream,TaskExecutionContext context) throws IOException {
        var result=new ByteArrayOutputStream();
        byte[] chunk=new byte[65536];
        while (result.size()<=LIMIT) {
            if (context.isCancellationRequested()) context.throwIfCancellationRequested();
            int size=stream.read(chunk,0,Math.min(chunk.length,LIMIT+1-result.size()));
            if (size<0) break;
            result.write(chunk,0,size);
        }
        return result.toByteArray();
    }

    private static void write(Path root,File file,byte[] bytes) throws IOException {
        var target=root.resolve(file.path());
        Files.createDirectories(target.getParent());
        Files.write(target,bytes,CREATE_NEW,NOFOLLOW_LINKS);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static ReportAiFailure failure(String code) {
        boolean retry = code.equals("REPORT_SOURCE_STORAGE_FAILED") || code.equals("REPORT_SOURCE_IO_FAILED");
        String message = switch(code) {
            case PATH -> "固定源码路径不安全";
            case INVALID -> "固定源码清单缺少必要信息";
            case CHANGED -> "固定源码身份或内容校验失败";
            case "ARTIFACT_NOT_FOUND","ARTIFACT_OBJECT_NOT_FOUND" -> "固定源码制品缺失";
            default -> "暂时无法读取固定源码";
        };
        String en = switch(code) {
            case PATH -> "Unsafe source path";
            case INVALID -> "Incomplete source manifest";
            case CHANGED -> "Source identity or content mismatch";
            case "ARTIFACT_NOT_FOUND","ARTIFACT_OBJECT_NOT_FOUND" -> "Missing source artifact";
            default -> "Source temporarily unavailable";
        };
        return new ReportAiFailure(code,Map.of("phase","SOURCE_PREPARE","errorCode",code,
                "message",message,"messageEn",en,"retryable",retry));
    }
}
