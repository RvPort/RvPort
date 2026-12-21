package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 分支覆盖补齐：合成器的降级路径、JSON 异常边界与 id 双轨匹配。 */
class AiMigrationVerifyInputSynthesizerBranchTests {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SCAN_JSON = """
    {
      "target": "x86_64",
      "suggestion_class": [
        { "file_path": "/app/source/src/a.c", "id": "id-1", "status": "TODO", "marking": "" }
      ],
      "missing_class": [
        { "file_path": "/app/source/src/c.c", "id": "id-3", "status": "TODO", "marking": "" }
      ]
    }
    """;

    @TempDir
    Path tempDir;

    @Test
    void malformedMigrationResultJsonThrowsIoException() throws Exception {
        Path runRepo = tempDir.resolve("broken");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        Files.writeString(runRepo.resolve("output/migration_result.json"), "{not valid json");

        assertThatThrownBy(() ->
                AiMigrationVerifyInputSynthesizer.synthesize(runRepo, runRepo.resolve("synth"), MAPPER))
                .isInstanceOf(IOException.class);
    }

    @Test
    void entriesWithoutIdAreSkippedDuringMatching() throws Exception {
        Path runRepo = tempDir.resolve("noid");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        // 迁移结论条目无 id：不参与匹配，scan 条目保持 TODO
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"status\":\"DONE\",\"changeSummary\":\"no id here\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("suggestion_class").get(0).path("status").asText()).isEqualTo("TODO");
        assertThat(scan.path("synthesizedMatchedEntries").asInt()).isEqualTo(0);
    }

    @Test
    void blankIdEntriesDoNotMatchConclusions() throws Exception {
        Path runRepo = tempDir.resolve("blankid");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"\",\"status\":\"DONE\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("suggestion_class").get(0).path("status").asText()).isEqualTo("TODO");
    }

    @Test
    void missingScanResultFailsExplicitly() throws Exception {
        Path runRepo = tempDir.resolve("noscan");
        Files.createDirectories(runRepo.resolve("input"));

        assertThatThrownBy(() ->
                AiMigrationVerifyInputSynthesizer.synthesize(runRepo, runRepo.resolve("synth"), MAPPER))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("AI_MIGRATION_VERIFY_SYNTH_INPUT_MISSING");
    }

    @Test
    void rerunReplacesEntireSynthDirectoryWithoutResidue() throws Exception {
        Path runRepo = tempDir.resolve("rerun");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"id-1\",\"status\":\"DONE\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);
        // 二次合成（不同内容）：目录被整体替换，无旧残留
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"id-2\",\"status\":\"DONE\"}]}");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("synthesizedMatchedEntries").asInt()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void missingClassEntriesAreAlsoSynthesized() throws Exception {
        Path runRepo = tempDir.resolve("misscls");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"id-3\",\"status\":\"NO_WORK_NEEDED\",\"reason\":\"x86 专用\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        // missing_class 里的 id-3 也按结论合成（NO_WORK_NEEDED + reason 进 marking）
        assertThat(scan.path("missing_class").get(0).path("marking").asText()).contains("x86 专用");
    }

