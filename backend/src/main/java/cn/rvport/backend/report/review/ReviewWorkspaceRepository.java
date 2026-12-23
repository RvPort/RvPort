package cn.rvport.backend.report.review;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

/** 所有写操作由服务层项目锁和同一事务串行化；SQL 中的用户值一律参数绑定。 */
@Repository
public class ReviewWorkspaceRepository {
    private final DSLContext dsl;
    private final ObjectMapper mapper;
    public ReviewWorkspaceRepository(DSLContext dsl, ObjectMapper mapper) { this.dsl = dsl; this.mapper = mapper; }

    public record Draft(UUID reportId, UUID projectId, UUID sourceRevisionId, String contextHash,
            String publishState, long version, long reviewRevision, boolean writable,
            UUID currentConfirmationId, UUID previousConfirmationId,long migrationProjectionVersion) {
        public Draft(UUID reportId,UUID projectId,UUID sourceRevisionId,String contextHash,String publishState,long version,
                long reviewRevision,boolean writable,UUID currentConfirmationId,UUID previousConfirmationId) {
            this(reportId,projectId,sourceRevisionId,contextHash,publishState,version,reviewRevision,writable,currentConfirmationId,previousConfirmationId,0);
        }
    }

    public void lockProject(UUID projectId) {
        dsl.fetch("select pg_advisory_xact_lock(hashtextextended('rvport-kb-context:' || cast(? as text),0))",projectId);
        dsl.fetch("select id from projects where id = ? for update", projectId);
    }

    public Map<UUID,cn.rvport.backend.migration.NodeReportInclusionState> includedSourceRefs(UUID project, UUID source,
            String contextHash, String sourceType, List<UUID> ids) {
        var matches = dsl.fetch("""
                select i.source_ref_id,r.report_id from report_review_runs r join report_review_items i using(report_id)
                where r.project_id=? and r.source_revision_id=? and r.context_hash=? and r.publish_state='CURRENT'
                and i.source_type=? and i.source_ref_id=any(?::uuid[])
                """, project, source, contextHash, sourceType, ids.toArray(UUID[]::new));
        return matches.intoMap(row -> row.get("source_ref_id", UUID.class), row ->
                new cn.rvport.backend.migration.NodeReportInclusionState(true, row.get("report_id", UUID.class)));
    }

    public Optional<UUID> currentReport(UUID projectId) {
        return dsl.fetchOptional("select report_id from report_review_runs where project_id=? and publish_state='CURRENT'",projectId)
                .map(row->row.get("report_id",UUID.class));
    }
    public Optional<UUID> latestGeneration(UUID projectId) {
        return dsl.fetchOptional("select report_id from report_review_runs where project_id=? order by generation_sequence desc limit 1",projectId)
                .map(row->row.get("report_id",UUID.class));
    }
    public Optional<Map<String,Object>> runSummary(UUID report) {
        return dsl.fetchOptional("""
                select r.report_id,r.source_revision_id,r.generation_sequence,r.publish_state,r.mode,r.ai_summary,
                  p.task_id,p.status,p.title,p.created_at,d.version as draft_version,d.review_revision
                from report_review_runs r join reports p on p.id=r.report_id
                left join report_review_drafts d on d.report_id=r.report_id where r.report_id=?
                """,report).map(this::map);
    }
    public boolean activeGeneration(UUID projectId) {
        return Boolean.TRUE.equals(dsl.fetchOne("select exists(select 1 from report_review_runs where project_id=? and active) as present",projectId).get("present",Boolean.class));
    }
    public record Generation(UUID reportId, UUID taskId, cn.rvport.backend.task.TaskStatus status) { }

