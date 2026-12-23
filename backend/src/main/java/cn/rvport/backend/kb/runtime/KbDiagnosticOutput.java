package cn.rvport.backend.kb.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 有界排空管道。非协议文本只保存字节计数，避免不可信工具输出泄露源码或凭据。 */
final class KbDiagnosticOutput implements Runnable {
    static final String PREFIX = "RVPORT_KB_DIAGNOSTIC ";
    static final int MAX_LINE = 16 * 1024;
    private final InputStream input;
    private final UUID attempt;
    private KbProgress progress;

    KbDiagnosticOutput progress(KbProgress sink) {
        progress = sink;
        return this;
    }
    private final boolean protocol;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> records = new ArrayList<>();
    private long bytes;
    private int diagnosticBytes;
    private boolean truncated;
    private boolean incomplete;
    private boolean invalid;
    private final java.util.function.BooleanSupplier processAlive;
    private volatile boolean abandoned;

    KbDiagnosticOutput(InputStream input, UUID attempt, boolean protocol) {
        this(input, attempt, protocol, null);
    }

    KbDiagnosticOutput(InputStream input, UUID attempt, boolean protocol, java.util.function.BooleanSupplier processAlive) {
        this.input = input;
        this.attempt = attempt;
        this.protocol = protocol;
        this.processAlive = processAlive;
    }

    @Override public void run() {
        byte[] buffer = new byte[4096];
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        boolean overlong = false;
        try (input) {
            int count;
            while ((count = read(buffer)) != -1) {
                synchronized (this) { bytes += count; }
                if (!protocol) continue;
                for (int i = 0; i < count; i++) {
                    if (buffer[i] == '\n') {
                        if (!overlong) accept(line.toByteArray());
                        line.reset();
                        overlong = false;
                    } else if (line.size() < MAX_LINE) {
                        line.write(buffer[i]);
                    } else if (!overlong) {
                        overlong = true;
                        // 超长进度只计入进度丢弃数，不能污染失败诊断的截断标志。
                        if (progress != null && line.toString(StandardCharsets.UTF_8).startsWith(KbProgress.PREFIX)) {
                            progress.accept(line.toByteArray());
                        } else {
                            synchronized (this) { truncated = true; }
                        }
                    }
                }
            }
            if (line.size() > 0) synchronized (this) { incomplete = true; }
        } catch (IOException ex) {
            synchronized (this) { incomplete = true; }
        }
    }

    private int read(byte[] buffer) throws IOException {
        if (processAlive == null) return input.read(buffer);
        // Process 的管道按可用字节读取，避免父进程退出后被继承管道的子进程永久阻塞。
        while (!abandoned) {
            int available = input.available();
            if (available > 0) return input.read(buffer, 0, Math.min(buffer.length, available));
            if (!processAlive.getAsBoolean()) return -1;
            try { Thread.sleep(10); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); abandon(); }
        }
        return -1;
    }

    private synchronized void accept(byte[] line) {
        String text = new String(line, StandardCharsets.UTF_8);
        if (progress != null && text.startsWith(KbProgress.PREFIX)) {
            progress.accept(line);
            return;
        }
        if (!text.startsWith(PREFIX)) return;
        try {
            JsonNode value = mapper.readTree(text.substring(PREFIX.length()));
            if (value == null || !value.isObject() || !"kb-diagnostic-v1".equals(value.path("schemaVersion").asText())
                    || attempt == null || !attempt.toString().equals(value.path("attemptId").asText())) {
                invalid = true;
                return;
            }
            boolean fatal = "FATAL".equals(value.path("severity").asText());
            int maxCount = fatal ? 32 : 31;
            int maxBytes = fatal ? 65536 : 65536 - MAX_LINE;
            if (records.size() >= maxCount || diagnosticBytes + line.length > maxBytes) {
                truncated = true;
                return;
            }
            // JSON 尚未持久化；只有 KbScanFailure 白名单投影可进入日志/数据库。
            records.add(value);
            diagnosticBytes += line.length;
        } catch (IOException | RuntimeException ex) {
            invalid = true;
        }
    }

    synchronized List<JsonNode> records() { return List.copyOf(records); }
    synchronized boolean truncated() { return truncated || bytes > 262144; }
    synchronized boolean incomplete() { return incomplete; }
    synchronized String status() { return invalid ? "INVALID" : records.isEmpty() ? "UNAVAILABLE" : "AVAILABLE"; }
    synchronized String safeLog() {
        return "KB_OUTPUT bytes=" + bytes + " omitted=true truncated=" + truncated() + " incomplete=" + incomplete
                + (progress == null ? "" : " progressDiscarded=" + progress.discarded()) + "\n";
    }
    void abandon() { abandoned = true; synchronized (this) { incomplete = true; } }
}
