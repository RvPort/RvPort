package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 删除沙箱链后的收口测试：validator reason/reasonEn 缺失元组 + 骨架加载防御分支的展示层同款。 */
class ReportAiReviewRuntimePostRemovalCoverageTests {

    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID id1 = UUID.randomUUID();

    private JsonNode doc(String enhancementsJson) {
        try { return mapper.readTree(enhancementsJson); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private Map<UUID, java.util.Set<String>> allowed() { return Map.of(id1, java.util.Set.of()); }

    /** reason/reasonEn 的 4 元组穷举：null、missing、blank 各通道（收口 line 45 的 4 分支）。 */
    @Test
    void rejectEveryReasonAndReasonEnAbsenceTuple() {
        var validator = new ReportEnhancementValidator();
        // reason = null（键缺省）
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reason 显式 null
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":null,"reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reason 非串类型
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":42,"reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reasonEn = null（键缺省）
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reasonEn 显式 null
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":null,"sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reasonEn 非串类型
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":[],"sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // reasonEn 空串
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        // 合法对照（双串非空）
        var ok = validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)));
        assertThat(ok).hasSize(1);
    }
}
