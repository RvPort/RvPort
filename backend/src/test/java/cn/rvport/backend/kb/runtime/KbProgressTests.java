package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.*;
import org.junit.jupiter.api.Test;

class KbProgressTests {
    static final UUID ID=UUID.fromString("00000000-0000-4000-8000-000000000001");
    static final String SAMPLE=KbProgress.PREFIX+
            "{\"schemaVersion\":\"kb-progress-v1\",\"attemptId\":\""+ID+"\",\"seq\":2,\"kind\":\"pulse\",\"stage\":\"frontend\",\"elapsedMs\":30000,\"stageElapsedMs\":30000,\"unit\":\"files\",\"processed\":2,\"rssBytes\":100}";

    static KbProgress parse(String line) {
        var progress=new KbProgress(ID);
        progress.accept(line.getBytes(StandardCharsets.UTF_8));
        return progress;
    }

    @Test void strictInput() {
        var event=parse(SAMPLE).last;
        assertThat(event.percent()).isEqualTo(17);
        assertThat(event.describe(false)).contains("解析源码","2 个文件单元","RSS");
        assertThat(event.describe(true)).contains("Source parsing","files");
        for (String bad:List.of(SAMPLE.replace("kb-progress-v1","future"),SAMPLE.replace(ID.toString(),"x"),
                SAMPLE+"{}",SAMPLE.replace("files","secret"),SAMPLE.replace("pulse","failed"),
                SAMPLE.replace("frontend","invalid"),SAMPLE.replace("frontend","relations"),
                SAMPLE.replace("frontend","analyzer\",\"substage\":\"frontend"),
                SAMPLE.replace("frontend","frontend\",\"substage\":\"relations"),
                SAMPLE.replace("files","files\",\"secret\":\"x"),SAMPLE.replace("files","files\",\"unit\":\"files"),
                SAMPLE.replace("100}","-1}"),SAMPLE.replace("100}","1.5}"),SAMPLE.replace("100}","9223372036854775808}"),
                SAMPLE.replace("100}","100,\"total\":1}"),SAMPLE.replace("30000,\"unit","31000,\"unit"),
                SAMPLE.replace("\"pulse\"","null"),SAMPLE.replace("\"files\"","1"),
                SAMPLE.replace("\"seq\":2","\"seq\":0"),SAMPLE.replace("\"processed\":2,",""),
                SAMPLE.replace("\"unit\":\"files\",",""),SAMPLE.replace("\"stageElapsedMs\":30000,",""),
                SAMPLE.replace("frontend","a".repeat(2048)),KbProgress.PREFIX+"{")) {
            assertThat(parse(bad).last).as(bad).isNull();
        }
        var invalid=SAMPLE.getBytes(StandardCharsets.UTF_8);
        invalid[invalid.length-3]=(byte)0xff;
        var sink=new KbProgress(ID);
        sink.accept(invalid);
        assertThat(sink.queue).isEmpty();
    }

    @Test void phasesAndLimits() {
        int last=0;
        for (var phase:KbProgress.Phase.values()) {
            String name=phase.name();
            if (phase.ordinal()>KbProgress.Phase.analyzer.ordinal() && phase.ordinal()<KbProgress.Phase.detector.ordinal())
                name="analyzer\",\"substage\":\""+name;
            var value=parse(SAMPLE.replace("frontend",name).replace("100}","100,\"total\":2}")).last;
            assertThat(value.percent()).isBetween(last,74).isEqualTo(phase.next-1);
            last=value.percent();
            assertThat(value.describe(false)).contains("/2");
        }
        assertThat(parse(SAMPLE.replace("100}","100,\"total\":6}")).last.percent()).isEqualTo(19);
        assertThat(new KbProgress.Event(KbProgress.Phase.frontend,"start",null,0,0,-1,0,0).percent()).isEqualTo(17);
    }

    @Test void optionalCountsAndAdvance() {
        String noCount=SAMPLE.replace("\"unit\":\"files\",\"processed\":2,","");
        var sink=parse(noCount);
        assertThat(sink.last.count()).isNegative();
        assertThat(parse(noCount.replace("100}","100,\"total\":1}")).last).isNull();
        sink.accept(SAMPLE.replace("\"seq\":2","\"seq\":3").getBytes());
        sink.accept(noCount.replace("\"seq\":2","\"seq\":4").getBytes());
        sink.accept(noCount.replace("\"seq\":2","\"seq\":5").replace("frontend","analyzer").getBytes());
        assertThat(sink.last.phase()).isEqualTo(KbProgress.Phase.analyzer);
        assertThat(sink.discarded()).isZero();
    }

