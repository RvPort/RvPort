package cn.rvport.backend.ai.migration;

import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.common.error.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.jooq.JSONB;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 运行视图回滚和向前源码发布的可恢复协调器；不修改原运行终态。 */
@Service
public class MigrationRollbackService {
    private final SourceWorkspaceRepository workspaces;
    private final SourceRepairRepository sessions;
    private final SourceLeaseService leases;
    private final SourcePublicationService publications;
    private final SourcePublicationRepository publicationOperations;
    private final SourceMigrationPublicationRepository mappings;
    private final MigrationRollbackRepository operations;
    private final AiMigrationRepository runs;
    private final MigrationRepoService repo;
    private final ManagedSourceGit git;
    private final MigrationRunArtifacts artifacts;
    private final MigrationStatusWriter statuses;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private final cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executor;
    public MigrationRollbackService(SourceWorkspaceRepository workspaces,SourceRepairRepository sessions,SourceLeaseService leases,
            SourcePublicationService publications,SourcePublicationRepository publicationOperations,SourceMigrationPublicationRepository mappings,
            MigrationRollbackRepository operations,AiMigrationRepository runs,MigrationRepoService repo,ManagedSourceGit git,
            MigrationRunArtifacts artifacts,MigrationStatusWriter statuses,ObjectMapper mapper,PlatformTransactionManager manager,
            cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executor) {
        this.workspaces=workspaces;this.sessions=sessions;this.leases=leases;this.publications=publications;
        this.publicationOperations=publicationOperations;this.mappings=mappings;this.operations=operations;this.runs=runs;
        this.repo=repo;this.git=git;this.artifacts=artifacts;this.statuses=statuses;this.mapper=mapper;this.executor=executor;
        this.transaction=new TransactionTemplate(manager);
    }
    public AiMigrationHistoryService.RollbackResponse rollback(AiMigrationRunView run,Path path,AiMigrationHistoryService.RollbackRequest request,UUID actor,String key) {
        SourceOperationRepository.validateKey(key);
        if(request==null || !Set.of("hard","commit","working-tree").contains(Objects.toString(request.target(),"")))throw bad("AI_MIGRATION_ROLLBACK_TARGET_INVALID");
        String hash=requestHash(request);
        var old=operations.find(run.id(),actor,key).orElse(null);
        if(old!=null) {
            if(!hash.equals(old.hash()))throw SourceWorkspace.conflict("SOURCE_IDEMPOTENCY_CONFLICT");
            return continueOperation(old);
        }
        if(!request.target().equals("working-tree") && (request.commitHash()==null || request.commitHash().isBlank()))throw bad("AI_MIGRATION_ROLLBACK_COMMIT_REQUIRED");
        String target;
        try {target=repo.resolveHistoryRef(path,request.target().equals("working-tree")?"HEAD":request.commitHash());}
        catch(RuntimeException invalid) {throw bad("AI_MIGRATION_REF_NOT_FOUND");}
        var operation=transaction.execute(status->{
            workspaces.lockProject(run.projectId());operations.requireTerminal(run.id());
            var replay=operations.find(run.id(),actor,key).orElse(null);
            if(replay!=null) {if(!replay.hash().equals(hash))throw SourceWorkspace.conflict("SOURCE_IDEMPOTENCY_CONFLICT");return replay;}
            if(operations.active(run.id()))throw SourceWorkspace.conflict("AI_MIGRATION_ROLLBACK_IN_PROGRESS");
            var workspace=workspace(run.projectId());var published=mappings.latest(run.projectId(),run.id()).orElse(null);
            if(published!=null && (request.expectedProjectHeadCommit()==null || request.expectedWorkspaceVersion()==null))throw bad("SOURCE_EXPECTED_VERSION_REQUIRED");
            if(request.expectedProjectHeadCommit()!=null || request.expectedWorkspaceVersion()!=null) {
                if(request.expectedProjectHeadCommit()==null || request.expectedWorkspaceVersion()==null)throw bad("SOURCE_EXPECTED_VERSION_REQUIRED");
                workspace.requireExpected(request.expectedProjectHeadCommit(),request.expectedWorkspaceVersion());
            }
            if(published!=null && !published.projectResultCommit().equals(workspace.headCommit()))throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
            var session=leases.claimRevert(run.projectId(),actor,workspace.headCommit(),workspace.version(),json(Map.of("migrationRunId",run.id())));
            var created=new MigrationRollbackRepository.Operation(UUID.randomUUID(),run.id(),run.projectId(),actor,session.id(),key,hash,
                    request.target(),target,repo.headHash(path).orElseThrow(),null,operations.nextVersion(run.id()),
                    run.summary().get("effectivePublicationVersion") instanceof Number n?n.longValue():0,"PREPARING",null,null,null);
            operations.insert(created);return created;
        });
        return continueOperation(operation);
    }
    public AiMigrationHistoryService.RollbackResponse continueOperation(MigrationRollbackRepository.Operation operation) {
        try {return advance(operation.id());}
        catch(IOException|RuntimeException error) {
            String code=error instanceof ApiException api?api.code():"AI_MIGRATION_ROLLBACK_RECOVERY_REQUIRED";
            operations.diagnostic(operation.id(),code);
            var fresh=operations.get(operation.id());
            if(!fresh.state().equals("PUBLISHED") && !fresh.state().equals("COMPLETED")) {
                var session=sessions.find(fresh.projectId(),fresh.sessionId()).orElseThrow();
                if(Set.of(SourceRepairSession.Status.ABORTED,SourceRepairSession.Status.EXPIRED).contains(session.status()))operations.fail(fresh.id(),code);
            }
            return response(operations.get(operation.id()));
        }
    }

