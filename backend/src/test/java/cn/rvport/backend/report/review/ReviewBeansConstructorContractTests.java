package cn.rvport.backend.report.review;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 启动阻塞防线（PR #48 同类事故回归）：多构造器的 @Service 必须在唯一目标构造器上标 @Autowired。 */
class ReviewBeansConstructorContractTests {

    @Test
    void everyMultiConstructorServiceHasAutowiredTarget() throws IOException {
        Path main = Path.of("src", "main", "java", "cn", "rvport", "backend", "report", "review");
        assertThat(Files.isDirectory(main)).isTrue();
        try (Stream<Path> files = Files.list(main)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (!source.contains("@Service")) continue;
                long publicConstructors = source.lines()
                        .filter(line -> line.matches("\\s*public " + file.getFileName().toString().replace(".java", "") + "\\(.*"))
                        .count();
                if (publicConstructors > 1) {
                    assertThat(source).as("%s has multiple constructors", file.getFileName())
                            .contains("Autowired");
                }
            }
        }
    }
}
