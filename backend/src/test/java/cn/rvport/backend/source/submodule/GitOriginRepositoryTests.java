package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import java.util.*;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class GitOriginRepositoryTests {
    @Test void checkpointPinsOnceAndRejectsCrossProjectTaskOrUrl()throws Exception {
        UUID project=UUID.randomUUID(),task=UUID.randomUUID(),id=UUID.randomUUID();String url="https://example.org/root",sha="a".repeat(40);
        Field<?>[] fields={DSL.field("project_id",UUID.class),DSL.field("task_id",UUID.class),DSL.field("repository_url",String.class),DSL.field("upstream_commit",String.class)};
        try(var db=new JooqMockDatabase()) {
            var repository=new GitOriginRepository(db.dsl());
            db.enqueueResult(db.result(fields));assertThat(repository.pinned(project,task,id,url)).isNull();
            db.enqueueRows(1).enqueueResult(db.result(fields,new Object[]{project,task,url,sha}));
            assertThat(repository.pin(project,task,id,url,sha)).isEqualTo(sha);
            assertThat(db.executions().get(1).bindings()).containsExactly(url,sha,id,project,task);
            for(Object[] values:List.of(new Object[]{UUID.randomUUID(),task,url,sha},new Object[]{project,UUID.randomUUID(),url,sha},new Object[]{project,task,"other",sha})) {
                db.enqueueResult(db.result(fields,values));
                assertThatThrownBy(()->repository.pinned(project,task,id,url)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
            }
            db.enqueueRows(0).enqueueResult(db.result(fields,new Object[]{project,task,url,sha}));
            assertThatThrownBy(()->repository.pin(project,task,id,url,"b".repeat(40))).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
            db.verifyComplete();
        }
    }
    @Test void immutableOriginAttachChecksIdentityAndRevisionProject()throws Exception {
        UUID project=UUID.randomUUID(),revision=UUID.randomUUID();
        var origin=new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,"a".repeat(40),"b".repeat(40),"c".repeat(40),null,List.of());
        Field<?>[] fields={DSL.field("payload",JSONB.class)};
        try(var db=new JooqMockDatabase()) {
            var repository=new GitOriginRepository(db.dsl());
            repository.attach(project,revision,null);assertThat(db.executions()).isEmpty();
            db.enqueueRows(1).enqueueResult(db.result(fields,new Object[]{JSONB.valueOf(GitOriginRepository.encode(origin))})).enqueueRows(1);
            repository.attach(project,revision,origin);
            assertThat(db.lastExecution().bindings()).containsExactly(origin.manifestId(),revision,project);
            assertThat(db.lastExecution().normalizedSql()).contains("git_origin_id is null");
            db.enqueueRows(0).enqueueResult(db.result(fields,new Object[]{JSONB.valueOf(GitOriginRepository.encode(origin.published("d".repeat(40),origin.expandedTree())))}));
            assertThatThrownBy(()->repository.attach(project,revision,origin)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
            db.enqueueRows(0).enqueueResult(db.result(fields,new Object[]{JSONB.valueOf(GitOriginRepository.encode(origin))})).enqueueRows(0);
            assertThatThrownBy(()->repository.attach(project,revision,origin)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
            db.verifyComplete();
        }
    }
}
