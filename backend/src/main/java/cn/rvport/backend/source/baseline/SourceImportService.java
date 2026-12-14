package cn.rvport.backend.source.baseline;

import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.optimization.OptimizationCycleService;
import cn.rvport.backend.project.*;
import cn.rvport.backend.source.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;
import org.jooq.JSONB;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 导入准备与原子登记分离。所有读取仍由数据库中的固定提交身份决定。 */
@Service
public class SourceImportService {
    public record Expected(String headCommit,Long workspaceVersion) { }
    public boolean usesExpandedOrigin(UUID project) {
        return workspaces.find(project).flatMap(w -> sources.findById(w.headRevisionId())).map(s -> s.gitOrigin()!=null).orElse(false);
    }
    private final SourceWorkspaceRepository workspaces;
    private final SourceRepository sources;
    private final SourceOperationRepository receipts;
    private final SourcePublicationRepository publications;
    private final SourcePublicationService publisher;
    private final SourceLeaseService leases;
    private final ManagedSourceGit git;
    private final ProjectRepository projects;
    private final OptimizationCycleService cycles;
    private final SourceWorkspaceEvents events;
    private final TaskEventService taskEvents;
    private final RvPortProperties properties;
    private final TransactionTemplate transaction;
    public SourceImportService(SourceWorkspaceRepository workspaces,SourceRepository sources,SourceOperationRepository receipts,
            SourcePublicationRepository publications,SourcePublicationService publisher,SourceLeaseService leases,ManagedSourceGit git,
            ProjectRepository projects,OptimizationCycleService cycles,SourceWorkspaceEvents events,TaskEventService taskEvents,
            RvPortProperties properties,PlatformTransactionManager manager) {
        this.workspaces=workspaces;this.sources=sources;this.receipts=receipts;this.publications=publications;this.publisher=publisher;
        this.leases=leases;this.git=git;this.projects=projects;this.cycles=cycles;this.events=events;this.taskEvents=taskEvents;
        this.properties=properties;this.transaction=new TransactionTemplate(manager);
    }

    /** 必须在保存文件、创建凭据或排队前调用。旧项目不得经再次上传隐式初始化。 */
    public Expected preflight(UUID project,boolean activate) {
        var workspace=workspaces.find(project).orElse(null);
        if(workspace==null) {
            if(sources.findActive(project).isPresent())throw SourceWorkspace.conflict("SOURCE_WORKSPACE_UNINITIALIZED");
            return new Expected(null,null);
        }
        if(activate)throw SourceWorkspace.conflict("SOURCE_BASELINE_CONFIRMATION_REQUIRED");
        if(workspace.state()!=SourceWorkspace.State.READY && workspace.state()!=SourceWorkspace.State.BASELINE_PENDING)
            throw SourceWorkspace.conflict(workspace.blocker());
        return new Expected(workspace.headCommit(),workspace.version());
    }

    public SourceRevisionView publish(SourceRevisionView origin,UUID importId,Expected expected,TaskExecutionContext context) throws IOException {
        if(expected==null || (expected.headCommit()==null)!=(expected.workspaceVersion()==null))throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        if(context!=null && (!context.task().projectId().equals(origin.projectId()) || !context.task().createdBy().equals(origin.createdBy())))
            throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        var prior=replay(origin.projectId(),origin.createdBy(),importId,context);if(prior!=null)return prior;
        if(expected.headCommit()==null)return initial(origin,importId,context);
        SourceWorkspace.requireCommit(expected.headCommit());
        var identity=JSONB.valueOf("{\"sourceImportId\":\""+importId+"\"}");
        var session=context==null?leases.claimImport(origin.projectId(),origin.createdBy(),expected.headCommit(),expected.workspaceVersion(),identity)
                :leases.beginTask(context,SourceRepairSession.Kind.IMPORT,expected.headCommit(),expected.workspaceVersion(),identity);
        try {
            var result=publisher.publish(session,context,Path.of(origin.workingCopyPath()),importId.toString(),importId.toString(),
                    "导入源码更新","Import source update",origin);
            return complete(origin.projectId(),origin.createdBy(),importId,UUID.fromString(result.get("sourceRevisionId").toString()),context);
        } catch(IOException|RuntimeException failure) {
            try {leases.abort(session,context);} catch(RuntimeException cleanup) {failure.addSuppressed(cleanup);}
            throw failure;
        }
    }