    public Map<String,List<Map<String,Object>>> historyMappings(AiMigrationRunView run) {
        Map<String,List<Map<String,Object>>> result=new LinkedHashMap<>();
        for(var publication:mappings.history(run.projectId(),run.id()))
            result.computeIfAbsent(publication.runResultCommit(),ignored->new ArrayList<>()).add(Map.of(
                    "projectBaseCommit",publication.projectBaseCommit(),"projectResultCommit",publication.projectResultCommit(),
                    "runBaseCommit",publication.runBaseCommit(),"runResultCommit",publication.runResultCommit(),
                    "resultVersion",publication.resultVersion(),"artifactVersion",publication.artifactVersion(),"operationId",publication.operationId().toString()));
        return result;
    }
    private AiMigrationHistoryService.RollbackResponse advance(UUID id)throws IOException {
        var op=operations.get(id);
        if(op.state().equals("COMPLETED") || op.state().equals("FAILED"))return response(op);
        var run=runs.findRun(op.runId()).orElseThrow();Path path=Path.of(executor.workspaceRoot(),"runs",op.runId().toString());
        var session=sessions.find(op.projectId(),op.sessionId()).orElseThrow();
        if(op.state().equals("PREPARING")) {
            leases.requireActive(session);
            String marker=repo.prepareRollbackMarker(path,op.targetCommit(),op.id());
            var expected=op;transaction.executeWithoutResult(status->{workspaces.lockProject(expected.projectId());
                if(operations.get(id).state().equals("PREPARING")) {leases.requireActive(session);operations.prepared(expected,marker);}});
            op=operations.get(id);
        }
        String base=repo.firstInitHash(path);if(base==null)throw new IOException("MIGRATION_REPO_BASELINE_MISSING");
        // 制品上传可重放，所有内容来自固定 marker；不会因未提交的 working tree 而漂移。
        var artifactRefs=artifacts.rebuild(run,path,base,op.marker(),op.viewVersion());
        if(op.state().equals("PREPARED")) {
            Map<String,Object> publication=null;
            var prior=mappings.latest(op.projectId(),op.runId()).orElse(null);
            if(op.target().equals("hard") && prior!=null) {
                var existing=publicationOperations.find(op.projectId(),session.id(),"rollback:"+op.id()).orElse(null);
                if(existing!=null && Set.of(SourcePublicationRepository.State.REGISTERED,SourcePublicationRepository.State.RECOVERY_REQUIRED,SourcePublicationRepository.State.COMPLETED).contains(existing.state())) {
                    publications.recover(existing);publication=map(publicationOperations.find(op.projectId(),existing.id()).orElseThrow().response());
                } else {
                    leases.requireActive(session);
                    Path temp=Files.createTempDirectory(Path.of(workspace(op.projectId()).repositoryPath()).getParent(),"rollback-source-");
                    try {Path source=temp.resolve("source");git.materialize(path.resolve(".git"),git.runSourceTree(path.resolve(".git"),op.marker()),source);
                        publication=publications.publish(session,null,source,"rollback:"+op.id(),op.hash(),"回滚 AI 迁移源码","Revert AI migration source");
                    } finally {remove(temp);}
                }
            }
            var expected=op;var published=publication;
            transaction.executeWithoutResult(status->{
                workspaces.lockProject(expected.projectId());
                if(!operations.get(id).state().equals("PREPARED"))return;
                long effective=expected.effectiveVersion();
                if(published!=null && "PUBLISHED".equals(published.get("status"))) {
                    var mapping=mappings.register(expected.projectId(),expected.runId(),UUID.fromString(published.get("operationId").toString()),
                            session.expectedHead(),published.get("commit").toString(),base,expected.marker(),
                            git.runSourceTree(path.resolve(".git"),expected.marker()),expected.viewVersion());effective=mapping.resultVersion();
                }
                operations.published(expected,published==null?null:json(published),effective);
            });
            op=operations.get(id);
        }
        if(op.state().equals("PUBLISHED")) {
            var expected=op;
            transaction.executeWithoutResult(status->{
                workspaces.lockProject(expected.projectId());if(!operations.get(id).state().equals("PUBLISHED"))return;
                try {repo.applyRollbackView(path,expected.priorHead(),expected.marker(),expected.target().equals("commit"));}
                catch(IOException ex) {throw new UncheckedIOException(ex);}
                var publication=expected.publication()==null?null:map(expected.publication());
                if(publication!=null && "PUBLISHED".equals(publication.get("status"))) {
                    var report=runs.reportIdOf(run.id()).orElse(null);
                    if(report!=null) {
                        var entries=rollbackStatuses(run,path,base,expected.marker());
                        statuses.stage(report,run.id(),expected.effectiveVersion(),publication,run.sourceRevisionId(),entries);
                        statuses.apply(report,run.id(),expected.effectiveVersion());
                    }
                }
                var current=sessions.find(expected.projectId(),expected.sessionId()).orElseThrow();
                if(current.status()==SourceRepairSession.Status.ACTIVE)leases.abort(current,null);
                Map<String,Object> summary=new LinkedHashMap<>();summary.put("runViewVersion",expected.viewVersion());
                summary.put("artifactVersion",expected.viewVersion());summary.put("effectivePublicationVersion",expected.effectiveVersion());
                if(publication!=null)summary.put("sourcePublication",publication);
                var response=new AiMigrationHistoryService.RollbackResponse(expected.marker(),List.of("MIGRATION_DIFF","MIGRATION_SOURCE","MIGRATION_PATCH_SERIES"),
                        id,"COMPLETED",expected.viewVersion(),expected.effectiveVersion(),artifactRefs,publication,null);
                operations.complete(expected,json(response),json(summary));
            });
        }
        return response(operations.get(id));
    }
    private List<MigrationStatusWriter.StatusEntry> rollbackStatuses(AiMigrationRunView run,Path path,String base,String marker) {
        Set<String> changed=new HashSet<>(Arrays.asList(repo.gitRead(path,"diff","--no-ext-diff","--name-only","-z",base,marker,"--","source").split("\u0000")));
        Set<String> projected=new HashSet<>();
        if(run.summary().get("projectedItemIds") instanceof List<?> ids)ids.forEach(id->projected.add(id.toString()));
        var result=new ArrayList<MigrationStatusWriter.StatusEntry>();
        for(var item:runs.reportItemsFor(runs.reportIdOf(run.id()).orElseThrow())) {
            var original=item.get("originalSnapshot") instanceof Map<?,?> value?value:Map.of();
            var evidence=original.get("evidence") instanceof Map<?,?> value?value:Map.of();
            // 双身份匹配：legacy 运行 projected=stable id；新运行 projected=条目 UUID（evidence 里是 stable id，不命中）
            String stable=Objects.toString(evidence.get("scannerFindingId"),null);
            String entryId=Objects.toString(original.get("id"),null);
            String matchId=stable!=null && projected.contains(stable)?stable
                    :entryId!=null && projected.contains(entryId)?entryId:null;
            if(matchId==null)continue;
            String file=Objects.toString(original.get("filePath"),Objects.toString(item.get("relativePath"),""));
            String relative=rollbackPath(file);
            // 部分回滚后的旧 DONE 不能冒充已验证，发生差异的条目重新待处理。
            result.add(new MigrationStatusWriter.StatusEntry(matchId,relative==null || changed.contains("source/"+relative)?"MIGRATION_PENDING":"NOT_MIGRATED"));
        }
        return result;
    }
    private String rollbackPath(String file) {
        try {
            String value=file.replace('\\','/');Path relative=Path.of(value).normalize();
            if(value.isBlank() || relative.isAbsolute() || value.contains(":") || relative.startsWith("..") || relative.toString().isEmpty())return null;
            return relative.toString().replace('\\','/');
        } catch(InvalidPathException ex) {return null;}
    }
    private AiMigrationHistoryService.RollbackResponse response(MigrationRollbackRepository.Operation op) {
        if(op.response()!=null)try {return mapper.readValue(op.response().data(),AiMigrationHistoryService.RollbackResponse.class);}
        catch(IOException ex) {throw new IllegalStateException("MIGRATION_ROLLBACK_RESPONSE_INVALID",ex);}
        return new AiMigrationHistoryService.RollbackResponse(op.marker(),List.of(),op.id(),op.state().equals("FAILED")?"FAILED":"RECOVERY_REQUIRED",
                op.viewVersion(),op.effectiveVersion(),List.of(),op.publication()==null?null:map(op.publication()),op.reason());
    }
    private SourceWorkspace workspace(UUID project) {return workspaces.find(project).orElseThrow(()->SourceWorkspace.conflict("SOURCE_WORKSPACE_UNINITIALIZED"));}
    private JSONB json(Object value) {try{return JSONB.valueOf(mapper.writeValueAsString(value));}catch(IOException ex){throw new IllegalArgumentException(ex);}}
    private String requestHash(Object value) {
        try {return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json(value).data().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException ex) {throw new IllegalStateException(ex);}
    }
    private Map<String,Object> map(JSONB value) {try{return mapper.readValue(value.data(),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});}catch(IOException ex){throw new IllegalStateException(ex);}}
    private static ApiException bad(String code) {return new ApiException(HttpStatus.BAD_REQUEST,code,"回滚请求不合法 / Invalid rollback request");}
    private void remove(Path root)throws IOException {try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}}
}
