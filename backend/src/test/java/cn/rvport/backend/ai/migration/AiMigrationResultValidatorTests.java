package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiMigrationResultValidatorTests {

    final ObjectMapper mapper = new ObjectMapper();

    @Test
    void countsClassifiedStatusesInNormalResult() throws Exception {
        var root = mapper.readTree("""
                {"entries":[
                  {"id":"finding:a","status":"DONE","changeSummary":"替换为 vadd","files":["src/a.c"]},
                  {"id":"finding:b","status":"NO_WORK_NEEDED","reason":"已有 __riscv 分支"},
                  {"id":"finding:c","status":"PENDING","reason":"映射无把握"}
                ]}
                """);
        var result = AiMigrationResultValidator.validate(List.of("finding:a", "finding:b", "finding:c"), root);

        assertThat(result.expectedCount()).isEqualTo(3);
        assertThat(result.entries()).hasSize(3);
        assertThat(result.doneCount()).isEqualTo(1);
        assertThat(result.noWorkNeededCount()).isEqualTo(1);
        assertThat(result.pendingCount()).isEqualTo(1);
        assertThat(result.missingCount()).isZero();
        assertThat(result.invalid()).isFalse();
        assertThat(result.allMissing()).isFalse();
        assertThat(result.entries().get(0).files()).containsExactly("src/a.c");
        assertThat(result.entries().get(1).reason()).isEqualTo("已有 __riscv 分支");
    }

    @Test
    void countsUnknownAndDuplicateEntriesWithoutSilentDrop() throws Exception {
        var root = mapper.readTree("""
                {"entries":[
                  {"id":"finding:a","status":"DONE"},
                  {"id":"finding:a","status":"PENDING"},
                  {"id":"finding:unknown","status":"DONE"}
                ]}
                """);
        var result = AiMigrationResultValidator.validate(List.of("finding:a", "finding:b"), root);

        assertThat(result.entries()).hasSize(1);
        assertThat(result.unknownIds()).containsExactly("finding:unknown");
        assertThat(result.duplicateIds()).containsExactly("finding:a");
        assertThat(result.missingCount()).isEqualTo(1);
        assertThat(result.invalid()).isTrue();
    }

    @Test
    void treatsEmptyEntriesAsAllMissing() throws Exception {
        var root = mapper.readTree("{\"entries\":[]}");
        var result = AiMigrationResultValidator.validate(List.of("finding:a"), root);
        assertThat(result.allMissing()).isTrue();
        assertThat(result.missingCount()).isEqualTo(1);
    }

    @Test
    void rejectsDuplicateOnlyEntriesAndAcceptsEmptyExpected() throws Exception {
        var dupOnly = mapper.readTree("""
                {"entries":[
                  {"id":"finding:a","status":"DONE"},
                  {"id":"finding:a","status":"PENDING"}
                ]}
                """);
        var result = AiMigrationResultValidator.validate(List.of("finding:a"), dupOnly);
        assertThat(result.invalid()).isTrue();
        assertThat(result.duplicateIds()).containsExactly("finding:a");
        assertThat(result.entries()).hasSize(1);

        var empty = mapper.readTree("{\"entries\":[]}");
        var zero = AiMigrationResultValidator.validate(List.of(), empty);
        assertThat(zero.allMissing()).isFalse();
        assertThat(zero.expectedCount()).isZero();
    }

    @Test
    void toleratesEnvelopeFormAndSynonymFields() throws Exception {
        var root = mapper.readTree("""
                {"schemaVersion":"ai-migration.v1","scanRunId":"x","results":[
                  {"id":"finding:a","status":"DONE","summary":"改动说明","files":["src/a.c"]},
                  {"id":"finding:b","status":"NO_WORK_NEEDED","marking":"已有 __riscv 分支"}
                ]}
                """);
        var result = AiMigrationResultValidator.validate(List.of("finding:a", "finding:b"), root);
        assertThat(result.entries()).hasSize(2);
        assertThat(result.entries().get(0).changeSummary()).isEqualTo("改动说明");
        assertThat(result.entries().get(1).reason()).isEqualTo("已有 __riscv 分支");
        assertThat(result.doneCount()).isEqualTo(1);
        assertThat(result.noWorkNeededCount()).isEqualTo(1);
    }

    @Test
    void toleratesNonstandardEntryShapes() throws Exception {
        var root = mapper.readTree("""
                {"entries":[
                  {"id":"finding:a","status":"DONE","files":"not-array"},
                  {"id":"finding:zz","status":"DONE"},
                  {"id":"finding:zz","status":"PENDING"}
                ]}
                """);
        var result = AiMigrationResultValidator.validate(List.of("finding:a", "finding:b"), root);
        assertThat(result.entries()).hasSize(1);
        assertThat(result.entries().get(0).files()).isEmpty();
        assertThat(result.unknownIds()).containsExactly("finding:zz");
    }

    @Test
    void rejectsIllegalResultStructure() {
        assertThatThrownBy(() -> AiMigrationResultValidator.validate(List.of("finding:a"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiMigrationResultValidator.validate(List.of("finding:a"),
                mapper.createObjectNode().put("entries", "nope")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiMigrationResultValidator.validate(List.of("finding:a"),
                mapper.readTree("{\"entries\":[{\"id\":\"finding:a\",\"status\":\"MAYBE\"}]}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiMigrationResultValidator.validate(List.of("finding:a"),
                mapper.readTree("{\"entries\":[{\"id\":\"\",\"status\":\"DONE\"}]}")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void countsDuplicateEntriesAndToleratesMalformedFilesField() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(java.util.Map.of("entries", java.util.List.of(
                java.util.Map.of("id", "a", "status", "DONE", "files", "not-array"),
                java.util.Map.of("id", "b", "status", "DONE", "files", java.util.List.of("", "b.c")),
                java.util.Map.of("id", "c", "status", "DONE", "files", java.util.List.of("a.c")),
                java.util.Map.of("id", "c", "status", "DONE"),
                java.util.Map.of("id", "c", "status", "NO_WORK_NEEDED")))));
        var result = AiMigrationResultValidator.validate(List.of("a", "b", "c"), json);
        assertThat(result.duplicateIds()).containsExactly("c");
        assertThat(result.entries()).hasSize(3);
        assertThat(result.entries().stream().filter(e -> e.id().equals("a")).findFirst().orElseThrow().files()).isEmpty();
        assertThat(result.entries().stream().filter(e -> e.id().equals("b")).findFirst().orElseThrow().files()).containsExactly("b.c");
        assertThat(result.entries().stream().filter(e -> e.id().equals("c")).findFirst().orElseThrow().files()).containsExactly("a.c");
    }

    @Test
    void fallsBackToSummaryWhenChangeSummaryBlank() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        // changeSummary 为空白 → 回退到 summary 同义字段
        var json = mapper.readTree(mapper.writeValueAsString(java.util.Map.of("entries", java.util.List.of(
                java.util.Map.of("id", "a", "status", "DONE", "changeSummary", "  ", "summary", "fallback text")))));
        var result = AiMigrationResultValidator.validate(java.util.List.of("a"), json);
        assertThat(result.entries().get(0).changeSummary()).isEqualTo("fallback text");

        // 两者都空白 → changeSummary 为 null
        var bothBlank = mapper.readTree(mapper.writeValueAsString(java.util.Map.of("entries", java.util.List.of(
                java.util.Map.of("id", "b", "status", "NO_WORK_NEEDED", "changeSummary", "  ", "summary", "  ")))));
        var result2 = AiMigrationResultValidator.validate(java.util.List.of("b"), bothBlank);
        assertThat(result2.entries().get(0).changeSummary()).isNull();
    }
}
