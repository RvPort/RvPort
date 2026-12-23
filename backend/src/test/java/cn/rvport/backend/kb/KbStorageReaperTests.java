package cn.rvport.backend.kb;

import cn.rvport.backend.artifact.ObjectStorageService;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class KbStorageReaperTests {
    @Test void boundedDrainAndDurableObjectRetry() throws Exception {
        var storage=mock(ObjectStorageService.class);
        var id=UUID.randomUUID();
        try(var db=new JooqMockDatabase()) {
            var reaper=new KbStorageReaper(db.dsl(),storage,mock(PlatformTransactionManager.class));
            db.enqueueResult(db.result(KbStorageTests.names("id")));
            db.enqueueRows(1);
            db.enqueueResult(db.result(KbStorageTests.names("id","bucket","object_key"),
                    new Object[]{id,"bucket","bad"},new Object[]{UUID.randomUUID(),"bucket","ok"}));
            db.enqueueRows(1).enqueueRows(1);
            doThrow(new IllegalStateException()).when(storage).delete("bucket","bad");
            reaper.collect();
            assertThat(db.executions().get(0).sql()).contains("skip locked","attempt_id is not null","report_snapshot_items","24 hours");
            assertThat(db.executions().get(1).sql()).contains("report_fix_list_confirmations","archive_items","kb_scan_artifacts");
            assertThat(db.executions().get(3).sql()).contains("update kb_expired_objects");
            assertThat(db.executions().get(3).bindings()).contains(id);
            assertThat(db.executions().get(4).sql()).contains("delete from kb_expired_objects");
            verify(storage).delete("bucket","ok");
            for(int n:new int[]{500,0}) {
                db.enqueueResult(db.result(KbStorageTests.names("id"),new Object[]{id}));
                db.enqueueRows(1).enqueueRows(n);
                if(n==0) db.enqueueRows(1);
                reaper.reapRows();
                assertThat(db.executions().getLast().sql()).contains(n==0?"state='ABANDONED'":"limit 500");
            }
            db.verifyComplete();
        }
    }
}
