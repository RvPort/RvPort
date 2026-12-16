package cn.rvport.backend.ai.enhancement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AiEnhancementScanRuntimeProjectTest {

    private final AiEnhancementScanRuntime runtime =
            new AiEnhancementScanRuntime(null, null, new com.fasterxml.jackson.databind.ObjectMapper());

    @Test
    void projectInputWritesScanResultAndCopiesSourceTree(@TempDir Path temp) throws Exception {
        Path source = Files.createDirectory(temp.resolve("src"));
        Files.writeString(source.resolve("a.c"), "int x;");
        Files.createDirectories(source.resolve("sub"));
        Files.writeString(source.resolve("sub/b.h"), "#define Y");

        Path workspace = Files.createDirectory(temp.resolve("ws"));
        runtime.projectInput(workspace, "{\"schemaVersion\":\"2.0\"}".getBytes(), temp.resolve("src"));

        assertThat(Files.readString(workspace.resolve("input/scan-result.json"))).contains("2.0");
        assertThat(Files.readString(workspace.resolve("source/a.c"))).isEqualTo("int x;");
        assertThat(Files.readString(workspace.resolve("source/sub/b.h"))).isEqualTo("#define Y");
    }

    @Test
    void projectInputSkipsMissingSourceRoot(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws2"));
        runtime.projectInput(workspace, "{}".getBytes(), temp.resolve("absent"));
        assertThat(Files.exists(workspace.resolve("input/scan-result.json"))).isTrue();
        assertThat(Files.exists(workspace.resolve("source"))).isFalse();
    }
}