    public SourceRevisionView replay(UUID project,UUID actor,UUID importId,TaskExecutionContext context) {
        var receipt=receipts.replay(project,actor,"IMPORT",importId.toString(),importId.toString());
        if(receipt!=null)return revision(project,UUID.fromString(receipt.get("sourceRevisionId").toString()));
        var operation=publications.findImport(project,actor,importId.toString()).orElse(null);
        if(operation==null || operation.response()==null)return null;
        // 操作已完成数据库登记：新 attempt 只恢复 ref，不重复创建提交或重新拉取。
        publisher.recover(operation);
        var completed=publications.find(project,operation.id()).orElseThrow();
        if(completed.state()!=SourcePublicationRepository.State.COMPLETED)throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
        try {
            var data=new com.fasterxml.jackson.databind.ObjectMapper().readTree(completed.response().data());
            return complete(project,actor,importId,UUID.fromString(data.path("sourceRevisionId").asText()),context);
        } catch(com.fasterxml.jackson.core.JsonProcessingException|IllegalArgumentException ex) {throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");}
    }

    private SourceRevisionView initial(SourceRevisionView origin,UUID importId,TaskExecutionContext context) throws IOException {
        UUID id=UUID.randomUUID();String configured=properties.runtime()==null?null:properties.runtime().sourceDir();
        Path root=Path.of(configured==null || configured.isBlank()?"./runtime/sources":configured).toAbsolutePath().normalize()
                .resolve(origin.projectId().toString()).resolve("managed").resolve(UUID.randomUUID().toString());
        Path repository=root.resolve("repository.git"),fixed=root.resolve("revisions").resolve(id.toString());
        try {
        git.initialize(repository);
        var prepared=origin.revisionType()==SourceRevisionType.GIT?git.importCommit(repository,Path.of(origin.workingCopyPath()),origin.gitCommit(),null)
                :git.prepare(repository,Path.of(origin.workingCopyPath()),null,"Initial source baseline");
        Files.createDirectories(fixed.getParent());git.materialize(repository,prepared.commit(),fixed);
        // 新仓库尚不可见，先完成 ref；数据库回滚只留下不可见的孤立工作区。
        git.alignHead(repository,prepared.commit());
        return fenced(context,()->transaction.execute(status->{
            workspaces.lockProject(origin.projectId());
            var prior=receipts.replay(origin.projectId(),origin.createdBy(),"IMPORT",importId.toString(),importId.toString());
            if(prior!=null)return revision(origin.projectId(),UUID.fromString(prior.get("sourceRevisionId").toString()));
            if(workspaces.find(origin.projectId()).isPresent() || sources.findActive(origin.projectId()).isPresent())throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
            var created=sources.createManaged(id,origin.gitOrigin()==null?origin:origin.withGitOrigin(origin.gitOrigin().published(prepared.commit(),prepared.tree())),prepared.commit(),fixed.toString(),origin.versionNote(),true,origin.createdBy());
            var workspace=new SourceWorkspace(origin.projectId(),origin.revisionType().name(),prepared.commit(),prepared.commit(),prepared.commit(),id,id,
                    SourceWorkspace.State.READY,1,1,0,repository.toString());
            workspaces.initialize(workspace,prepared.tree(),origin.createdBy(),"初始源码基线","Initial source baseline");
            cycles.createOrReuseActiveCycle(origin.projectId(),id);events.baseline(workspace,null,null,null);
            taskEvents.appendProjectContextChanged(origin.projectId(),"context",TaskEventResource.of("source_revision",id),
                    List.of("activeSourceRevision","sourceWorkspace","readiness"),"初始源码基线已建立");
            finishImport(origin.projectId(),origin.createdBy(),importId,created);
            return created;
        }));
        } finally {
            // 只有数据库明确未引用该候选才可删除；数据库不可读时保守保留供恢复。
            try {
                boolean registered=workspaces.find(origin.projectId()).map(w -> repository.toString().equals(w.repositoryPath())).orElse(false);
                if(!registered)cn.rvport.backend.source.submodule.ImportFiles.discard(root);
            } catch(RuntimeException unavailable) { /* 不因清理失败覆盖导入结果。 */ }
        }
    }
    private SourceRevisionView complete(UUID project,UUID actor,UUID importId,UUID revision,TaskExecutionContext context) {
        return fenced(context,()->transaction.execute(status->{workspaces.lockProject(project);var created=revision(project,revision);
            var prior=receipts.replay(project,actor,"IMPORT",importId.toString(),importId.toString());
            if(prior==null)finishImport(project,actor,importId,created);return created;}));
    }
    private void finishImport(UUID project,UUID actor,UUID importId,SourceRevisionView revision) {
        sources.completeImport(importId,revision.id());projects.lockSourceInputTypeIfEmpty(project,ProjectSourceInputType.valueOf(revision.revisionType().name()));
        projects.updateStage(project,ProjectStage.SOURCE_IMPORTED);
        receipts.remember(project,actor,"IMPORT",importId.toString(),importId.toString(),Map.of("sourceRevisionId",revision.id()));
    }
    private SourceRevisionView revision(UUID project,UUID id) {
        return sources.findById(id).filter(value->project.equals(value.projectId())).orElseThrow(()->SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED"));
    }
    private <T>T fenced(TaskExecutionContext context,Supplier<T> action) {return context==null?action.get():context.publish(action);}
}
