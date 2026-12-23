package cn.rvport.backend.ai.migration;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

/**
 * 迁移状态回写（change add-migration-report-loop 任务 2.1-2.2）。
 *
 * <p>迁移终态落库时按条目 id（scannerFindingId ↔ 报告条目）向报告复核工作台条目
 * 追加迁移状态字段：{@code original_snapshot} JSONB 上合并
 * {@code migrationState}/{@code migrationRunId}——复核结论（reviewState 等）不动，
 * 由可写视图把变更投影到 report_item_migration_state，保留原始证据。
 *
 * <p>状态映射（已决事项 1）：DONE→MIGRATED、PENDING→MIGRATION_PENDING、
 * NO_WORK_NEEDED→MIGRATION_NO_WORK（独立状态，与 MIGRATED 一同退出风险计数但展示区分）、
 * 失败/取消运行全置 MIGRATION_FAILED。未参与投影条目不动（保持无字段 = NOT_MIGRATED 语义）。
 * 回写失败不阻塞迁移终态（调用方记日志，D6）。
 */
@Service
public class MigrationStatusWriter {

    private final DSLContext dsl;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    public MigrationStatusWriter(DSLContext dsl, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.dsl = dsl;
        this.mapper = mapper;
    }

    /** 条目级状态回写输入（由结果 JSON 与运行身份构成）。 */
    public record StatusEntry(String itemId, String state) {
    }

    /** 已验证发布的状态投影以版本登记；重试不能覆盖后来的回滚版本。 */
    @org.springframework.transaction.annotation.Transactional
    public void stage(UUID reportId,UUID runId,long version,Map<String,Object> publication,UUID inputSource,List<StatusEntry> entries) {
        if(version<1)throw new IllegalArgumentException("MIGRATION_RESULT_VERSION_INVALID");
        for(var entry:entries) if(!java.util.Set.of("MIGRATED","MIGRATION_NO_WORK","MIGRATION_PENDING","NOT_MIGRATED").contains(entry.state()))
            throw new IllegalArgumentException("MIGRATION_STATE_INVALID");
        var payload=new java.util.LinkedHashMap<String,Object>();payload.put("entries",entries);payload.put("publication",publication);
        payload.put("inputSourceRevisionId",inputSource.toString());
        String encoded=jsonb(payload);
        // 不能为尚未完成项目发布的模型输出登记可用投影。
        if(!Boolean.TRUE.equals(dsl.fetchOne("""
                select exists(select 1 from source_ai_validated_results v join ai_migration_runs r on r.id=v.run_id
                    where v.run_id=? and r.report_id=? and v.response is not null
                      and ((?=1 and v.response=?::jsonb) or exists(select 1 from source_migration_publications p
                        where p.run_id=r.id and p.result_version=? and p.operation_id::text=? and p.project_result_commit=?)))
                """,runId,reportId,version,jsonb(publication),version,publication.get("operationId"),publication.get("commit")).get(0,Boolean.class)))throw new IllegalStateException("MIGRATION_PUBLICATION_REQUIRED");
        dsl.execute("""
                insert into report_migration_projection_jobs(run_id,result_version,report_id,state,payload)
                values(?,?,?,'PENDING',?::jsonb) on conflict do nothing
                """,runId,version,reportId,encoded);
        var actual=dsl.fetchOne("select payload=?::jsonb as same from report_migration_projection_jobs where run_id=? and result_version=? and report_id=?",
                encoded,runId,version,reportId);
        if(actual==null || !Boolean.TRUE.equals(actual.get("same",Boolean.class)))throw new IllegalStateException("MIGRATION_PROJECTION_CONFLICT");
    }

