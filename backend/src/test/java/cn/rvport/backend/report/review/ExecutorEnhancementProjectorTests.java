package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 执行器增强改道的输入投影：manifest 条目 → v2 scan-result.json（技能输入）。 */
class ExecutorEnhancementProjectorTests {

    private final ObjectMapper mapper = new ObjectMapper();

    private ReviewItemSnapshot scannerItem(String findingId, String kind, String matched) {
        var v2 = """
            {"id":"%s","fact":{"kind":"%s","matchedText":"%s",
              "primaryLocation":{"path":"src/a.c","span":{"start":{"line":2},"end":{"line":6}}}},
             "conclusion":{"severity":"high","actionable":true,"blocking":true,
              "archReachability":"selected","status":"complete","reason":"r","suggestion":"s"},
             "occurrences":[{"location":{"path":"src/a.c","span":{"start":{"line":2},"end":{"line":6}}}}],
             "evidenceChain":{"primaryPath":[],"steps":[],"edges":[],"breaks":[]}}
            """.formatted(findingId, kind, matched);
        var snapshotJson = """
            {"riskLevel":"HIGH","evidence":{"finding":%s}}""".formatted(v2);
        try {
            var snapshot = mapper.readValue(snapshotJson,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
            return new ReviewItemSnapshot(UUID.randomUUID(), "SCANNER", "KB_FINDING", UUID.randomUUID(),
                    UUID.randomUUID(), "i", "e", snapshot, "标题", "Title", "key", "src/a.c", 2, 1, 6, null,
                    "hash", null, null, new ReviewDecision(ReviewState.PENDING_REVIEW, null, null), null,
                    Map.of(), UUID.randomUUID());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void projectsScannerItemsIntoV2ScanResult() throws Exception {
        var item1 = scannerItem("finding-1", "intrinsic_call", "_mm_add_epi16");
        var item2 = scannerItem("finding-2", "macro_invocation", "ARCH_MACRO");
        var doc = ExecutorEnhancementProjector.project(List.of(item1, item2), mapper);

        assertThat(doc.path("schemaVersion").asText()).isEqualTo("2.0");
        assertThat(doc.path("findings").size()).isEqualTo(2);
        var f0 = doc.path("findings").get(0);
        assertThat(f0.path("id").asText()).isEqualTo("finding-1");
        assertThat(f0.path("fact").path("kind").asText()).isEqualTo("intrinsic_call");
        // 非 SCANNER 条目（MANUAL 等）不投影
    }

    @Test
    void skipsNonScannerItems() throws Exception {
        var manual = new ReviewItemSnapshot(UUID.randomUUID(), "MANUAL", null, UUID.randomUUID(), UUID.randomUUID(),
                "i", "e", Map.of(), "人工", "Manual", "key", "src/b.c", 1, 1, 1, null, "h", null, null,
                new ReviewDecision(ReviewState.PENDING_REVIEW, null, null), null, Map.of(), UUID.randomUUID());
        var doc = ExecutorEnhancementProjector.project(List.of(manual), mapper);
        assertThat(doc.path("findings").size()).isZero();
    }
}