    @Test void floodAndOrder() {
        var sink=parse(SAMPLE);
        for (int i=3;i<2000;i++) sink.accept(SAMPLE.replace("\"seq\":2","\"seq\":"+i).getBytes());
        var previous=sink.last;
        String next=SAMPLE.replace("\"seq\":2","\"seq\":2000");
        for (String stale:List.of(SAMPLE,next.replace("30000","1"),next.replace("frontend","knowledge"),
                next.replace("pulse","start"),next.replace("files","bytes"),next.replace("processed\":2","processed\":1"),
                next.replace("stageElapsedMs\":30000","stageElapsedMs\":1"))) {
            sink.accept(stale.getBytes());
            assertThat(sink.last).isSameAs(previous);
        }
        assertThat(sink.queue).hasSize(1);
        sink.accept(next.replace("pulse","finish").getBytes());
        sink.accept(next.replace("2000","2001").getBytes());
        assertThat(sink.last.kind()).isEqualTo("finish");
        var fatal=KbDiagnosticOutput.PREFIX+"{\"schemaVersion\":\"kb-diagnostic-v1\",\"attemptId\":\""+ID+"\",\"severity\":\"FATAL\"}\n";
        String lines=SAMPLE+"x".repeat(18000)+"\n"+(SAMPLE+"\n").repeat(200)+fatal;
        var reader=new KbDiagnosticOutput(new ByteArrayInputStream(lines.getBytes()),ID,true).progress(sink);
        reader.run();
        assertThat(reader.records()).hasSize(1);
        assertThat(reader.status()).isEqualTo("AVAILABLE");
        assertThat(reader.truncated()).isFalse();
        assertThat(sink.discarded()).isGreaterThanOrEqualTo(201);
        assertThat(reader.safeLog()).doesNotContain("frontend");
    }

    @Test void deadlineAndFallback() {
        assertThat(KbScanUpdates.seconds(10800,60)).isEqualTo(10800);
        assertThat(KbScanUpdates.seconds(0,60)).isEqualTo(60);
        assertThat(KbScanUpdates.seconds(1800,10_800)).isEqualTo(1800);
        assertThat(KbScanUpdates.seconds(null,0)).isEqualTo(10_800);
        assertThat(KbScanUpdates.seconds(-1,-1)).isEqualTo(10_800);
        assertThat(KbScanUpdates.seconds(null,null)).isEqualTo(10_800);
        var ctx=mock(TaskExecutionContext.class);
        TaskView task=new TaskView(ID,ID,"KB_SCAN",TaskStatus.RUNNING,null,null,null,null,null,null,null,null,null,null,0);
        when(ctx.task()).thenReturn(task,cn.rvport.backend.testfixture.TestDataFixtures.task());
        var updates=new KbScanUpdates(ctx,1800);
        updates.update(null,29000,true);
        verifyNoInteractions(ctx);
        updates.update(null,30000,true);
        verify(ctx).progress(eq(15),contains("等待扫描器"),contains("Waiting"));
        var value=parse(SAMPLE).last;
        updates.update(value,32000,true);
        updates.update(value,62000,true);
        updates.update(null,92000,true);
        verify(ctx).progress(eq(50),contains("最近阶段 · 解析源码 · 2 个文件单元 · RSS"),contains("Last stage · Source parsing · 2 files · RSS"));
        updates.update(null,1740000,true);
        updates.update(null,1741000,true);
        updates.update(null,1800000,true);
        updates.update(null,1801000,false);
        verify(ctx,times(1)).log(eq(TaskLogType.STDERR),contains("Deadline in 60s"));
        var tiny=new KbScanUpdates(ctx,1);
        tiny.update(value,899,true);
        tiny.update(value,900,true);
        verify(ctx).progress(eq(50),contains("即将超时"),contains("Deadline in 1s"));
        for (String kind:List.of("start","finish"))
            tiny.update(new KbProgress.Event(KbProgress.Phase.output,kind,null,-1,-1,-1,0,0),905,false);
        verify(ctx).progress(eq(72),contains("完成"),contains("Finished"));
        verify(ctx).progress(eq(72),contains("开始"),contains("Started"));
        doThrow(new IllegalStateException(),new TaskAttemptLostException(),new TaskCancelledException("cancel"))
                .when(ctx).progress(anyInt(),anyString(),anyString());
        tiny.update(value,60000,false);
        assertThatThrownBy(()->tiny.update(value,99000,false)).isInstanceOf(TaskAttemptLostException.class);
        assertThatThrownBy(()->tiny.update(value,132000,false)).isInstanceOf(TaskCancelledException.class);
    }
}
