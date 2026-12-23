package cn.rvport.backend.source.archive;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.util.zip.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArchiveMetadataTests {
    @TempDir Path root;
    final SourceArchiveExtractor extractor = new SourceArchiveExtractor();

    Path zip(String... names) throws Exception {
        Path file = root.resolve("source.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (var name : names) {
                out.putNextEntry(new ZipEntry(name));
                out.write("modified".getBytes());
                out.closeEntry();
            }
        }
        return file;
    }

    @ParameterizedTest
    @ValueSource(strings={"", "project/"})
    void stripsMetadata(String prefix) throws Exception {
        Path archive = zip(prefix+".git/hooks/pre-commit", prefix+"dep/.git", prefix+"dir\\.GiT\\config",
                prefix+"file.c", prefix+".gitignore",prefix+".gitattributes",prefix+".github/x",prefix+"d/.gitkeep");
        var result = extractor.extract(archive,"source.zip",root.resolve("out"));
        Path dir = result.workingCopyPath().resolve(prefix);
        assertThat(result.fileCount()).isEqualTo(5);
        assertThat(dir.resolve(".git")).doesNotExist();
        assertThat(dir.resolve("dep/.git")).doesNotExist();
        assertThat(dir.resolve("file.c")).hasContent("modified");
        assertThat(archive).exists();
    }

    @Test void rejectsEmptyUnsafeAndCollision() {
        rejected(SourceArchiveErrorCode.SOURCE_ARCHIVE_EMPTY,".git/HEAD");
        rejected(SourceArchiveErrorCode.SOURCE_ARCHIVE_UNSAFE_PATH,".git/../evil");
        rejected(SourceArchiveErrorCode.SOURCE_ARCHIVE_UNSUPPORTED_STRUCTURE,"dir/a","dir/./a");
    }

    void rejected(SourceArchiveErrorCode code, String... names) {
        assertThatThrownBy(()->extractor.extract(zip(names),"a.zip",root.resolve("out")))
                .isInstanceOf(SourceArchiveException.class).extracting("code").isEqualTo(code);
        assertThat(root.resolve("out")).doesNotExist();
    }
}
