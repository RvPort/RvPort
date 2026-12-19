package cn.rvport.backend.source.baseline;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Supplier;
import org.jooq.JSONB;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 项目级提交发布。调用方只可传入已验证的独立 source 子树，不能传运行仓库整体。 */
@Service
public class SourcePublicationService {
    private final SourceWorkspaceRepository workspaces;
    private final SourceRepairRepository sessions;
    private final SourcePublicationRepository operations;
    private final SourceRepository sources;
    private final ManagedSourceGit git;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private final SourceWorkspaceEvents events;
    public SourcePublicationService(SourceWorkspaceRepository workspaces,SourceRepairRepository sessions,SourcePublicationRepository operations,
            SourceRepository sources,ManagedSourceGit git,ObjectMapper mapper,PlatformTransactionManager manager,SourceWorkspaceEvents events) {
        this.workspaces=workspaces;this.sessions=sessions;this.operations=operations;this.sources=sources;this.git=git;this.mapper=mapper;
        this.transaction=new TransactionTemplate(manager);
        this.events=events;
    }

    public Map<String,Object> publish(SourceRepairSession expected,TaskExecutionContext context,Path validatedSource,
            String key,String requestHash,String summary,String summaryEn) throws IOException {
        return publish(expected,context,validatedSource,key,requestHash,summary,summaryEn,null);
    }

