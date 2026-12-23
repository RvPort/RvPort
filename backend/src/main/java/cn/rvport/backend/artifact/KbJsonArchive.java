package cn.rvport.backend.artifact;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import org.springframework.core.io.InputStreamResource;

/** 对象摘要以压缩字节为准，下载和归档引用以脱敏 JSON 为准。 */
final class KbJsonArchive {
    private KbJsonArchive() {}

    static Map<String,Object> encode(Path json, Path target, Map<String,?> summary) throws IOException {
        var metadata = new LinkedHashMap<String,Object>();
        if (summary!=null) metadata.putAll(summary);
        var digest = digest();
        try (var input = new DigestInputStream(Files.newInputStream(json), digest);
             var gzip = new GZIPOutputStream(Files.newOutputStream(target), 65536)) {
            metadata.put("logicalSize", input.transferTo(gzip));
        }
        metadata.put("logicalSha256", HexFormat.of().formatHex(digest.digest()));
        metadata.put("encoding", "gzip");
        return metadata;
    }

    static boolean encoded(StoredArtifactView artifact) {
        return artifact.ownerType() == StoredArtifactOwnerType.KB_SCAN
                && "SCAN_RESULT_JSON".equals(artifact.artifactType())
                && artifact.summary()!=null && "gzip".equals(artifact.summary().get("encoding"));
    }

    static StoredArtifactView logical(StoredArtifactView a) {
        return new StoredArtifactView(a.id(), a.projectId(), a.taskId(), a.ownerType(), a.ownerId(),
                a.artifactType(), a.bucket(), a.objectKey(), "application/json",
                ((Number)a.summary().get("logicalSize")).longValue(), (String)a.summary().get("logicalSha256"),
                a.summary(), a.createdAt());
    }

    static StoredArtifactResource download(StoredArtifactView physical, InputStream object) throws IOException {
        if (!(physical.summary().get("logicalSize") instanceof Number length) || length.longValue()<0 ||
                length.longValue()>8L*1024*1024*1024 || !(physical.summary().get("logicalSha256") instanceof String))
            throw new IOException("KB_ARTIFACT_METADATA_INVALID");
        var logical = logical(physical);
        var packed = digest();
        var plain = digest();
        // 校验完再提交 HTTP 响应。DELETE_ON_CLOSE 也覆盖客户端断开。
        Path tmp = Files.createTempFile("rvport-kb-", ".json");
        try {
            var counter=new FilterInputStream(object) {
                long n;
                public int read() throws IOException {
                    int value=super.read();
                    if (value>=0) n++;
                    return value;
                }
                public int read(byte[] bytes,int off,int length) throws IOException {
                    int count=super.read(bytes,off,length);
                    if (count>0) n+=count;
                    return count;
                }
            };
            try (var input = new DigestInputStream(counter, packed);
                 var gzip = new GZIPInputStream(input, 65536);
                 var out = new DigestOutputStream(Files.newOutputStream(tmp), plain)) {
                long remaining = logical.sizeBytes();
                byte[] block = new byte[65536];
                for (int n; (n = gzip.read(block)) != -1;) {
                    remaining -= n;
                    if (remaining < 0) throw new IOException("KB_ARTIFACT_EXPANSION_LIMIT");
                    out.write(block, 0, n);
                }
                if (remaining != 0 || counter.n!=physical.sizeBytes() || !matches(plain, logical.sha256()) || !matches(packed, physical.sha256())) {
                    throw new IOException("KB_ARTIFACT_DIGEST_MISMATCH");
                }
            }
            return new StoredArtifactResource(logical, new InputStreamResource(
                    Files.newInputStream(tmp, StandardOpenOption.DELETE_ON_CLOSE)));
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }

    private static boolean matches(MessageDigest digest, String expected) {
        return HexFormat.of().formatHex(digest.digest()).equals(expected);
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
