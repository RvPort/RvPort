package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** AgentRuntime 静态助手直测（treeDigest/removeTree 的空目录、符号链接、删除幂等分支）。 */
class AiMigrationAgentRuntimeHelperTests {

    @TempDir
    Path tempDir;

    @Test
    void treeDigestCoversDirsFilesSymlinksAndStableAcrossRuns() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("tree"));
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("sub/f.txt"), "content");
        Files.writeString(root.resolve("top.txt"), "top");
        Files.createSymbolicLink(root.resolve("link"), Path.of("top.txt"));

        String first = AiMigrationAgentRuntime.treeDigest(root);
        String second = AiMigrationAgentRuntime.treeDigest(root);

        assertThat(first).isEqualTo(second).isNotBlank();
        // 空目录 digest 与非空不同
        Path empty = Files.createDirectories(tempDir.resolve("empty"));
        assertThat(AiMigrationAgentRuntime.treeDigest(empty)).isNotEqualTo(first);
        // 内容变化 → digest 变化
        Files.writeString(root.resolve("top.txt"), "changed");
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isNotEqualTo(first);
    }

    @Test
    void removeTreeIsIdempotentAndRemovesNestedContent() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("remove"));
        Files.createDirectories(root.resolve("nested/deep"));
        Files.writeString(root.resolve("nested/deep/f.txt"), "x");
        AiMigrationAgentRuntime.removeTree(root);
        assertThat(Files.exists(root)).isFalse();
        // 幂等：目录不存在再删不抛
        AiMigrationAgentRuntime.removeTree(root);
    }
}
