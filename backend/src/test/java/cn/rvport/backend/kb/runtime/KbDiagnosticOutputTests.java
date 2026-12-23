package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class KbDiagnosticOutputTests {
    private final UUID attempt = UUID.randomUUID();
    private String record(String severity) {
        return KbDiagnosticOutput.PREFIX + "{\"schemaVersion\":\"kb-diagnostic-v1\",\"attemptId\":\"" + attempt
                + "\",\"severity\":\"" + severity + "\",\"code\":\"internal-error\"}\n";
    }
    private KbDiagnosticOutput collect(String text, UUID id, boolean protocol) {
        var result = new KbDiagnosticOutput(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), id, protocol);
        result.run(); return result;
    }
    @Test void independentStreamsDrainFloodWithoutRetainingRawSecrets() {
        String secrets = "Authorization: Bearer secret\nhttps://user:secret@host /server/private SELECT secret FROM accounts 中文源码";
        var out = collect(secrets.repeat(10000), attempt, false);
        assertThat(out.records()).isEmpty();
        assertThat(out.truncated()).isTrue();
        assertThat(out.status()).isEqualTo("UNAVAILABLE");
        assertThat(out.safeLog()).contains("omitted=true").doesNotContain("secret", "源码", "server");
        var err = collect(secrets + "\n" + "x".repeat(20000) + "\n" + record("FATAL"), attempt, true);
        assertThat(err.records()).hasSize(1);
        assertThat(err.truncated()).isTrue();
        assertThat(err.incomplete()).isFalse();
        assertThat(err.safeLog()).doesNotContain("secret");
    }
    @Test void attemptSchemaJsonAndPartialLineAreValidated() {
        for (String invalid : new String[]{"null", "[]", "{", "{}", "{\"schemaVersion\":\"future\"}",
                "{\"schemaVersion\":\"kb-diagnostic-v1\"}"}) {
            var output = collect(KbDiagnosticOutput.PREFIX + invalid + "\n", attempt, true);
            assertThat(output.records()).isEmpty(); assertThat(output.status()).isEqualTo("INVALID");
        }
        for (UUID wrong : new UUID[]{null, UUID.randomUUID()}) {
            assertThat(collect(record("FATAL"), wrong, true).status()).isEqualTo("INVALID");
        }
        var partial = collect(record("FATAL").stripTrailing(), attempt, true);
        assertThat(partial.incomplete()).isTrue(); assertThat(partial.records()).isEmpty();
        var good = collect(record("FATAL"), attempt, true);
        assertThat(good.status()).isEqualTo("AVAILABLE"); assertThat(good.truncated()).isFalse();
    }
    @Test void countAndByteBudgetsReserveOneFatalRecord() {
        var output = collect(record("WARNING").repeat(100) + record("FATAL").repeat(3), attempt, true);
        assertThat(output.records()).hasSize(32);
        assertThat(output.records().getLast().path("severity").asText()).isEqualTo("FATAL");
        assertThat(output.truncated()).isTrue();
        String padded = record("WARNING").replace("internal-error", "x".repeat(15000));
        var bytes = collect(padded.repeat(10) + record("FATAL"), attempt, true);
        assertThat(bytes.records()).hasSize(4);
        assertThat(bytes.records().getLast().path("severity").asText()).isEqualTo("FATAL");
        assertThat(bytes.truncated()).isTrue();
    }
    @Test void readErrorsAndAbandonedPipesHaveExplicitMissingEvidence() {
        var output = new KbDiagnosticOutput(new InputStream() {
            @Override public int read() throws IOException { throw new IOException("SECRET"); }
        }, attempt, true);
        output.run(); assertThat(output.incomplete()).isTrue();
        assertThat(output.safeLog()).doesNotContain("SECRET");
        var abandoned = collect("", attempt, true); abandoned.abandon();
        assertThat(abandoned.incomplete()).isTrue();
    }

    @Test void processPipesDrainAfterExitAndCanBeInterruptedWithoutWaitingForDescendant() throws Exception {
        var exited = new KbDiagnosticOutput(new ByteArrayInputStream(record("FATAL").getBytes(StandardCharsets.UTF_8)), attempt, true, () -> false);
        exited.run(); assertThat(exited.records()).hasSize(1);
        var held = new KbDiagnosticOutput(new InputStream() {
            @Override public int read() { throw new AssertionError("must not block on an empty inherited pipe"); }
        }, attempt, true, () -> true);
        Thread reader = Thread.ofVirtual().start(held);
        reader.interrupt(); reader.join(1000);
        assertThat(reader.isAlive()).isFalse(); assertThat(held.incomplete()).isTrue();
    }
}
