package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReportEnhancementValidatorTests {

    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID id1 = UUID.randomUUID();
    private final UUID id2 = UUID.randomUUID();

    private JsonNode doc(String enhancementsJson) {
        try { return mapper.readTree(enhancementsJson); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private Map<UUID, Set<String>> allowed(String... refs) {
        return Map.of(id1, Set.of(refs), id2, Set.of());
    }

    @Test
    void acceptsValidMixedVerdicts() {
        JsonNode doc = doc("""
            {"enhancements":[
              {"findingId":"%s","verdict":"ADJUST","confidence":0.85,"reason":"r","reasonEn":"e",
               "sourceRefs":["source:key:hash:1-1"],"adjustment":{"severity":"low","suggestion":"s","suggestionEn":"s"}},
              {"findingId":"%s","verdict":"KEEP","confidence":0.9,"reason":"成立","reasonEn":"holds","sourceRefs":[],"adjustment":null}
            ],"skipped":[]}
            """.formatted(id1, id2));
        List<ReportEnhancementSuggestion> out = new ReportEnhancementValidator()
                .validate(List.of(id1, id2), allowed("source:key:hash:1-1"), doc);
        assertThat(out).hasSize(2);
        assertThat(out.get(0).verdict()).isEqualTo(EnhancementVerdict.ADJUST);
    }

    @Test
    void rejectRemoveWithoutSourceRefs() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"REMOVE","confidence":0.8,
              "reason":"误报","reasonEn":"false positive","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed("source:key:hash:1-1"), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectConfidenceOutOfRange() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":1.5,
              "reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectUnknownFindingId() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(UUID.randomUUID()));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectMissingItemCoverage() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1, id2), allowed(), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptSkippedCoverageWithReason() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],
             "skipped":[{"findingId":"%s","reason":"上下文预算不足"}]}
            """.formatted(id1, id2));
        List<ReportEnhancementSuggestion> out = new ReportEnhancementValidator()
                .validate(List.of(id1, id2), allowed(), doc);
        assertThat(out).hasSize(1); // skipped 不产建议
    }

    @Test
    void rejectKeepWithAdjustment() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":[],
              "adjustment":{"severity":"low"}}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectAdjustWithoutAnyMutableField() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"ADJUST","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":["source:key:hash:1"],"adjustment":{}}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed("source:key:hash:1-1"), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectAdjustSuggestionWithoutEnglishPair() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"ADJUST","confidence":0.5,
              "reason":"r","reasonEn":"e","sourceRefs":["source:key:hash:1"],
              "adjustment":{"severity":"low","suggestion":"只有中文"}}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed("source:key:hash:1-1"), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectSourceRefOutsideAllowedSet() {
        JsonNode doc = doc("""
            {"enhancements":[{"findingId":"%s","verdict":"REMOVE","confidence":0.8,
              "reason":"r","reasonEn":"e","sourceRefs":["source:other:hash:1"],"adjustment":null}],"skipped":[]}
            """.formatted(id1));
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed("source:key:hash:1-1"), doc))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectNullOrMalformedDocuments() {
        var validator = new ReportEnhancementValidator();
        var ids = List.of(id1);
        assertThatThrownBy(() -> validator.validate(ids, allowed(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(ids, allowed(), doc("[]"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(ids, allowed(), doc("{}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(ids, allowed(), doc(
                "{\"enhancements\":{}}"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectDuplicateExpectedIds() {
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1, id1), allowed(), doc(
                "{\"enhancements\":[],\"skipped\":[]}"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectNonObjectRowsEverywhere() {
        var validator = new ReportEnhancementValidator();
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(
                "{\"enhancements\":[\"x\"],\"skipped\":[]}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(
                "{\"enhancements\":[],\"skipped\":[\"y\"]}"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectSkippedDuplicateOrUnknownOrConflictingEnhancement() {
        var validator = new ReportEnhancementValidator();
        // skipped duplicate id
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[],"skipped":[{"findingId":"%s","reason":"a"},{"findingId":"%s","reason":"b"}]}
            """.formatted(id1, id1)))).isInstanceOf(IllegalArgumentException.class);
        // skipped unknown id
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(
                """
                {"enhancements":[],"skipped":[{"findingId":"%s","reason":"a"}]}
                """
                .formatted(UUID.randomUUID())))).isInstanceOf(IllegalArgumentException.class);
        // same id in skipped AND enhancements
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],
             "skipped":[{"findingId":"%s","reason":"dup"}]}
            """.formatted(id1, id1)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectEnhancementRowMissingNonTextFindingId() {
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc(
                "{\"enhancements\":[{\"findingId\":42,\"verdict\":\"KEEP\",\"confidence\":0.5,\"reason\":\"r\",\"reasonEn\":\"e\",\"sourceRefs\":[],\"adjustment\":null}],\"skipped\":[]}")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectNonNumericConfidenceAndNonStringRefs() {
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc(
                """
                {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":"high","reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
                """
                .formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc(
                """
                {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":[42],"adjustment":null}],"skipped":[]}
                """
                .formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectBlankReasonsAndMissingSourceRefsArray() {
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc(
                """
                {"enhancements":[{"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":" ","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
                """
                .formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReportEnhancementValidator().validate(List.of(id1), allowed(), doc(
                """
                {"enhancements":[{"findingId":"%s","verdict":"REMOVE","confidence":0.5,"reason":"r","reasonEn":"e","adjustment":null}],"skipped":[]}
                """
                .formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsAdjustWithEachMutableFieldCombination() {
        var validator = new ReportEnhancementValidator();
        var ref = "source:key:hash:1-1";
        for (String adjustment : new String[]{
                "{\"severity\":\"low\"}",
                "{\"actionable\":true}",
                "{\"blocking\":false}",
                "{\"suggestion\":\"s\",\"suggestionEn\":\"s\"}",
                "{\"severity\":\"low\",\"actionable\":true,\"blocking\":true}"}) {
            var doc = doc("""
                {"enhancements":[{"findingId":"%s","verdict":"ADJUST","confidence":0.5,"reason":"r","reasonEn":"e",
                 "sourceRefs":["%s"],"adjustment":%s}],"skipped":[]}
                """.formatted(id1, ref, adjustment));
            assertThat(validator.validate(List.of(id1), allowed(ref), doc)).hasSize(1);
        }
    }

    @Test
    void rejectMalformedVerdictUuidAndDuplicateEnhancementRows() {
        var validator = new ReportEnhancementValidator();
        // duplicate id across two enhancement rows
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[
              {"findingId":"%s","verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null},
              {"findingId":"%s","verdict":"KEEP","confidence":0.6,"reason":"r2","reasonEn":"e2","sourceRefs":[],"adjustment":null}
            ],"skipped":[]}
            """.formatted(id1, id1)))).isInstanceOf(IllegalArgumentException.class);
        // non-text findingId
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":42,"verdict":"KEEP","confidence":0.5,"reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectEachInvalidConfidenceAndReasonBranch() {
        var validator = new ReportEnhancementValidator();
        String template = """
            {"enhancements":[{"findingId":"%s","verdict":"%s","confidence":%s,"reason":%s,"reasonEn":%s,"sourceRefs":[],"adjustment":null}],"skipped":[]}
            """;
        // confidence null (missing key), negative, >1
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"KEEP","reason":"r","reasonEn":"e","sourceRefs":[],"adjustment":null}],"skipped":[]}
            """.formatted(id1)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "-0.1", "\"r\"", "\"e\"")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "1.1", "\"r\"", "\"e\"")))).isInstanceOf(IllegalArgumentException.class);
        // reason null / blank, reasonEn null / blank
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "0.5", "null", "\"e\"")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "0.5", "\" \"", "\"e\"")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "0.5", "\"r\"", "null")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(), doc(template.formatted(id1, "KEEP", "0.5", "\"r\"", "\" \"")))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectRemoveWithAdjustmentAndEachUnpairedAdjustmentField() {
        var validator = new ReportEnhancementValidator();
        var ref = "source:key:hash:1-1";
        // REMOVE must not carry adjustment
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(ref), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"REMOVE","confidence":0.5,"reason":"r","reasonEn":"e",
             "sourceRefs":["%s"],"adjustment":{"severity":"low"}}],"skipped":[]}
            """.formatted(id1, ref)))).isInstanceOf(IllegalArgumentException.class);
        // ADJUST: anyField partials — each single field alone is valid (covered by permutation test); unpaired suggestion:
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(ref), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"ADJUST","confidence":0.5,"reason":"r","reasonEn":"e",
             "sourceRefs":["%s"],"adjustment":{"suggestion":"only-cn"}}],"skipped":[]}
            """.formatted(id1, ref)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate(List.of(id1), allowed(ref), doc("""
            {"enhancements":[{"findingId":"%s","verdict":"ADJUST","confidence":0.5,"reason":"r","reasonEn":"e",
             "sourceRefs":["%s"],"adjustment":{"suggestionEn":"only-en"}}],"skipped":[]}
            """.formatted(id1, ref)))).isInstanceOf(IllegalArgumentException.class);
        // KEEP with non-null sourceRefs is fine; KEEP with null sourceRefs element? already covered.
    }
}
