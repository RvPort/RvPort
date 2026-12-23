package cn.rvport.backend.report.review;

import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class ReportDocumentStorageTests {
    @Test void largeDocumentsEscapeHtmlAndCleanTemporaryFiles() throws Exception {
        var files=new ArrayList<Path>();
        var data=Map.<String,Object>of("message","<&>中文".repeat(100000));
        var renderer=new ReportReviewRenderer(new ObjectMapper());
        var storage=mock(StoredArtifactService.class);
        var id=UUID.randomUUID();
        var ctx=mock(TaskExecutionContext.class);
        when(storage.storeLargeFile(any(),any(),any(),any(),any(),any(),any(),any(),any(),eq(ctx))).thenAnswer(call->{
            Path path=call.getArgument(5);
            files.add(path);
            assertThat(Files.readString(path)).isEqualTo(renderer.html(data));
            return null;
        });
        when(storage.storeLargeFile(any(),any(),any(),any(),any(),any(),any(),any(),any())).thenAnswer(call->{
            Path path=call.getArgument(5);
            files.add(path);
            assertThat(Files.readAllBytes(path)).isEqualTo(renderer.json(data));
            throw new java.io.IOException();
        });
        renderer.storeDocument(storage,id,id,id,"report","text/html","html",Map.of(),data,ctx);
        assertThatThrownBy(()->renderer.storeDocument(storage,id,null,id,"list","application/json","json",Map.of(),data,null))
                .hasMessage("REPORT_DOCUMENT_INVALID");
        assertThat(files).hasSize(2).allSatisfy(path->assertThat(path).doesNotExist());
    }

    @Test void staleWorkerCannotBeSentSplitReports() throws Exception {
        try(var db=new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            db.enqueueResult(db.result(new org.jooq.Field[]{org.jooq.impl.DSL.field("one")},new Object[]{1}));
            var repo=new ReviewWorkspaceRepository(db.dsl(),new ObjectMapper());
            assertThatThrownBy(()->repo.createRun(UUID.randomUUID(),null,UUID.randomUUID(),null))
                    .isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,
                            ex->assertThat(ex.code()).isEqualTo("REPORT_STORAGE_WORKER_INCOMPATIBLE"));
            db.verifyComplete();
        }
    }
}
