package cn.rvport.backend.artifact;

import static org.assertj.core.api.Assertions.*;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbJsonArchiveTests {
    @TempDir Path root;
    private StoredArtifactView view(long size,String sha,Map<String,Object> metadata) {
        return new StoredArtifactView(null,null,null,StoredArtifactOwnerType.KB_SCAN,null,"SCAN_RESULT_JSON",
                "bucket","name","application/gzip",size,sha,metadata,null);
    }

    @Test void verifiesBothIdentitiesAndLimitsBeforeExposingStream() throws Exception {
        Path source=Files.writeString(root.resolve("a"),"源码".repeat(100000)),gzip=root.resolve("out");
        var meta=KbJsonArchive.encode(source,gzip,Map.of("a",42));
        var bytes=Files.readAllBytes(gzip);
        var sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var record=view(bytes.length,sha,meta);
        assertThat(KbJsonArchive.encoded(record)).isTrue();
        assertThat(KbJsonArchive.encoded(view(0,"",null))).isFalse();
        assertThat(KbJsonArchive.encoded(view(0,"",Map.of()))).isFalse();
        var decoded=KbJsonArchive.download(record,new ByteArrayInputStream(bytes));
        assertThat(decoded.artifact().sizeBytes()).isEqualTo(Files.size(source));
        assertThat(decoded.artifact().contentType()).isEqualTo("application/json");
        assertThat(decoded.artifact().summary()).containsEntry("a",42);
        try(var in=decoded.resource().getInputStream()) { assertThat(in.readAllBytes()).isEqualTo(Files.readAllBytes(source)); }
        for (var wrong:List.of(view(0,sha,meta),view(bytes.length,"bad",meta),view(0,"",Map.of()))) {
            assertThatIOException().isThrownBy(()->KbJsonArchive.download(wrong,new ByteArrayInputStream(bytes)));
        }
        meta.put("logicalSha256","bad");
        assertThatIOException().isThrownBy(()->KbJsonArchive.download(record,new ByteArrayInputStream(bytes)));
        for (long size:List.of(-1L,0L,600001L,Long.MAX_VALUE)) {
            meta.put("logicalSize",size);
            assertThatIOException().isThrownBy(()->KbJsonArchive.download(record,new ByteArrayInputStream(bytes)));
        }
        assertThatIOException().isThrownBy(()->KbJsonArchive.download(view(0,"",KbJsonArchive.encode(source,gzip,null)),
                new ByteArrayInputStream(new byte[0])));
    }
}
