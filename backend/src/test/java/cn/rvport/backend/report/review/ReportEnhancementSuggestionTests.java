package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReportEnhancementSuggestionTests {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void fromJsonMapsFullEnhancementRow() throws Exception {
        String json = """
            {"findingId":"ignored-here","verdict":"ADJUST","confidence":0.85,
             "reason":"源码核实：位于条件分支内","reasonEn":"Verified: guarded by conditional branch",
             "sourceRefs":["source/neon_math.c:2-6"],
             "adjustment":{"severity":"low","actionable":true,"blocking":false,
                           "suggestion":"降级为提示","suggestionEn":"Downgrade to hint"}}
            """;
        UUID itemId = UUID.randomUUID();
        ReportEnhancementSuggestion s = ReportEnhancementSuggestion.fromJson(itemId, mapper.readTree(json));
        assertThat(s.itemId()).isEqualTo(itemId);
        assertThat(s.verdict()).isEqualTo(EnhancementVerdict.ADJUST);
        assertThat(s.confidence()).isEqualByComparingTo(new BigDecimal("0.85"));
        assertThat(s.reason()).isEqualTo("源码核实：位于条件分支内");
        assertThat(s.reasonEn()).isEqualTo("Verified: guarded by conditional branch");
        assertThat(s.sourceRefs()).containsExactly("source/neon_math.c:2-6");
        assertThat(s.adjustment()).isNotNull();
        assertThat(s.adjustment().severity()).isEqualTo("low");
        assertThat(s.adjustment().actionable()).isTrue();
        assertThat(s.adjustment().blocking()).isFalse();
        assertThat(s.adjustment().suggestion()).isEqualTo("降级为提示");
        assertThat(s.adjustment().suggestionEn()).isEqualTo("Downgrade to hint");
        assertThat(s.state()).isEqualTo("PROPOSED");
    }

    @Test
    void fromJsonRejectsUnknownVerdict() throws Exception {
        String json = "{\"verdict\":\"MAYBE\",\"confidence\":0.5,\"reason\":\"r\",\"reasonEn\":\"e\",\"sourceRefs\":[]}";
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(json)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fromJsonRejectsMissingConfidence() throws Exception {
        String json = "{\"verdict\":\"KEEP\",\"reason\":\"r\",\"reasonEn\":\"e\",\"sourceRefs\":[]}";
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(json)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fromJsonMapsNullAdjustmentForKeep() throws Exception {
        String json = "{\"verdict\":\"KEEP\",\"confidence\":0.9,\"reason\":\"结论成立\",\"reasonEn\":\"Conclusion holds\",\"sourceRefs\":[],\"adjustment\":null}";
        ReportEnhancementSuggestion s = ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(json));
        assertThat(s.adjustment()).isNull();
    }

    @Test
    void fromJsonRejectsBlankOrNonTextualRequiredText() throws Exception {
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(
                """
                {"verdict":"KEEP","confidence":0.5,"reason":"","reasonEn":"e","sourceRefs":[]}
                """))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(
                """
                {"verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"","sourceRefs":[]}
                """))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(
                """
                {"verdict":"KEEP","confidence":0.5,"reason":42,"reasonEn":"e","sourceRefs":[]}
                """))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(
                """
                {"verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":"not-array"}
                """))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fromJsonMapsPartialAdjustmentFieldsAsNull() throws Exception {
        String json = """
            {"verdict":"ADJUST","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":["a"],
             "adjustment":{"severity":"low","actionable":null,"blocking":null,"suggestion":null,"suggestionEn":null,"extra":1}}
            """;
        ReportEnhancementSuggestion s = ReportEnhancementSuggestion.fromJson(UUID.randomUUID(), mapper.readTree(json));
        assertThat(s.adjustment()).isNotNull();
        assertThat(s.adjustment().severity()).isEqualTo("low");
        assertThat(s.adjustment().actionable()).isNull();
        assertThat(s.adjustment().blocking()).isNull();
        assertThat(s.adjustment().suggestion()).isNull();
    }
}