    @org.springframework.transaction.annotation.Transactional
    public void apply(UUID reportId,UUID runId,long version) {
        var report=dsl.fetchOne("select project_id from report_review_runs where report_id=?",reportId);
        if(report==null)throw new IllegalStateException("MIGRATION_REPORT_MISSING");
        UUID project=report.get(0,UUID.class);
        dsl.fetch("select pg_advisory_xact_lock(hashtextextended('rvport-kb-context:' || cast(? as text),0))",project);
        dsl.fetch("select id from projects where id=? for update",project);
        var job=dsl.fetchOne("select state,payload from report_migration_projection_jobs where report_id=? and run_id=? and result_version=? for update",reportId,runId,version);
        if(job==null)throw new IllegalStateException("MIGRATION_PROJECTION_MISSING");
        if(!"PENDING".equals(job.get("state",String.class)))return;
        if(Boolean.TRUE.equals(dsl.fetchOne("select exists(select 1 from report_migration_projection_jobs where run_id=? and report_id=? and result_version>?)",runId,reportId,version).get(0,Boolean.class))) {
            dsl.execute("update report_migration_projection_jobs set state='SUPERSEDED',updated_at=now() where report_id=? and run_id=? and result_version=?",reportId,runId,version);return;
        }
        try {
            var payload=mapper.readTree(job.get("payload",org.jooq.JSONB.class).data());
            var publication=payload.path("publication");
            for(var entry:payload.path("entries")) {
                Map<String,Object> state=new java.util.LinkedHashMap<>();state.put("migrationState",entry.path("state").asText());
                state.put("migrationRunId",runId.toString());state.put("migrationResultVersion",version);
                state.put("migrationPublicationOperationId",publication.path("operationId").asText());
                state.put("migrationInputSourceRevisionId",payload.path("inputSourceRevisionId").asText());
                state.put("migrationResultCommit",publication.path("commit").asText());
                dsl.execute("""
                        update report_review_items_current i set original_snapshot=i.original_snapshot || ?::jsonb
                        where i.report_id=? and (i.original_snapshot->'evidence'->>'scannerFindingId'=? or i.id::text=?)
                          and not exists(select 1 from ai_migration_runs newer join ai_migration_runs current_run on current_run.id=?
                            where newer.id::text=i.original_snapshot->>'migrationRunId'
                              and (newer.created_at,newer.id)>(current_run.created_at,current_run.id))
                        """,jsonb(state),reportId,entry.path("itemId").asText(),entry.path("itemId").asText(),runId);
            }
        } catch(java.io.IOException ex) {throw new IllegalStateException("MIGRATION_PROJECTION_INVALID",ex);}
        dsl.execute("update report_review_drafts set migration_projection_version=migration_projection_version+1,version=version+1,review_revision=review_revision+1,updated_at=now() where report_id=?",reportId);
        dsl.execute("update report_migration_projection_jobs set state='APPLIED',reason_code=null,updated_at=now() where report_id=? and run_id=? and result_version=?",reportId,runId,version);
        dsl.execute("update ai_migration_runs set summary=coalesce(summary,'{}'::jsonb) || jsonb_build_object('migrationProjectionState','APPLIED','migrationProjectionVersion',?::bigint) where id=?",version,runId);
    }

    public record Pending(UUID reportId,UUID runId,long version) { }
    public List<Pending> pending() {
        return dsl.fetch("""
                select j.report_id,j.run_id,j.result_version from report_migration_projection_jobs j
                join ai_migration_runs r on r.id=j.run_id where j.state='PENDING' and r.status='SUCCEEDED'
                order by j.updated_at limit 100
                """).map(row->new Pending(row.get("report_id",UUID.class),row.get("run_id",UUID.class),row.get("result_version",Long.class)));
    }
    public void diagnostic(Pending job) {
        dsl.execute("update report_migration_projection_jobs set reason_code='MIGRATION_PROJECTION_RECOVERY_REQUIRED',updated_at=now() where run_id=? and report_id=? and result_version=? and state='PENDING'",job.runId(),job.reportId(),job.version());
    }

    public List<UUID> failedRuns() {
        return dsl.fetch("""
                select r.id from ai_migration_runs r join tasks t on t.id=r.task_id
                where r.report_id is not null and r.status in ('FAILED','CANCELLED','TIMEOUT')
                  and t.status in ('FAILED','CANCELLED','TIMEOUT') and r.summary->>'failureProjectionState' is distinct from 'APPLIED'
                order by r.created_at limit 100
                """).getValues("id",UUID.class);
    }