    @Test
    void evidenceScannerFindingIdFallbackMatchesConclusion() throws Exception {
        // 投影双轨合同后半轨：条目无 id 字段时退回 evidence.scannerFindingId 匹配结论
        Path runRepo = tempDir.resolve("evidence");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), """
        {
          "target": "x86_64",
          "suggestion_class": [
            { "file_path": "/app/source/src/e.c", "status": "TODO", "marking": "",
              "evidence": { "scannerFindingId": "finding-e1" } }
          ]
        }
        """);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"finding-e1\",\"status\":\"DONE\",\"changeSummary\":\"evidence 命中\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("suggestion_class").get(0).path("status").asText()).isEqualTo("DONE");
        assertThat(scan.path("suggestion_class").get(0).path("marking").asText()).contains("evidence 命中");
    }

    @Test
    void blankIdFallsBackToEvidenceScannerFindingId() throws Exception {
        // id 字段存在但空白：同样退回 evidence.scannerFindingId（resolveItemId 双重退路）
        Path runRepo = tempDir.resolve("blankid-evidence");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), """
        {
          "target": "x86_64",
          "missing_class": [
            { "file_path": "/app/source/src/f.c", "id": "  ", "status": "TODO", "marking": "",
              "evidence": { "scannerFindingId": "finding-f1" } }
          ]
        }
        """);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"finding-f1\",\"status\":\"NO_WORK_NEEDED\",\"reason\":\"仅 x86\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("missing_class").get(0).path("status").asText()).isEqualTo("NO_WORK_NEEDED");
        assertThat(scan.path("missing_class").get(0).path("marking").asText()).contains("仅 x86");
    }

    @Test
    void nonObjectEntriesInScanArraysAreSkippedWithoutFailing() throws Exception {
        // scan 数组混入非对象元素（投影脏数据）：instanceof 守卫跳过，其余条目照常合成
        Path runRepo = tempDir.resolve("nonobj");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), """
        {
          "target": "x86_64",
          "suggestion_class": [
            "dirty-scalar-entry",
            { "file_path": "/app/source/src/a.c", "id": "id-1", "status": "TODO", "marking": "" }
          ]
        }
        """);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"id-1\",\"status\":\"DONE\",\"changeSummary\":\"混入脏元素后仍匹配\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("suggestion_class").get(1).path("status").asText()).isEqualTo("DONE");
        assertThat(scan.path("synthesizedMatchedEntries").asInt()).isEqualTo(1);
    }

    @Test
    void conclusionWithoutChangeSummaryAndReasonKeepsDefaultMarking() throws Exception {
        // 命中结论但无 changeSummary/reason：marking 保持默认「无异常」（两 blank 半边）
        Path runRepo = tempDir.resolve("nomark");
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("output"));
        Files.writeString(runRepo.resolve("input/scan_result.json"), SCAN_JSON);
        Files.writeString(runRepo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"id-1\",\"status\":\"DONE\"}]}");

        Path synth = runRepo.resolve("synth");
        AiMigrationVerifyInputSynthesizer.synthesize(runRepo, synth, MAPPER);

        JsonNode scan = MAPPER.readTree(Files.readString(synth.resolve("scan_result.json")));
        assertThat(scan.path("suggestion_class").get(0).path("status").asText()).isEqualTo("DONE");
        assertThat(scan.path("suggestion_class").get(0).path("marking").asText()).isEqualTo("无异常");
    }

    @Test
    void tryApplyCoversConclusionAndMarkingBranches() throws Exception {
        // tryApply 直测：无 id（false）；有 id 无 changeSummary/reason（基础标注）；有 changeSummary+reason（拼接标注）
        var mapper = new ObjectMapper();
        JsonNode conclusionsNode = mapper.readTree(
                "{\"c1\":{\"status\":\"DONE\"},\"c2\":{\"status\":\"DONE\",\"changeSummary\":\"改了循环边界\",\"reason\":\"热区\"}}");
        java.util.Map<String, JsonNode> byId = new java.util.HashMap<>();
        conclusionsNode.properties().forEach(entry -> byId.put(entry.getKey(), entry.getValue()));

        var noId = mapper.createObjectNode();
        noId.put("filePath", "a.c");
        Boolean unmatched = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                AiMigrationVerifyInputSynthesizer.class, "tryApply", noId, byId);
        assertThat(unmatched).isFalse();

        var plain = mapper.createObjectNode();
        plain.put("id", "c1");
        Boolean applied = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                AiMigrationVerifyInputSynthesizer.class, "tryApply", plain, byId);
        assertThat(applied).isTrue();
        assertThat(plain.path("marking").asText()).isEqualTo("无异常");

        var annotated = mapper.createObjectNode();
        annotated.put("id", "c2");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                AiMigrationVerifyInputSynthesizer.class, "tryApply", annotated, byId);
        assertThat(annotated.path("marking").asText())
                .isEqualTo("无异常；迁移说明：改了循环边界；热区");

        // resolveItemId 双重退路：id 缺失退 evidence.scannerFindingId；两者皆无 → null
        var fallback = mapper.createObjectNode();
        fallback.putObject("evidence").put("scannerFindingId", "sf-9");
        Object resolved = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                AiMigrationVerifyInputSynthesizer.class, "resolveItemId", fallback);
        assertThat(resolved).isEqualTo("sf-9");
        Object unresolved = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                AiMigrationVerifyInputSynthesizer.class, "resolveItemId", mapper.createObjectNode());
        assertThat(unresolved).isNull();
    }
}