    /** 导入保留来源元信息；Git 导入保留真实 SHA，修复仍生成单父项目提交。 */
    public Map<String,Object> publish(SourceRepairSession expected,TaskExecutionContext context,Path validatedSource,
            String key,String requestHash,String summary,String summaryEn,cn.rvport.backend.source.SourceRevisionView imported) throws IOException {
        requireContext(expected,context);SourceOperationRepository.validateKey(key);
        if(summary==null || summary.isBlank() || summary.length()>4096 || summaryEn==null || summaryEn.length()>4096)
            throw new ApiException(HttpStatus.BAD_REQUEST,"SOURCE_REQUEST_INVALID","提交说明无效",Map.of("messageEn","Invalid commit description"));
        var operation=fenced(context,()->transaction.execute(status->{
            workspaces.lockProject(expected.projectId());
            var existing=operations.find(expected.projectId(),expected.id(),key).orElse(null);
            if(existing!=null) {
                if(!existing.requestHash().equals(requestHash)) throw SourceWorkspace.conflict("SOURCE_IDEMPOTENCY_CONFLICT");
                return existing;
            }
            var workspace=workspace(expected.projectId());var session=session(expected);
            session.requireActive(workspace,OffsetDateTime.now());
            var created=new SourcePublicationRepository.Operation(UUID.randomUUID(),expected.projectId(),expected.id(),key,requestHash,
                    SourcePublicationRepository.State.PREPARING,JSONB.valueOf("{}"),null,null);
            operations.begin(created);
            if(!sessions.transition(session,SourceRepairSession.Status.PUBLISHING)) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
            return created;
        }));
        if(operation.state()==SourcePublicationRepository.State.COMPLETED)return response(operation);
        if(operation.state()==SourcePublicationRepository.State.REGISTERED || operation.state()==SourcePublicationRepository.State.RECOVERY_REQUIRED)
            return finish(operation,context);
        if(operation.state()!=SourcePublicationRepository.State.PREPARING) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        Path unpublishedSnapshot=null;
        try {
            if(context!=null)context.throwIfCancellationRequested();
            var workspace=workspace(expected.projectId());
            Path repository=Path.of(workspace.repositoryPath());
            if(imported!=null && (!imported.projectId().equals(expected.projectId()) || expected.kind()!=SourceRepairSession.Kind.IMPORT))
                throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
            var prepared=imported!=null && imported.gitOrigin()!=null
                    ?git.importExpanded(repository,validatedSource,imported.gitCommit(),expected.expectedHead(),imported.gitOrigin(),
                            sources.findById(workspace.headRevisionId()).orElseThrow(),
                            workspaces.commit(workspace.projectId(),expected.expectedHead()).map(c -> "IMPORT".equals(c.origin())).orElse(false))
                    :imported!=null && imported.revisionType()==cn.rvport.backend.source.SourceRevisionType.GIT
                    ?git.importCommit(repository,validatedSource,imported.gitCommit(),expected.expectedHead())
                    :git.prepare(repository,validatedSource,expected.expectedHead(),summary);
            UUID revision=UUID.randomUUID();Path fixed=repository.getParent().resolve("revisions").resolve(revision.toString());
            unpublishedSnapshot=fixed;
            if(prepared.changed()) { Files.createDirectories(fixed.getParent());git.materialize(repository,prepared.commit(),fixed); }
            var preparedPayload=json(Map.of("commit",prepared.commit(),"tree",prepared.tree(),"changed",prepared.changed(),
                    "revisionId",revision,"snapshotPath",fixed.toString()));
            var registered=fenced(context,()->transaction.execute(status->{
                workspaces.lockProject(expected.projectId());var current=workspace(expected.projectId());var session=session(expected);
                requirePublishing(session,current);
                if(!operations.prepared(operation,preparedPayload)) throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                Map<String,Object> result;
                if(prepared.changed()) {
                    var origin=imported==null?sources.findById(current.headRevisionId()).orElseThrow(()->SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED")):imported;
                    if(!origin.projectId().equals(expected.projectId()))throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
                    var persistedOrigin=imported!=null && origin.gitOrigin()!=null
                            ?origin.withGitOrigin(origin.gitOrigin().published(prepared.commit(),prepared.tree())):origin;
                    sources.createManaged(revision,persistedOrigin,prepared.commit(),fixed.toString(),summary,false,session.actorId());
                    workspaces.recordCommit(current.projectId(),prepared.commit(),session.expectedHead(),prepared.tree(),revision,
                            session.kind().name(),session.actorId(),session.taskId(),summary,summaryEn);
                    if(!workspaces.advanceHead(current,prepared.commit(),revision,session.leaseGeneration())) throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                    events.commit(workspace(current.projectId()),session,current.headCommit());
                    result=Map.of("status","PUBLISHED","commit",prepared.commit(),"sourceRevisionId",revision.toString(),
                            "workspaceVersion",current.version()+1,"operationId",operation.id().toString(),"state","BASELINE_PENDING");
                } else {
                    if(!workspaces.releaseLease(current))throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
                    events.workspace(workspace(current.projectId()),session.taskId(),session.id(),"源码没有变化，会话已结束","No source changes; the session has ended");
                    result=Map.of("status","NO_CHANGES","commit",current.headCommit(),"sourceRevisionId",current.headRevisionId().toString(),
                            "workspaceVersion",current.version()+1,"operationId",operation.id().toString(),"state",current.hasPendingBaseline()?"BASELINE_PENDING":"READY");
                }
                if(!sessions.transition(session,SourceRepairSession.Status.PUBLISHED))throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
                if(imported!=null)sources.completeImport(UUID.fromString(key),UUID.fromString(result.get("sourceRevisionId").toString()));
                var next=prepared.changed()?SourcePublicationRepository.State.REGISTERED:SourcePublicationRepository.State.COMPLETED;
                JSONB payload=json(result);
                if(!operations.transition(operation,next,payload,null))throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                return new SourcePublicationRepository.Operation(operation.id(),operation.projectId(),operation.sessionId(),key,requestHash,next,preparedPayload,payload,null);
            }));
            return registered.state()==SourcePublicationRepository.State.COMPLETED?response(registered):finish(registered,context);
        } catch(IOException|RuntimeException failure) {
            try { abortUnregistered(operation,expected,context); } catch(RuntimeException recovery) { failure.addSuppressed(recovery); }
            try {
                if(operations.find(operation.projectId(),operation.id()).map(o -> o.state()==SourcePublicationRepository.State.ABORTED).orElse(false))
                    cn.rvport.backend.source.submodule.ImportFiles.discard(unpublishedSnapshot);
            } catch(RuntimeException unavailable) { /* 无法证明未发布时保留给恢复器，不删除已登记快照。 */ }
            throw failure;
        }
    }

    private void abortUnregistered(SourcePublicationRepository.Operation operation,SourceRepairSession expected,TaskExecutionContext context) {
        fenced(context,()->transaction.execute(status->{
            workspaces.lockProject(operation.projectId());var latest=operations.find(operation.projectId(),operation.id()).orElseThrow();
            // 已登记的提交不可回退为未发布，保留给 ref 恢复器。
            if(latest.state()!=SourcePublicationRepository.State.PREPARING)return null;
            var current=workspace(operation.projectId());var session=session(expected);requirePublishing(session,current);
            if(!operations.transition(latest,SourcePublicationRepository.State.ABORTED,null,"SOURCE_PUBLICATION_FAILED")
                    || !sessions.transition(session,SourceRepairSession.Status.ABORTED) || !workspaces.releaseLease(current))
                throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
            events.workspace(workspace(current.projectId()),session.taskId(),session.id(),"源码提交未发布，编辑会话已结束","Source publication failed; the editing session has ended");
            return null;
        }));
    }

    /** 可信恢复器入口；只修复已登记事实，绝不从未验证的 candidate 创建新提交。 */
    public void recover(SourcePublicationRepository.Operation candidate) {
        var latest=transaction.execute(status->{
            workspaces.lockProject(candidate.projectId());
            var operation=operations.find(candidate.projectId(),candidate.id()).orElse(null);
            if(operation==null || operation.state()==SourcePublicationRepository.State.COMPLETED || operation.state()==SourcePublicationRepository.State.ABORTED)return null;
            var session=sessions.find(operation.projectId(),operation.sessionId()).orElseThrow(()->SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED"));
            if(operation.state()==SourcePublicationRepository.State.PREPARING) {
                if(session.expiresAt().isAfter(OffsetDateTime.now()))return null;
                var current=workspace(operation.projectId());requirePublishingIdentity(session,current);
                if(!operations.transition(operation,SourcePublicationRepository.State.ABORTED,null,"SOURCE_REPAIR_LEASE_LOST")
                        || !sessions.transition(session,SourceRepairSession.Status.EXPIRED) || !workspaces.releaseLease(current))
                    throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                events.workspace(workspace(current.projectId()),session.taskId(),session.id(),"未完成的源码提交已过期，保留原基线","Unfinished source publication expired; the original baseline is retained");
                return null;
            }
            if(session.status()!=SourceRepairSession.Status.PUBLISHED)throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
            try {
                var prepared=mapper.readTree(operation.prepared().data());String commit=prepared.path("commit").asText();
                var recorded=workspaces.commit(operation.projectId(),commit).orElseThrow(()->SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED"));
                if(!recorded.revisionId().toString().equals(prepared.path("revisionId").asText()) || !recorded.tree().equals(prepared.path("tree").asText()))
                    throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
            } catch(IOException ex) {throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");}
            return operation;
        });
        if(latest!=null)finish(latest,null);
    }

    private Map<String,Object> finish(SourcePublicationRepository.Operation expected,TaskExecutionContext context) {
        var current=workspace(expected.projectId());
        try { git.alignHead(Path.of(current.repositoryPath()),current.headCommit()); }
        catch(RuntimeException failure) {
            fenced(context,()->transaction.execute(status->{
                workspaces.lockProject(expected.projectId());var latest=operations.find(expected.projectId(),expected.id()).orElseThrow();
                if(latest.state()==SourcePublicationRepository.State.REGISTERED)
                    operations.transition(latest,SourcePublicationRepository.State.RECOVERY_REQUIRED,null,"SOURCE_REF_UPDATE_FAILED");
                var workspace=workspace(expected.projectId());
                if(workspace.version()==current.version() && workspace.state()!=SourceWorkspace.State.EDITING && workspace.state()!=SourceWorkspace.State.RECOVERY_REQUIRED) {
                    if(!workspaces.changeState(workspace,SourceWorkspace.State.RECOVERY_REQUIRED))throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                    events.workspace(workspace(expected.projectId()),null,null,"源码提交已登记，等待恢复 Git 引用","The source commit is registered; Git reference recovery is pending");
                }
                return null;
            }));
            throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
        }
        return fenced(context,()->transaction.execute(status->{
            workspaces.lockProject(expected.projectId());var latest=operations.find(expected.projectId(),expected.id()).orElseThrow();
            if(latest.state()==SourcePublicationRepository.State.COMPLETED)return response(latest);
            var workspace=workspace(expected.projectId());
            if(workspace.version()!=current.version())throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
            if(workspace.state()==SourceWorkspace.State.RECOVERY_REQUIRED) {
                if(sessions.active(expected.projectId()).isPresent())throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
                if(!workspaces.changeState(workspace,workspace.hasPendingBaseline()?SourceWorkspace.State.BASELINE_PENDING:SourceWorkspace.State.READY))
                    throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
                events.workspace(workspace(expected.projectId()),null,null,"源码提交引用已恢复","Source commit references have been restored");
            }
            if(!operations.transition(latest,SourcePublicationRepository.State.COMPLETED,null,null))throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
            events.workspace(workspace(expected.projectId()),null,expected.sessionId(),"源码发布已完成，请刷新验证上下文",
                    "Source publication completed; refresh the validation context");
            return response(latest);
        }));
    }

    private SourceRepairSession session(SourceRepairSession expected) {
        var session=sessions.find(expected.projectId(),expected.id()).orElseThrow(()->SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST"));
        session.requireOwner(expected.projectId(),expected.actorId(),expected.taskId(),expected.attemptId());
        if(session.leaseGeneration()!=expected.leaseGeneration())throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        return session;
    }
    private void requirePublishing(SourceRepairSession session,SourceWorkspace workspace) {
        if(!session.expiresAt().isAfter(OffsetDateTime.now()))throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        requirePublishingIdentity(session,workspace);
    }
    private void requirePublishingIdentity(SourceRepairSession session,SourceWorkspace workspace) {
        if(session.status()!=SourceRepairSession.Status.PUBLISHING || workspace.state()!=SourceWorkspace.State.EDITING
                || !session.expectedHead().equals(workspace.headCommit()) || session.expectedVersion()!=workspace.version()
                || session.leaseGeneration()!=workspace.leaseGeneration())throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
    }
    private SourceWorkspace workspace(UUID project) { return workspaces.find(project).orElseThrow(()->SourceWorkspace.conflict("SOURCE_WORKSPACE_UNINITIALIZED")); }
    private Map<String,Object> response(SourcePublicationRepository.Operation operation) {
        try { return mapper.readValue(operation.response().data(),new TypeReference<Map<String,Object>>(){}); }
        catch(IOException ex) { throw new IllegalStateException("SOURCE_PUBLICATION_RESPONSE_INVALID",ex); }
    }
    private JSONB json(Object value) {
        try { return JSONB.valueOf(mapper.writeValueAsString(value)); }
        catch(com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalArgumentException("SOURCE_PUBLICATION_INPUT_INVALID",ex); }
    }
    private void requireContext(SourceRepairSession expected,TaskExecutionContext context) {
        // VERIFY_REPAIR / OPTIMIZE_REPAIR 是任务溯源、任务内(或 API)触发的会话：发布不在 attempt
        // 包围内执行（fencing 靠租约）——attempt 为空，传入 context 反而是身份错乱。
        if(expected.taskId()==null || expected.kind()==SourceRepairSession.Kind.VERIFY_REPAIR
                || expected.kind()==SourceRepairSession.Kind.OPTIMIZE_REPAIR) { if(context!=null)throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST"); }
        else {
            if(context==null)throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
            expected.requireOwner(context.task().projectId(),context.task().createdBy(),context.task().id(),context.attemptId());
        }
    }
    private <T> T fenced(TaskExecutionContext context,Supplier<T> operation) { return context==null?operation.get():context.publish(operation); }
}
