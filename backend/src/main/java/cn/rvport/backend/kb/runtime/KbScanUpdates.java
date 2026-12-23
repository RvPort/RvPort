package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.worker.*;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/** Runs in the task thread. No output reader or timeout thread performs database work. */
final class KbScanUpdates {
    private final TaskExecutionContext context;
    final int limit;
    private int percent;
    private boolean warned;
    private long published, observed;
    private KbProgress.Event current;

    KbScanUpdates(TaskExecutionContext context, int limit) {
        this.context = context;
        this.limit = limit;
        percent = 15;
    }

    static int seconds(Integer stored, Integer configured) {
        if (stored != null && stored > 0) return stored;
        return RvPortProperties.KbScan.timeoutOrDefault(configured);
    }

    void update(KbProgress.Event value, long elapsedMs, boolean running) {
        long remaining = limit*1000L - elapsedMs;
        if (value != null) {
            observed = elapsedMs;
            current = value;
            percent = Math.max(percent, value.percent());
            if (!value.kind().equals("pulse") || elapsedMs - published >= 30000) {
                publish(value.describe(false), value.describe(true), false, elapsedMs);
            }
        }
        if (!running || remaining <= 0) return;
        String zh = current == null ? "等待扫描器反馈" : "最近阶段 · "+current.phase().zh;
        String en = current == null ? "Waiting for scanner" : "Last stage · "+current.phase().en;
        if (!warned && remaining <= Math.min(60000L, limit*100L)) {
            warned = true;
            long left = (remaining+999)/1000;
            publish("即将超时，剩余 "+left+" 秒 · "+zh, "Deadline in "+left+"s · "+en, true, elapsedMs);
        } else if (elapsedMs-published >= 30000) {
            long age = (elapsedMs-observed)/1000;
            if (current != null) {
                zh += current.metrics(false);
                en += current.metrics(true);
            }
            publish(zh+" · "+age+" 秒未收到新进度", en+" · no new progress for "+age+"s", false, elapsedMs);
        }
    }

    private void publish(String zh, String en, boolean warning, long elapsed) {
        published = elapsed;
        String timing = " · "+TimeUnit.MILLISECONDS.toSeconds(elapsed)+"/"+limit;
        send(context,percent,zh+timing+" 秒",en+timing+"s",warning);
    }

    static void send(TaskExecutionContext context, int value, String zh, String en, boolean warning) {
        try {
            var task = context.task();
            int floor = task.progress() == null ? 0 : task.progress();
            context.progress(Math.max(floor,value),zh,en);
            context.log(warning ? TaskLogType.STDERR : TaskLogType.STDOUT,
                    "KB_SCAN_PROGRESS attempt="+(task.retryCount()+1)+" "+zh+" / "+en+"\n");
        } catch (TaskAttemptLostException | TaskCancelledException ex) {
            throw ex;
        } catch (RuntimeException unavailable) {
            LoggerFactory.getLogger(KbScanUpdates.class).warn("KB_PROGRESS_UNAVAILABLE progress={}", value);
        }
    }
}