    @org.springframework.transaction.annotation.Transactional
    public void applyFailure(UUID runId) {
        var row=dsl.fetchOne("select r.project_id,r.report_id,r.summary from ai_migration_runs r where r.id=?",runId);
        if(row==null)return;
        UUID project=row.get("project_id",UUID.class),report=row.get("report_id",UUID.class);
        dsl.fetch("select pg_advisory_xact_lock(hashtextextended('rvport-kb-context:' || cast(? as text),0))",project);
        dsl.fetch("select id from projects where id=? for update",project);
        if(!Boolean.TRUE.equals(dsl.fetchOne("""
                select exists(select 1 from ai_migration_runs r join tasks t on t.id=r.task_id where r.id=?
                    and r.status in ('FAILED','CANCELLED','TIMEOUT') and t.status in ('FAILED','CANCELLED','TIMEOUT')
                    and r.summary->>'failureProjectionState' is distinct from 'APPLIED')
                """,runId).get(0,Boolean.class)))return;
        int changed=dsl.execute("""
                update report_review_items_current i set original_snapshot=(i.original_snapshot
                    - 'migrationPublicationOperationId' - 'migrationResultCommit' - 'migrationInputSourceRevisionId') || jsonb_build_object(
                    'migrationState','MIGRATION_FAILED','migrationRunId',?::text,'migrationResultVersion',0)
                from ai_migration_runs current_run where current_run.id=? and i.report_id=current_run.report_id
                  and (i.original_snapshot->'evidence'->>'scannerFindingId' in
                        (select jsonb_array_elements_text(coalesce(current_run.summary->'projectedItemIds','[]'::jsonb)))
                    or i.id::text in
                        (select jsonb_array_elements_text(coalesce(current_run.summary->'projectedItemIds','[]'::jsonb))))
                  and not exists(select 1 from ai_migration_runs newer where newer.id::text=i.original_snapshot->>'migrationRunId'
                    and (newer.created_at,newer.id)>(current_run.created_at,current_run.id))
                  and not exists(select 1 from report_migration_projection_jobs j where j.run_id=current_run.id and j.state='APPLIED')
                """,runId.toString(),runId);
        if(changed>0)dsl.execute("update report_review_drafts set migration_projection_version=migration_projection_version+1,version=version+1,review_revision=review_revision+1,updated_at=now() where report_id=?",report);
        dsl.execute("update ai_migration_runs set summary=coalesce(summary,'{}'::jsonb) || '{\"failureProjectionState\":\"APPLIED\"}'::jsonb where id=?",runId);
    }

    /**
     * 按运行结果回写报告条目状态。返回成功更新的条目数（诊断用）。
     * 找不到匹配条目（报告已重生成等）不报错——快照重建是最终一致器（D4）。
     * 双通道匹配：evidence.scannerFindingId（legacy/快照 stable id）或条目 id
     * （一比一投影覆写后的 UUID）；两通道覆盖新旧运行的投影身份。
     */
    public int writeStatuses(UUID reportId, UUID migrationRunId, List<StatusEntry> entries) {
        int updated = 0;
        for (StatusEntry entry : entries) {
            updated += dsl.execute("""
                    update report_review_items_current
                    set original_snapshot = original_snapshot || ?::jsonb
                    where report_id=? and (
                        original_snapshot->'evidence'->>'scannerFindingId'=?
                        or id::text=?
                    )
                    """, jsonb(Map.of(
                            "migrationState", entry.state(),
                            "migrationRunId", migrationRunId.toString())),
                    reportId, entry.itemId(), entry.itemId());
        }
        return updated;
    }

    /**
     * 失败/取消运行的整批回写：全部投影条目置 MIGRATION_FAILED。
     */
    public int writeFailed(UUID reportId, UUID migrationRunId, List<String> itemIds) {
        return writeStatuses(reportId, migrationRunId,
                itemIds.stream().map(id -> new StatusEntry(id, "MIGRATION_FAILED")).toList());
    }

    /**
     * 回滚重算（任务 2.3）：给定条目集合内，其内容已回到基线的重置为 NOT_MIGRATED；
     * migrationRunId 保留（追溯最后一次迁移尝试，spec：回滚重算场景）。
     */
    public int resetToBaseline(UUID reportId, List<String> itemIds) {
        int updated = 0;
        for (String itemId : itemIds) {
            updated += dsl.execute("""
                    update report_review_items_current
                    set original_snapshot = original_snapshot || ?::jsonb
                    where report_id=? and (original_snapshot->'evidence'->>'scannerFindingId'=? or id::text=?)
                    """, jsonb(Map.of("migrationState", "NOT_MIGRATED")),
                    reportId, itemId, itemId);
        }
        return updated;
    }

    private String jsonb(Map<String, Object> value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("MIGRATION_STATUS_JSON_INVALID", ex);
        }
    }
}