    /** 只读取当前输入身份，旧源码或旧 Context 的活动任务不能抢占导航。 */
    public Optional<Generation> currentGeneration(UUID projectId, UUID sourceRevisionId, String contextHash) {
        return dsl.fetchOptional("""
                select r.report_id,p.task_id,p.status from report_review_runs r
                join reports p on p.id=r.report_id
                where r.project_id=? and r.source_revision_id=? and r.context_hash=?
                order by r.generation_sequence desc limit 1
                """,projectId,sourceRevisionId,contextHash)
                .map(row -> new Generation(row.get("report_id",UUID.class),row.get("task_id",UUID.class),
                        cn.rvport.backend.task.TaskStatus.valueOf(row.get("status",String.class))));
    }
    public void createRun(UUID reportId,ReportReviewManifest manifest,UUID actor,cn.rvport.backend.modelprofile.ModelExecutionSelection model) {
        if (!dsl.fetch("""
                select 1 from worker_instances where status='ONLINE' and concurrency_limit>0
                and last_heartbeat_at>=now()-interval '60 seconds'
                and metadata->>'resultStorage' is distinct from '2' limit 1
                """).isEmpty()) {
            throw new cn.rvport.backend.common.error.ApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "REPORT_STORAGE_WORKER_INCOMPATIBLE","请先升级在线 Worker / Upgrade online workers before creating reports");
        }
        UUID version=UUID.randomUUID();
        dsl.execute("""
                insert into report_review_runs(report_id,project_id,source_revision_id,mode,context_hash,manifest,
                  configuration_user_id,model_profile_id,agent_runtime_id,base_report_id,base_review_revision,generation_sequence)
                select ?,?,?,?,?,?::jsonb,?,?,?,?,?,coalesce(max(generation_sequence),0)+1 from report_review_runs where project_id=?
                """,reportId,manifest.projectId(),manifest.sourceRevisionId(),manifest.mode().name(),manifest.contextHash(),json(Map.of("format",2,"version",version,"itemCount",manifest.items().size())),
                actor,model==null?null:model.modelProfileId(),model==null?null:model.agentRuntimeId(),manifest.baseReportId(),
                manifest.baseReviewRevision(),manifest.projectId());
        new ReportSnapshotStore(dsl,mapper).freeze(reportId,version,manifest);
    }
    public boolean matchesExecution(UUID report, UUID actor, cn.rvport.backend.modelprofile.ModelExecutionSelection model) {
        if(actor==null || model!=null && !actor.equals(model.configurationUserId())) return false;
        return Boolean.TRUE.equals(dsl.fetchOne("""
                select exists(select 1 from report_review_runs where report_id=? and configuration_user_id=?
                    and model_profile_id is not distinct from ?::uuid and agent_runtime_id is not distinct from ?::uuid) as matches
                """,report,actor,model==null?null:model.modelProfileId(),model==null?null:model.agentRuntimeId()).get("matches",Boolean.class));
    }

    public ReportReviewManifest manifest(UUID reportId) {
        var row=dsl.fetchOptional("""
                select case when s.id is null then r.manifest else s.header end as manifest,s.id as format_version
                from report_review_runs r left join report_storage_versions s on s.report_id=r.report_id and s.state='PUBLISHED'
                where r.report_id=?
                """,reportId)
                .orElseThrow(ReviewWorkspaceService::unavailable);
        try {
            if (row.field("format_version")!=null && row.get("format_version") instanceof UUID version)
                return new ReportSnapshotStore(dsl,mapper).load(version,row.get("manifest",JSONB.class));
            return mapper.readValue(row.get("manifest",JSONB.class).data(),ReportReviewManifest.class);
        }
        catch(java.io.IOException ex) { throw new IllegalStateException("REPORT_MANIFEST_INVALID",ex); }
    }
    public Optional<UUID> reportProject(UUID reportId) {
        return dsl.fetchOptional("select project_id from reports where id=?",reportId).map(row->row.get("project_id",UUID.class));
    }
    public void finish(UUID reportId,String publishState,Map<String,?> aiSummary) {
        dsl.execute("update report_review_runs set active=false,publish_state=?,ai_summary=?::jsonb where report_id=?",publishState,json(aiSummary),reportId);
    }
    public void supersede(UUID projectId) {
        dsl.execute("""
                update report_review_drafts set writable=false where report_id in
                (select report_id from report_review_runs where project_id=? and publish_state='CURRENT')
                """,projectId);
        dsl.execute("update report_review_runs set publish_state='HISTORICAL_SUPERSEDED' where project_id=? and publish_state='CURRENT'",projectId);
    }
    public void initializeDraft(UUID reportId,boolean writable,List<ReviewItemSnapshot> items,List<AiReviewValidator.Result> results) {
        dsl.execute("insert into report_review_drafts(report_id,writable) values(?,?)",reportId,writable);
        Map<UUID,AiReviewValidator.Result> ai=new java.util.HashMap<>(); results.forEach(result->ai.put(result.inputId(),result));
        for(var item:items) {
            var result = ai.get(item.id());
            var state = item.decision().state();
            if (state == ReviewState.PENDING_REVIEW && result != null
                    && result.verdict() == AiReviewValidator.Verdict.CONFIRMED_ISSUE) {
                state = ReviewState.TO_FIX;
            }
            dsl.execute("""
                    insert into report_review_items(id,report_id,origin,source_type,source_run_id,source_ref_id,identity_hash,evidence_hash,
                      original_snapshot,ai_review,review_state,restore_state,exclusion_reason,exclusion_reason_en,title,title_en,
                      file_key,relative_path,start_line,start_column,end_line,end_column,source_content_hash,snippet_hash,
                      manual_details,inheritance,created_by)
                    values(?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?)
                    """,item.id(),reportId,item.origin(),item.sourceType(),item.sourceRunId(),item.sourceRefId(),item.identityHash(),item.evidenceHash(),
                    json(item.originalSnapshot()),result == null ? null : json(result),state.name(),
                    item.decision().restoreState()==null?null:item.decision().restoreState().name(),item.decision().exclusionReason(),item.exclusionReasonEn(),
                    item.title(),item.titleEn(),item.fileKey(),item.relativePath(),item.startLine(),item.startColumn(),item.endLine(),item.endColumn(),
                    item.sourceContentHash(),item.snippetHash(),item.manualDetails()==null?null:json(item.manualDetails()),json(item.inheritance()),item.createdBy());
        }
    }

    public Optional<Draft> draft(UUID reportId) {
        return dsl.fetchOptional("""
                select r.report_id, r.project_id, r.source_revision_id, r.context_hash, r.publish_state,
                       d.version, d.review_revision, d.writable, d.current_confirmation_id, d.previous_confirmation_id,d.migration_projection_version
                from report_review_runs r join report_review_drafts d on d.report_id=r.report_id
                where r.report_id=?
                """, reportId).map(r -> new Draft(r.get("report_id",UUID.class),r.get("project_id",UUID.class),
                    r.get("source_revision_id",UUID.class),r.get("context_hash",String.class),r.get("publish_state",String.class),
                    r.get("version",Long.class),r.get("review_revision",Long.class),r.get("writable",Boolean.class),
                    r.get("current_confirmation_id",UUID.class),r.get("previous_confirmation_id",UUID.class),
                    r.get("migration_projection_version",Long.class)==null?0:r.get("migration_projection_version",Long.class)));
    }

    // 自动分流不产生人工事件。人工处置、显式确认或上次可靠继承才可作为下一版的人工决定。
    private static final String MANUAL_DECISION = """
                (i.origin='MANUAL' or i.inheritance @> '{"manualDecision":true}'::jsonb
                or exists (select 1 from report_review_events e where e.report_id=i.report_id and e.item_id=i.id)
                or exists (select 1 from report_fix_list_items f where f.report_id=i.report_id and f.item_id=i.id
                           and f.review_state=i.review_state)) as has_manual_decision
            """;
    private static final String SELECT_ITEMS = """
            select i.*, p.display_evidence,p.display_evidence_origin,
                (p.item_id is null or s.ready is distinct from true or s.schema_version is distinct from 1) as query_projection_missing,
            """ + MANUAL_DECISION + """
            from report_review_items_current i left join report_item_query_projections p on p.report_id=i.report_id and p.item_id=i.id
                left join report_query_projection_state s on s.report_id=i.report_id where i.report_id=?
            """;

    /** 发布/补齐持有项目锁，已有 manifest 对象只展开一次。 */
    public void rebuildProjection(UUID report,ReportReviewManifest manifest) {
        dsl.execute("insert into report_query_projection_state(report_id,schema_version,ready) values(?,1,false) on conflict(report_id) do update set ready=false",report);
        Map<?,?> fixed=manifest.displayEvidence()!=null && manifest.displayEvidence().get("items") instanceof Map<?,?> values?values:Map.of();
        UUID after=null;
        while(true) {
            var rows=dsl.fetch("select i.* from report_review_items_current i where report_id=? and (?::uuid is null or id>?) order by id limit 100",report,after,after);
            if(rows.isEmpty()) break;
            for(var row:rows) {
                var item=mapProjection(row);
                item.put("displayEvidence",fixed.get(item.get("id").toString()));
                decorate(item);
                saveProjection(report,UUID.fromString(item.get("id").toString()),item);
            }
            after=rows.getLast().get("id",UUID.class);
        }
        dsl.execute("update report_query_projection_state set schema_version=1,ready=true,file_count=? where report_id=?",manifest.source().files().size(),report);
    }

    private void saveProjection(UUID report,UUID id,Map<String,Object> item) {
        var p=ReviewQueryProjection.from(item);
        dsl.execute("""
                insert into report_item_query_projections(report_id,item_id,display_evidence,display_evidence_origin,
                    search_segments,risk_level,finding_kind,risk_rank,path_order,title_order,state_order,created_order)
                values(?,?,?::jsonb,?,?::text[],?,?,?,?,?,?,?) on conflict(report_id,item_id) do update set
                    display_evidence=excluded.display_evidence,display_evidence_origin=excluded.display_evidence_origin,
                    search_segments=excluded.search_segments,risk_level=excluded.risk_level,finding_kind=excluded.finding_kind,
                    risk_rank=excluded.risk_rank,path_order=excluded.path_order,title_order=excluded.title_order,
                    state_order=excluded.state_order,created_order=excluded.created_order
                """,report,id,json(p.evidence()),p.evidenceOrigin(),p.segments(),p.risk(),p.kind(),p.rank(),p.path(),p.title(),p.state(),p.created());
    }

    private void refreshProjection(UUID report,UUID id) {
        var row=dsl.fetchOptional(SELECT_ITEMS+" and i.id=?",report,id).orElseThrow();
        var item=mapProjection(row);item.remove("queryProjectionMissing");decorate(item);
        saveProjection(report,id,item);
        dsl.execute("update report_query_projection_state set ready=true where report_id=?",report);
    }

    // (report_id,item_id) 同时是投影主键和指向原条目的外键。单个快照内，
    // 等量即可证明无缺项，避免新报告统计信息尚未刷新时对整个视图作嵌套反连接。
    public boolean projectionReady(UUID report) {
        return Boolean.TRUE.equals(dsl.fetchOne("""
                select exists(select 1 from report_query_projection_state s where report_id=? and ready and schema_version=1
                  and file_count=(select count(*) from report_file_contexts f where f.report_id=s.report_id)
                  and (select count(*) from report_review_items i where i.report_id=s.report_id)
                    = (select count(*) from report_item_query_projections p where p.report_id=s.report_id)) as ready
                """,report).get("ready",Boolean.class));
    }

    public void requireProjection(UUID report) {
        if(!projectionReady(report)) throw projectionUnavailable();
    }

    public ReviewItemQuery.Result page(UUID report,ReviewItemQuery query) {
        var sql=ReviewQuerySql.from(report,query);
        requireProjection(report);
        String join=" from report_review_items_current i join report_item_query_projections p on p.report_id=i.report_id and p.item_id=i.id where ";
        var counts=dsl.fetchOne("""
                select count(*) as total,count(*) filter(where i.review_state='PENDING_REVIEW') as pending,
                    count(*) filter(where i.review_state='TO_FIX') as to_fix,count(*) filter(where i.review_state='EXCLUDED') as excluded,
                    count(*) filter(where i.origin='MANUAL') as manual
                """+join+sql.where(),sql.bindings().toArray());
        var rows=dsl.fetch("select i.*,p.display_evidence,p.display_evidence_origin,"+MANUAL_DECISION+join+sql.where()
                +" order by "+sql.order()+" limit ? offset ?",sql.pageBindings()).map(this::map);
        var summary=counts(counts);
        return new ReviewItemQuery.Result(cn.rvport.backend.common.web.PageResponse.of(rows,sql.page(),sql.size(),summary.get("total")),summary);
    }

    public List<cn.rvport.backend.report.ReportFileContextView> sourceFiles(UUID report) {
        return dsl.fetch("select * from report_file_contexts where report_id=? order by relative_path collate \"C\"",report).map(row->
                new cn.rvport.backend.report.ReportFileContextView(row.get("id",UUID.class),report,row.get("source_revision_id",UUID.class),
                    row.get("file_key",String.class),row.get("relative_path",String.class),row.get("content_hash",String.class),
                    row.get("total_lines",Integer.class),row.get("artifact_id",UUID.class),Boolean.TRUE.equals(row.get("context_available",Boolean.class)),
                    row.get("unavailable_reason",String.class),row.get("created_at",OffsetDateTime.class)));
    }

    public Optional<cn.rvport.backend.report.ReportFileContextView> sourceFile(UUID report,String key) {
        return new cn.rvport.backend.report.ReportOrganizationRepository(dsl,mapper).findFileContext(report,key);
    }

    public List<Map<String,Object>> fileCounts(UUID report) {
        return dsl.fetch("""
                select file_key,relative_path,review_state,count(*) as count from report_review_items
                where report_id=? and file_key is not null group by file_key,relative_path,review_state
                """,report).map(this::mapProjection);
    }

    /** 继承只需要人工事实和迁移标量，不能逐项解压报告的展示快照。 */
    public List<Map<String,Object>> inheritanceItems(UUID reportId) {
        return dsl.fetch("""
                select i.id,i.origin,i.identity_hash,i.evidence_hash,i.review_state,i.restore_state,
                    i.source_ref_id, i.original_snapshot#>>'{evidence,evidenceSha256}' as fixed_kb_hash,
                    i.exclusion_reason,i.exclusion_reason_en,i.title,i.title_en,i.relative_path,
                    i.start_line,i.start_column,i.end_line,i.end_column,i.source_content_hash,
                    i.snippet_hash,i.manual_details,i.created_by,
                    case when i.origin='MANUAL' then i.original_snapshot
                         else jsonb_strip_nulls(jsonb_build_object(
                           'migrationState',i.original_snapshot->'migrationState',
                           'migrationRunId',i.original_snapshot->'migrationRunId',
                           'migrationResultVersion',i.original_snapshot->'migrationResultVersion',
                           'migrationPublicationOperationId',i.original_snapshot->'migrationPublicationOperationId',
                           'migrationInputSourceRevisionId',i.original_snapshot->'migrationInputSourceRevisionId',
                           'migrationResultCommit',i.original_snapshot->'migrationResultCommit')) end as original_snapshot,
                """ + MANUAL_DECISION + """
                from report_review_items_current i where i.report_id=? order by i.created_at,i.id
                """, reportId).map(this::mapProjection);
    }

    /** 迁移输入保留原始扫描事实，不加载报告展示 manifest，也不补算展示字段。 */
    public List<Map<String,Object>> migrationItems(UUID reportId) {
        return dsl.fetch("""
                select i.id,i.origin,i.source_type,i.source_ref_id,i.original_snapshot,
                    i.title,i.relative_path,i.start_line,i.end_line,i.review_state,r.project_id
                from report_review_items_current i join report_review_runs r on r.report_id=i.report_id
                where i.report_id=? order by i.created_at,i.id
                """,reportId).map(this::mapProjection);
    }

    /** 创建 >0 门：非 EXCLUDED 条目数（人工复核为唯一过滤器，spec §5）。 */
    public long migrationItemCount(UUID reportId) {
        return dsl.fetchOne("""
                select count(*) as total from report_review_items
                where report_id=? and review_state<>'EXCLUDED'
                """,reportId).get("total",Long.class);
    }

    /** 迁移就绪计数（spec：迁移 readiness SHALL 依赖真实投影资格，用轻量查询）。 */
    public record MigrationReadinessCounts(long selectedCount,long projectableCount,long blockedCount) { }

    /**
     * 轻量迁移就绪计数：selected=全部条目；projectable=非 EXCLUDED 条数（唯一过滤是人工排除）；
     * blocked=两者差。资格规则已收敛到适配层（{@code AiMigrationReportItems.adapt}）。
     */
    public MigrationReadinessCounts migrationReadinessCounts(UUID reportId) {
        Record row=dsl.fetchOne("""
                select count(*) as selected,
                    count(*) filter(where review_state<>'EXCLUDED') as projectable
                from report_review_items where report_id=?
                """,reportId);
        long selected=row.get("selected",Long.class),projectable=row.get("projectable",Long.class);
        return new MigrationReadinessCounts(selected,projectable,selected-projectable);
    }


    public Optional<Map<String,Object>> item(UUID reportId, UUID itemId) {
        return dsl.fetchOptional(SELECT_ITEMS + " and i.id=?",reportId,itemId).map(this::map);
    }

    public void insertManual(Draft draft, UUID id, UUID actor, ManualReviewItemRequest request,
            cn.rvport.backend.report.ReportFileContextView file, SourceSelection.Selected selected, Map<String,Object> details) {
        dsl.execute("""
                insert into report_review_items(id,report_id,origin,identity_hash,evidence_hash,original_snapshot,
                  review_state,title,title_en,file_key,relative_path,start_line,start_column,end_line,end_column,
                  source_content_hash,snippet_hash,manual_details,created_by)
                values(?,?,'MANUAL',?,?,?::jsonb,'TO_FIX',?,?,?,?,?,?,?,?,?,?,?::jsonb,?)
                """,id,draft.reportId(),id.toString(),selected.snippetHash(),json(details),request.title()==null?"人工补充："+file.relativePath()+":"+request.range().startLine():request.title(),
                request.titleEn()==null?(request.title()==null?"Manual finding: "+file.relativePath()+":"+request.range().startLine():"Manual finding (original): "+request.title()):request.titleEn(),file.fileKey(),file.relativePath(),request.range().startLine(),
                request.range().startColumn(),request.range().endLine(),request.range().endColumn(),file.contentHash(),
                selected.snippetHash(),json(details),actor);
        refreshProjection(draft.reportId(),id);
    }

    public List<Map<String,Object>> items(UUID reportId) {
        return dsl.fetch(SELECT_ITEMS + " order by i.created_at,i.id",reportId).map(this::map);
    }

    public Map<String,Long> summary(UUID reportId) {
        Record row = dsl.fetchOne("""
                select count(*) as total,
                    count(*) filter(where review_state='PENDING_REVIEW') as pending,
                    count(*) filter(where review_state='TO_FIX') as to_fix,
                    count(*) filter(where review_state='EXCLUDED') as excluded,
                    count(*) filter(where origin='MANUAL') as manual
                from report_review_items where report_id=?
                """,reportId);
        return counts(row);
    }

    private Map<String,Long> counts(Record row) {
        return Map.of("total",row.get("total",Long.class),"pendingReviewCount",row.get("pending",Long.class),
                "toFixCount",row.get("to_fix",Long.class),"excludedCount",row.get("excluded",Long.class),
                "manualCount",row.get("manual",Long.class));
    }

    public void updateDecision(UUID reportId, UUID itemId, ReviewDecision decision, String reasonEn) {
        dsl.execute("""
                update report_review_items set review_state=?,restore_state=?,exclusion_reason=?,exclusion_reason_en=?
                where report_id=? and id=?
                """, decision.state().name(),decision.restoreState()==null?null:decision.restoreState().name(),
                decision.exclusionReason(),reasonEn,reportId,itemId);
        refreshProjection(reportId,itemId);
    }

    public boolean advanceDraft(UUID reportId, long expectedVersion) {
        return dsl.execute("""
                update report_review_drafts set version=version+1,review_revision=review_revision+1,
                    previous_confirmation_id=coalesce(current_confirmation_id,previous_confirmation_id),
                    current_confirmation_id=null,updated_at=now()
                where report_id=? and version=? and writable
                """,reportId,expectedVersion)==1;
    }

    public void event(UUID reportId, UUID itemId, UUID actorId, String action, long version,
            Map<String,?> before, Map<String,?> after) {
        dsl.execute("""
                insert into report_review_events(report_id,item_id,actor_id,action,draft_version,before_value,after_value)
                values(?,?,?,?,?,?::jsonb,?::jsonb)
                """,reportId,itemId,actorId,action,version,before==null?null:json(before),json(after));
    }

    public Optional<Map<String,Object>> replay(UUID actorId, UUID projectId, String operation, String key) {
        return dsl.fetchOptional("""
                select request_hash,response from report_review_operations
                where actor_id=? and project_id=? and operation=? and idempotency_key=?
                """,actorId,projectId,operation,key).map(this::map);
    }

    public void remember(UUID actorId, UUID projectId, String operation, String key, String requestHash, Map<String,?> response) {
        dsl.execute("""
                insert into report_review_operations(actor_id,project_id,operation,idempotency_key,request_hash,response)
                values(?,?,?,?,?,?::jsonb)
                """,actorId,projectId,operation,key,requestHash,json(response));
    }

    public cn.rvport.backend.common.web.PageResponse<Map<String,Object>> confirmations(UUID report,int page,int size) {
        long total=dsl.fetchOne("select count(*) from report_fix_list_confirmations where report_id=?",report).get(0,Long.class);
        var rows=dsl.fetch("select id,draft_version,item_count,reviewed_item_count,confirmed_by,confirmed_at from report_fix_list_confirmations where report_id=? order by confirmed_at desc,id desc limit ? offset ?",
                report,size,(long)(page-1)*size).map(this::map);
        return cn.rvport.backend.common.web.PageResponse.of(rows,page,size,total);
    }

    public cn.rvport.backend.common.web.PageResponse<Map<String,Object>> events(UUID report,UUID item,int page,int size) {
        long total=dsl.fetchOne("select count(*) from report_review_events where report_id=? and item_id=?",report,item).get(0,Long.class);
        var rows=dsl.fetch("select id,actor_id,action,draft_version,before_value,after_value,created_at from report_review_events where report_id=? and item_id=? order by created_at desc,id desc limit ? offset ?",
                report,item,size,(long)(page-1)*size).map(this::map);
        return cn.rvport.backend.common.web.PageResponse.of(rows,page,size,total);
    }

    public void linkDocuments(UUID report,UUID confirmation,UUID html,UUID json) {
        if(dsl.execute("update report_fix_list_confirmations set html_artifact_id=?,json_artifact_id=? where report_id=? and id=? and html_artifact_id is null and json_artifact_id is null",
                html,json,report,confirmation)!=1) throw new IllegalStateException("REPORT_CONFIRMATION_IMMUTABLE");
    }

    public Optional<Map<String,Object>> confirmationForVersion(UUID reportId, long version) {
        return dsl.fetchOptional("select * from report_fix_list_confirmations where report_id=? and draft_version=?",reportId,version).map(this::map);
    }

    public UUID confirm(Draft draft, UUID actorId, long total, long toFix) {
        UUID id=UUID.randomUUID();
        dsl.execute("""
                insert into report_fix_list_confirmations(id,report_id,draft_version,item_count,reviewed_item_count,confirmed_by)
                values(?,?,?,?,?,?)
                """,id,draft.reportId(),draft.version(),toFix,total,actorId);
        int frozen=dsl.execute("""
                insert into report_fix_list_items(confirmation_id,report_id,item_id,review_state,snapshot)
                select ?,i.report_id,i.id,i.review_state,to_jsonb(i) ||
                    jsonb_build_object('displayEvidence',p.display_evidence,'displayEvidenceOrigin',p.display_evidence_origin)
                from report_review_items_current i join report_item_query_projections p
                  on p.report_id=i.report_id and p.item_id=i.id where i.report_id=?
                """,id,draft.reportId());
        if(frozen!=total) throw new IllegalStateException("REPORT_CONFIRMATION_INCOMPLETE");
        dsl.execute("""
                update report_review_drafts set current_confirmation_id=?,review_revision=review_revision+1,updated_at=now()
                where report_id=?
                """,id,draft.reportId());
        return id;
    }

    public Optional<Map<String,Object>> confirmation(UUID reportId, UUID confirmationId) {
        return dsl.fetchOptional("select c.*,c.id as confirmation_id,reviewed_item_count-item_count as excluded_count,0 as pending_review_count,case when item_count=0 then 'CONFIRMED_EMPTY' else 'CONFIRMED_WITH_ITEMS' end as confirmation_state from report_fix_list_confirmations c where report_id=? and id=?",reportId,confirmationId).map(this::map);
    }

    public List<Map<String,Object>> confirmationItems(UUID reportId, UUID confirmationId) {
        return dsl.fetch("""
                select item_id,review_state,snapshot from report_fix_list_items
                where report_id=? and confirmation_id=? order by item_id
                """,reportId,confirmationId).map(this::map);
    }

    JSONB json(Object value) {
        try { return JSONB.valueOf(mapper.writeValueAsString(value)); }
        catch (java.io.IOException ex) { throw new IllegalArgumentException("REPORT_REVIEW_JSON_INVALID",ex); }
    }

    Map<String,Object> map(Record row) {
        Map<String,Object> result=mapProjection(row);
        if(Boolean.TRUE.equals(result.remove("queryProjectionMissing"))) throw projectionUnavailable();
        decorate(result);
        return result;
    }

    private cn.rvport.backend.common.error.ApiException projectionUnavailable() {
        return new cn.rvport.backend.common.error.ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "REPORT_QUERY_PROJECTION_UNAVAILABLE","报告查询索引尚未就绪",Map.of("messageEn","The report query index is not ready"));
    }

    /** ADJUST 建议生效：把 adjustment 快照存入条目展示层列（不动 original_snapshot；字段可空）。 */
    public void mergeAdjustmentDisplay(UUID reportId,UUID itemId,ReportEnhancementSuggestion.Adjustment adjustment) {
        Map<String,Object> snapshot=new LinkedHashMap<>();
        if(adjustment.severity()!=null) snapshot.put("severity",adjustment.severity());
        if(adjustment.actionable()!=null) snapshot.put("actionable",adjustment.actionable());
        if(adjustment.blocking()!=null) snapshot.put("blocking",adjustment.blocking());
        if(adjustment.suggestion()!=null) snapshot.put("suggestion",adjustment.suggestion());
        if(adjustment.suggestionEn()!=null) snapshot.put("suggestionEn",adjustment.suggestionEn());
        dsl.execute("update report_review_items set ai_enhancement=?::jsonb where report_id=? and id=?",
                json(snapshot),reportId,itemId);
        // 0143 失效触发器会把 projection 置 stale；与 updateDecision 同路径补刷新，否则后续 item() 直接 503。
        refreshProjection(reportId,itemId);
    }
    /** INSERT 建议确认：技能新增 finding（完整 v2 JSON）→ 新报告条目（ai_enhancement 存来源）。 */
    public void insertEnhancementFinding(UUID reportId, UUID itemId, String findingJson) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var finding = mapper.readTree(findingJson);
            var fact = finding.path("fact");
            var conclusion = finding.path("conclusion");
            var loc = fact.path("primaryLocation").path("path").asText("");
            int start = fact.path("primaryLocation").path("span").path("start").path("line").asInt(1);
            int end = fact.path("primaryLocation").path("span").path("end").path("line").asInt(start);
            UUID actor = dsl.fetchOne("select created_by from report_review_items where report_id=? limit 1", reportId).get("created_by", UUID.class);
            dsl.execute("""
                insert into report_review_items(id,report_id,origin,source_type,source_run_id,source_ref_id,identity_hash,evidence_hash,
                    original_snapshot,review_state,title,title_en,relative_path,start_line,end_line,inheritance,created_by)
                values (?,?,?,?,?,?,?,?,?::jsonb,'PENDING_REVIEW',?,?,'ai-enhanced-insert',?,?,?,?::jsonb,?)
                """,
                itemId, reportId, "SCANNER", "KB_FINDING", itemId, itemId,
                "enh-" + itemId, "enh-ev-" + itemId,
                finding.toString(), conclusion.path("title").asText("AI 新发现"),
                conclusion.path("title").asText("AI finding"), loc, start, end, actor);
            // 展示层合并留痕（来源 = AI 增强插入）
            dsl.execute("update report_review_items set ai_enhancement=?::jsonb where report_id=? and id=?",
                    json(Map.of("insertedFrom","AI_ENHANCE_SCAN","findingId",finding.path("id").asText())), reportId, itemId);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("REPORT_ENHANCEMENT_INSERT_INVALID", ex);
        }
    }

    private void decorate(Map<String,Object> result) {
        if(result.containsKey("originalSnapshot")) {
            boolean fixed=result.get("displayEvidence")!=null;
            if(!fixed) {
                var facts=new LinkedHashMap<String,Object>();facts.put("evidence",result.get("originalSnapshot"));facts.put("inheritance",result.get("inheritance"));
                result.put("displayEvidence",ReasonDescriptionResolver.evidence(Objects.toString(result.get("sourceType"),""),facts));
            }
            if(result.get("displayEvidenceOrigin")==null) result.put("displayEvidenceOrigin",fixed?"SNAPSHOT":"READ_TIME");
        }
    }

    private Map<String,Object> mapProjection(Record row) {
        Map<String,Object> result=new LinkedHashMap<>();
        row.intoMap().forEach((key,value) -> result.put(camel(key),decode(value)));
        return result;
    }

    private Object decode(Object value) {
        if (!(value instanceof JSONB json)) return value;
        try { return mapper.readValue(json.data(),new TypeReference<Object>(){}); }
        catch(java.io.IOException ex) { throw new IllegalStateException("REPORT_REVIEW_STORED_JSON_INVALID",ex); }
    }

    private String camel(String key) {
        StringBuilder result=new StringBuilder(); boolean upper=false;
        for(char c:key.toCharArray()) {
            if(c=='_') { upper=true; continue; }
            result.append(upper?Character.toUpperCase(c):c); upper=false;
        }
        return result.toString();
    }
}
