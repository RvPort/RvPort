package cn.rvport.backend.report.review;

import cn.rvport.backend.kb.*;
import cn.rvport.backend.kb.runtime.KbResultStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** API 完成扩表后自动补扫。每个租约一次只写一个版本，失败实体须定向重试。 */
@Component
@ConditionalOnProperty(prefix="rvport.worker",name="enabled",havingValue="false",matchIfMissing=true)
public class ResultStorageMigration {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ResultStorageMigration.class);
    private final DSLContext db;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final LegacyResultStream legacy;
    private final ReviewWorkspaceRepository reviews;
    record Job(boolean report,UUID id,UUID version,UUID lease,String source,long ordinal) {}
    public ResultStorageMigration(DSLContext db,PlatformTransactionManager manager,ObjectMapper mapper,ReviewWorkspaceRepository reviews) {
        this.db=db;
        this.mapper=mapper;
        this.tx=new TransactionTemplate(manager);
        legacy=new LegacyResultStream(db,mapper);
        this.reviews=reviews;
    }

    @Scheduled(initialDelay=5000,fixedDelay=10000)
    public void tick() {
        discover();
        var job=claim();
        if(job==null) return;
        try {
            if(job.report) report(job); else scan(job);
            LOG.info("RESULT_STORAGE_MIGRATED entity={} version={}",job.id,job.version);
        } catch (Exception ex) {
            String reason=ex instanceof IOException?"LEGACY_SOURCE_INVALID":"LEGACY_STORAGE_FAILED";
            db.execute("""
                    update result_storage_migrations set phase='FAILED',error_code=?,lease_until=null,updated_at=now()
                    where version_id=? and lease_id=? and phase='RUNNING'
                    """,reason,job.version,job.lease);
            LOG.warn("RESULT_STORAGE_MIGRATION_FAILED entity={} reason={} type={}",job.id,reason,ex.getClass().getSimpleName());
        }
    }

    void discover() {
        db.execute("""
                insert into result_storage_migrations(entity_type,entity_id,source_version)
                select 'SCAN',s.id,s.xmin::text from kb_scan_runs s
                where s.status='SUCCEEDED' and not exists(select 1 from kb_result_versions v where v.scan_run_id=s.id and v.state='PUBLISHED')
                and not exists(select 1 from result_storage_migrations m where m.entity_type='SCAN' and m.entity_id=s.id
                and m.source_version=s.xmin::text)
                order by s.project_id,s.id limit 25 on conflict do nothing
                """);
        db.execute("""
                insert into result_storage_migrations(entity_type,entity_id,source_version)
                select 'REPORT',r.report_id,r.xmin::text from report_review_runs r join reports p on p.id=r.report_id
                where not r.active and p.status='SUCCEEDED'
                and not exists(select 1 from report_storage_versions v where v.report_id=r.report_id and v.state='PUBLISHED')
                and not exists(select 1 from result_storage_migrations m where m.entity_type='REPORT' and m.entity_id=r.report_id
                and m.source_version=r.xmin::text)
                order by r.project_id,r.report_id limit 25 on conflict do nothing
                """);
    }

    Job claim() {
        return db.fetchOptional("""
            with next as (select version_id from result_storage_migrations m
                where target_format=2 and (phase='PENDING' or (phase='RUNNING' and lease_until<now()))
                and (entity_type='SCAN' or not exists(select 1 from result_storage_migrations s
                    where s.entity_type='SCAN' and s.phase in ('PENDING','RUNNING')))
                order by entity_type desc,updated_at,entity_id for update skip locked limit 1)
            update result_storage_migrations m set phase='RUNNING',lease_id=gen_random_uuid(),lease_until=now()+interval '5 minutes',
                updated_at=now(),error_code=null from next where m.version_id=next.version_id returning m.*
            """).map(row->new Job("REPORT".equals(row.get("entity_type")),row.get("entity_id",UUID.class),
                    row.get("version_id",UUID.class),row.get("lease_id",UUID.class),row.get("source_version",String.class),
                    row.get("last_ordinal",Long.class))).orElse(null);
    }

    void fence(Job job) {
        if (db.execute("""
                update result_storage_migrations set lease_until=now()+interval '5 minutes',updated_at=now()
                where version_id=? and lease_id=? and phase='RUNNING' and lease_until>now()
                """,job.version,job.lease)!=1) throw new IllegalStateException("MIGRATION_LEASE_LOST");
    }

    void finish(Job job,long count) {
        if(db.execute("""
                update result_storage_migrations set phase='DONE',lease_until=null,updated_at=now(),
                migrated_count=?,last_ordinal=? where version_id=? and lease_id=? and phase='RUNNING'
                """,count,count-1,job.version,job.lease)!=1) throw new IllegalStateException("MIGRATION_LEASE_LOST");
    }

    void scan(Job job) throws IOException {
        tx.executeWithoutResult(s->{
            fence(job);
            db.execute("""
                insert into kb_result_versions(id,project_id,source_revision_id,scan_run_id,state)
                select ?,project_id,source_revision_id,id,'STAGING' from kb_scan_runs where id=? and xmin::text=?
                on conflict(id) do nothing
                """,job.version,job.id,job.source);
        });
        long n=job.ordinal+1;
        while(true) {
            var rows=db.fetch("""
                    select f.id,f.project_id,f.source_revision_id,f.rule_id,f.category,f.severity,f.title,f.description,
                    f.file_path,f.line_start,f.line_end,f.symbol,f.suggestion,f.fingerprint,f.evidence-'finding' as meta,
                    f.xmin::text as source_stamp
                    from findings f where f.scan_run_id=? order by f.id limit 32 offset ?
                    """,job.id,n);
            if (rows.isEmpty()) break;
            for(var row:rows) move(job,row,n++);
        }
        long total=n;
        new KbScanRepository(db,mapper).validateStorage(job.version);
        tx.executeWithoutResult(s->{
            fence(job);
            if(db.execute("""
                    update kb_result_versions v set state='PUBLISHED',finding_count=?,updated_at=now(),
                    occurrence_count=(select coalesce(sum(occurrence_count),0) from kb_finding_index where version_id=v.id)
                    from kb_scan_runs r where v.id=? and v.state='STAGING' and v.scan_run_id=r.id and r.xmin::text=?
                      and r.status='SUCCEEDED' and (select count(*) from findings where scan_run_id=r.id)=?
                      and (select count(*) from kb_finding_index where version_id=v.id)=?
                    """,total,job.version,job.source,total,total)!=1) throw new IllegalStateException("LEGACY_SOURCE_CHANGED");
            finish(job,total);
        });
    }

    @SuppressWarnings("unchecked")
    void move(Job job,Record row,long ordinal) throws IOException {
        UUID id=row.get("id",UUID.class);
        var meta=mapper.readValue(row.get("meta",JSONB.class).data(),Map.class);
        var input=new KbFindingInput(row.get("project_id",UUID.class),job.id,row.get("source_revision_id",UUID.class),
                row.get("rule_id",String.class),row.get("category",String.class),row.get("severity",String.class),
                row.get("title",String.class),row.get("description",String.class),row.get("file_path",String.class),
                row.get("line_start",Integer.class),row.get("line_end",Integer.class),row.get("symbol",String.class),
                meta,row.get("suggestion",String.class),row.get("fingerprint",String.class));
        tx.executeWithoutResult(s->{
            fence(job);
            db.execute("delete from kb_evidence_entities where version_id=? and finding_id=?",job.version,id);
        });
        var batch=new KbWriteBatch(values->tx.executeWithoutResult(s->{fence(job);KbWriteBatch.write(db,values);}));
        var stream=new KbResultStream(mapper,(k,v)->v,batch,job.version);
        var item=legacy.read(id,false,parser->stream.finding(parser,id,f->input));
        if (meta.get("occurrenceCount") instanceof Number count && count.longValue()!=item.count())
            throw new IOException("LEGACY_OCCURRENCE_MISMATCH");
        batch.flush();
        tx.executeWithoutResult(s->{
            fence(job);
            var index=new KbWriteBatch(values->KbWriteBatch.write(db,values));
            new KbEvidenceRows(job.version,id,index).index(ordinal,input,item.count(),item.hash());
            index.flush();
            if (db.execute("""
                    update kb_finding_index i set legacy_sha256=evidence_sha256 from findings f
                    where i.version_id=? and i.finding_id=? and f.id=i.finding_id and f.xmin::text=?
                    """,job.version,id,row.get("source_stamp"))!=1) throw new IllegalStateException("LEGACY_ROW_CHANGED");
            db.execute("""
                    update result_storage_migrations set last_ordinal=?,migrated_count=? where version_id=? and lease_id=?
                    """,ordinal,ordinal+1,job.version,job.lease);
        });
    }

    void report(Job job) throws IOException {
        Record run=db.fetchSingle("select project_id,source_revision_id from report_review_runs where report_id=? and xmin::text=?",
                job.id,job.source);
        UUID project=run.get("project_id",UUID.class),source=run.get("source_revision_id",UUID.class);
        var before=reviews.draft(job.id);
        var manifest=legacy.manifest(job.id,project,source,(finding,hash,file)->
                freezeEvidence(job,project,source,finding,hash,file));
        tx.executeWithoutResult(s->{
            reviews.lockProject(project);
            fence(job);
            if(!project.equals(manifest.projectId()) || !source.equals(manifest.sourceRevisionId())
                    || !before.equals(reviews.draft(job.id)) || db.fetch("""
                    select 1 from report_review_runs where report_id=? and xmin::text=? and not active for update
                    """,job.id,job.source).isEmpty()) throw new IllegalStateException("LEGACY_REPORT_CHANGED");
            new ReportSnapshotStore(db,mapper).freeze(job.id,job.version,manifest);
            db.execute("""
                    insert into report_item_migration_state(report_id,item_id,run_id,projection_version,state,result_version,
                        publication_operation_id,input_source_revision_id,result_commit)
                    select report_id,id,(original_snapshot->>'migrationRunId')::uuid,1,
                        original_snapshot->>'migrationState',original_snapshot->>'migrationResultVersion',
                        original_snapshot->>'migrationPublicationOperationId',(original_snapshot->>'migrationInputSourceRevisionId')::uuid,
                        original_snapshot->>'migrationResultCommit' from report_review_items
                    where report_id=? and original_snapshot->>'migrationState' is not null
                    on conflict(report_id,item_id) do nothing
                    """,job.id);
            finish(job,manifest.items().size());
        });
    }

    /** 与扫描不等价的内容只从原报告拆出。每次重试复用核对完成的版本。 */
    LegacyResultStream.Ref freezeEvidence(Job job,UUID project,UUID source,UUID finding,String hash,
            java.nio.file.Path file) throws IOException {
        UUID id=UUID.nameUUIDFromBytes((job.version+":"+finding+":"+hash).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var ref=new LegacyResultStream.Ref(id,hash);
        if(db.fetchOptional("""
                select 1 from kb_result_versions where id=? and frozen_report_id=? and state='PUBLISHED' and logical_sha256=?
                """,id,job.id,hash).isPresent()) return ref;
        tx.executeWithoutResult(s->{
            fence(job);
            db.execute("delete from kb_result_versions where id=? and frozen_report_id=? and state='STAGING'",id,job.id);
            db.execute("""
                    insert into kb_result_versions(id,project_id,source_revision_id,frozen_report_id,state)
                    values (?,?,?,?,'STAGING')
                    """,id,project,source,job.id);
        });
        var batch=new KbWriteBatch(rows->tx.executeWithoutResult(s->{fence(job);KbWriteBatch.write(db,rows);}));
        try(var parser=mapper.getFactory().createParser(file.toFile())) {
            parser.nextToken();
            var item=new KbResultStream(mapper,(k,v)->v,batch,id).finding(parser,finding,f->
                    new KbFindingInput(project,null,source,Objects.toString(f.id(),finding.toString()),
                            "HISTORICAL","UNKNOWN","历史报告证据",null,null,null,null,null,Map.of(),null,hash));
            if(!hash.equals(item.hash())) throw new IOException("LEGACY_HASH_MISMATCH");
            new KbEvidenceRows(id,finding,batch).index(0,item.input(),item.count(),hash);
            batch.flush();
            new KbScanRepository(db,mapper).validateStorage(id);
            tx.executeWithoutResult(s->{
                fence(job);
                if(db.execute("""
                        update kb_result_versions set state='PUBLISHED',logical_sha256=?,finding_count=1,occurrence_count=?
                        where id=? and state='STAGING' and frozen_report_id=?
                        """,hash,item.count(),id,job.id)!=1) throw new IllegalStateException("LEGACY_SNAPSHOT_CONFLICT");
            });
        }
        return ref;
    }
}
