package cn.rvport.backend.kb;

import cn.rvport.backend.artifact.ObjectStorageService;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只回收已结束任务的未发布尝试。历史回填没有 attempt，不参与清扫。 */
@Component
@ConditionalOnProperty(prefix="rvport.worker",name="enabled",havingValue="false",matchIfMissing=true)
final class KbStorageReaper {
    private final DSLContext db;
    private final ObjectStorageService storage;
    private final TransactionTemplate tx;

    KbStorageReaper(DSLContext db,ObjectStorageService storage,PlatformTransactionManager manager) {
        this.db=db;
        this.storage=storage;
        tx=new TransactionTemplate(manager);
    }

    @Scheduled(initialDelay=60000,fixedDelay=30000)
    void collect() {
        tx.executeWithoutResult(status->reapRows());
        // 仅在业务引用全部消失后将待删除对象转移到可重试队列。对象键带随机 UUID，不复用。
        db.execute("""
            with expired as (
              select a.id from stored_artifacts a
              join kb_scan_runs r on r.id=a.owner_id and r.task_id=a.task_id and r.project_id=a.project_id
              join tasks t on t.id=r.task_id
              where a.owner_type='KB_SCAN' and r.status in ('FAILED','CANCELLED')
              and t.status in ('FAILED','CANCELLED') and t.finished_at < now()-interval '24 hours'
              and a.created_at < now()-interval '24 hours'
              and not exists(select 1 from kb_scan_artifacts b where b.stored_artifact_id=a.id)
              and not exists(select 1 from kb_result_versions v where v.scan_run_id=r.id and v.state='PUBLISHED')
              and not exists(select 1 from archive_candidates c where c.resource_id=r.id or c.artifact_refs::text like '%'||a.id::text||'%')
              and not exists(select 1 from archive_items i where i.resource_id=r.id or i.artifact_refs::text like '%'||a.id::text||'%')
              and not exists(select 1 from report_snapshot_files f where f.artifact_id=a.id)
              and not exists(select 1 from report_fix_list_confirmations l where a.id in(l.json_artifact_id,l.html_artifact_id))
              order by a.created_at limit 8 for update of a,t,r skip locked
            ), removed as (
              delete from stored_artifacts where id in(select id from expired) returning id,bucket,object_key
            )
            insert into kb_expired_objects(id,bucket,object_key) select id,bucket,object_key from removed
            """);
        tx.executeWithoutResult(status->{
            for(var row:db.fetch("""
                    select e.* from kb_expired_objects e where not exists
                    (select 1 from stored_artifacts a where a.bucket=e.bucket and a.object_key=e.object_key)
                    order by e.queued_at limit 8 for update skip locked
                    """)) {
                try {
                    storage.delete(row.get("bucket",String.class),row.get("object_key",String.class));
                } catch (RuntimeException failure) {
                    db.execute("update kb_expired_objects set queued_at=now() where id=?",row.get("id"));
                    continue;
                }
                db.execute("delete from kb_expired_objects where id=?",row.get("id"));
            }
        });
    }

    void reapRows() {
        var row=db.fetchOptional("""
                select v.id from kb_result_versions v join kb_scan_runs r on r.id=v.scan_run_id
                join tasks t on t.id=r.task_id
                where v.attempt_id is not null and v.state in ('STAGING','ABANDONED')
                and t.status in ('FAILED','SUCCEEDED','CANCELLED') and t.finished_at<now()-interval '24 hours'
                and v.updated_at<now()-interval '24 hours'
                and not exists(select 1 from report_snapshot_sources s where s.kb_version=v.id)
                and not exists(select 1 from report_snapshot_items i where i.kb_version=v.id)
                and not exists(select 1 from findings f where f.storage_version=v.id)
                order by v.updated_at limit 1 for update of v,t skip locked
                """);
        if(row.isEmpty()) return;
        UUID id=row.get().get("id",UUID.class);
        db.execute("update kb_result_versions set state='ABANDONED' where id=?",id);
        int count=db.execute("""
                delete from kb_evidence_entities where ctid in (
                    select ctid from kb_evidence_entities where version_id=? limit 500
                )
                """,id);
        if(count==0) db.execute("delete from kb_result_versions where state='ABANDONED' and id=?",id);
    }
}
