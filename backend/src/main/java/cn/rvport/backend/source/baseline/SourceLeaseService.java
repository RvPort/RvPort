package cn.rvport.backend.source.baseline;

import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.function.Supplier;
import org.jooq.JSONB;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 内部写会话端口。外层负责人工权限/幂等，任务调用由实际 attempt 包围短事务。 */
@Service
public class SourceLeaseService {
    private final SourceWorkspaceRepository workspaces;
    private final SourceRepairRepository sessions;
    private final ManagedSourceGit git;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final SourceWorkspaceEvents events;

    @Autowired public SourceLeaseService(SourceWorkspaceRepository workspaces,SourceRepairRepository sessions,ManagedSourceGit git,
            PlatformTransactionManager manager,SourceWorkspaceEvents events) { this(workspaces,sessions,git,manager,Clock.systemUTC(),events); }
    SourceLeaseService(SourceWorkspaceRepository workspaces,SourceRepairRepository sessions,ManagedSourceGit git,
            PlatformTransactionManager manager,Clock clock,SourceWorkspaceEvents events) {
        this.workspaces=workspaces;this.sessions=sessions;this.git=git;this.transaction=new TransactionTemplate(manager);this.clock=clock;
        this.events=events;
    }

    public SourceRepairSession beginManual(UUID project,UUID actor,String head,long version,JSONB identity) throws IOException {
        return prepareManual(claimManual(project,actor,head,version,identity));
    }

    /** 外层短事务把会话与幂等回执一起登记，Git IO 在提交后执行。 */
    public SourceRepairSession claimManual(UUID project,UUID actor,String head,long version,JSONB identity) {
        return claim(project,actor,null,null,SourceRepairSession.Kind.MANUAL_REPAIR,head,version,identity);
    }

    public SourceRepairSession claimImport(UUID project,UUID actor,String head,long version,JSONB identity) {
        return claim(project,actor,null,null,SourceRepairSession.Kind.IMPORT,head,version,identity);
    }

    public SourceRepairSession claimRevert(UUID project,UUID actor,String head,long version,JSONB identity) {
        return claim(project,actor,null,null,SourceRepairSession.Kind.AI_REVERT,head,version,identity);
    }

    /**
     * 构建验证修复发布租约（修订 1 切片 2）：kind=VERIFY_REPAIR、task 为 verify 任务 id、
     * actor 为 verify 任务发起人（溯源进 source_commit_records）。发布由用户 API 在任务执行
     * 之外触发——attempt 为空（record 与 0145 CHECK 均放行 VERIFY_REPAIR 形态），fencing 靠
     * lockProject+requireExpected+租约代次（同人工链）。不要求 analysis 前置（非 AI_REPAIR
     * 分支自然跳过）。
     */
    public SourceRepairSession claimVerifyRepair(UUID project,UUID actor,UUID task,String head,long version,JSONB identity) {
        return claim(project,actor,task,null,SourceRepairSession.Kind.VERIFY_REPAIR,head,version,identity);
    }

    /** OPTIMIZE_REPAIR：性能优化收尾发布（task 溯源 optimize 任务，attempt 空——发布在任务收尾段执行）。 */
    public SourceRepairSession claimOptimizeRepair(UUID project,UUID actor,UUID task,String head,long version,JSONB identity) {
        return claim(project,actor,task,null,SourceRepairSession.Kind.OPTIMIZE_REPAIR,head,version,identity);
    }

    public SourceRepairSession prepareManual(SourceRepairSession session) throws IOException {
        if(session.kind()!=SourceRepairSession.Kind.MANUAL_REPAIR || session.taskId()!=null)
            throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        requireActive(session);
        if(Files.isDirectory(Path.of(session.candidatePath()),java.nio.file.LinkOption.NOFOLLOW_LINKS))return session;
        return prepare(session,null);
    }

    public SourceRepairSession beginTask(TaskExecutionContext context,SourceRepairSession.Kind kind,String head,long version,JSONB identity) throws IOException {
        return prepare(claimTask(context,kind,head,version,identity),context);
    }

    /** AI 已在独立运行目录物化固定源码，只需原子领取写权限，不重复复制项目树。 */
    public SourceRepairSession claimTask(TaskExecutionContext context,SourceRepairSession.Kind kind,String head,long version,JSONB identity) {
        if(kind==SourceRepairSession.Kind.MANUAL_REPAIR || kind==SourceRepairSession.Kind.VERIFY_REPAIR
                || kind==SourceRepairSession.Kind.OPTIMIZE_REPAIR)
            throw new IllegalArgumentException("SOURCE_TASK_KIND_INVALID");
        context.throwIfCancellationRequested();UUID attempt=context.attemptId();
        return context.publish(()->claim(context.task().projectId(),context.task().createdBy(),context.task().id(),attempt,kind,head,version,identity));
    }

    private SourceRepairSession claim(UUID project,UUID actor,UUID task,UUID attempt,SourceRepairSession.Kind kind,String head,long version,JSONB identity) {
        return transaction.execute(status->{
            workspaces.lockProject(project);var workspace=requireWorkspace(project);
            workspace.requireExpected(head,version);
            if(kind==SourceRepairSession.Kind.AI_REPAIR) workspace.requireAnalysis(workspace.baselineRevisionId());
            if(workspace.state()!=SourceWorkspace.State.READY && workspace.state()!=SourceWorkspace.State.BASELINE_PENDING)
                throw SourceWorkspace.conflict(workspace.blocker());
            if(sessions.active(project).isPresent() || !workspaces.acquireLease(workspace)) throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
            UUID id=UUID.randomUUID();
            Path candidate=Path.of(workspace.repositoryPath()).toAbsolutePath().getParent().resolve("candidates").resolve(id.toString()).resolve("source");
            var session=new SourceRepairSession(id,project,actor,task,attempt,kind,head,Math.addExact(version,1),Math.addExact(workspace.leaseGeneration(),1),
                    SourceRepairSession.Status.ACTIVE,now().plusMinutes(15),candidate.toString());
            sessions.insert(session,identity);
            var editing=new SourceWorkspace(project,workspace.originType(),workspace.initialCommit(),workspace.baselineCommit(),head,
                    workspace.baselineRevisionId(),workspace.headRevisionId(),SourceWorkspace.State.EDITING,session.expectedVersion(),workspace.baselineGeneration(),session.leaseGeneration(),workspace.repositoryPath());
            events.workspace(editing,task,id,"源码编辑会话已开始","Source editing session started");return session;
        });
    }

    private SourceRepairSession prepare(SourceRepairSession session,TaskExecutionContext context) throws IOException {
        Path candidate=Path.of(session.candidatePath());
        Path staging=candidate.resolveSibling("prepare-"+UUID.randomUUID());
        try {
            if(context!=null) context.throwIfCancellationRequested();
            var workspace=requireWorkspace(session.projectId());
            Files.createDirectories(candidate.getParent());
            git.materialize(Path.of(workspace.repositoryPath()),session.expectedHead(),staging);
            fenced(context,()->transaction.execute(status->{
                workspaces.lockProject(session.projectId());requireActive(session);
                try {
                    if(Files.exists(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("SOURCE_CANDIDATE_INVALID");
                    if(!Files.exists(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.move(staging,candidate,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch(IOException ex) { throw new java.io.UncheckedIOException(ex); }
                return null;
            }));
            return session;
        } catch(IOException|RuntimeException failure) {
            // 失去 attempt 后不能越过 fencing 写库；过期恢复器会释放仍登记的会话。
            try { abort(session,context); } catch(RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            if(failure instanceof java.io.UncheckedIOException io)throw io.getCause();
            throw failure;
        } finally { SourcePrivateFiles.remove(staging); }
    }

    public void heartbeat(SourceRepairSession expected,TaskExecutionContext context) {
        requireContext(expected,context);
        fenced(context,()->{ heartbeatClaimed(expected);return null; });
    }

    /** 调用方须已在 TaskAttemptService.publish 内锁定实际 attempt；人工路径由 heartbeat 校验。 */
    void heartbeatClaimed(SourceRepairSession expected) {
        transaction.executeWithoutResult(status->{
            workspaces.lockProject(expected.projectId());var session=requireActive(expected);
            if(!sessions.heartbeat(session,now(),now().plusMinutes(15))) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        });
    }

    public void abort(SourceRepairSession expected,TaskExecutionContext context) {
        requireContext(expected,context);
        fenced(context,()->transaction.execute(status->{
            workspaces.lockProject(expected.projectId());var session=requireActive(expected);var workspace=requireWorkspace(expected.projectId());
            if(!sessions.transition(session,SourceRepairSession.Status.ABORTED) || !workspaces.releaseLease(workspace))
                throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
            events.workspace(released(workspace),session.taskId(),session.id(),"源码编辑会话已放弃","Source editing session aborted");
            return null;
        }));
    }

    public int expireIdleSessions() {
        int expired=0;
        for(var candidate:sessions.expired(now(),100)) {
            try {
            boolean changed=Boolean.TRUE.equals(transaction.execute(status->{
                workspaces.lockProject(candidate.projectId());
                var current=sessions.find(candidate.projectId(),candidate.id()).orElse(null);
                if(current==null || current.status()!=SourceRepairSession.Status.ACTIVE) return false;
                // 终态不可重新领取；取消后不能通过旧 attempt 释放，交给独立恢复事务处理。
                boolean terminal=sessions.taskTerminal(current.projectId(),current.taskId());
                if(!terminal && current.expiresAt().isAfter(now())) return false;
                var workspace=requireWorkspace(current.projectId());
                if(workspace.leaseGeneration()!=current.leaseGeneration() || workspace.state()!=SourceWorkspace.State.EDITING
                        || !workspace.headCommit().equals(current.expectedHead()) || workspace.version()!=current.expectedVersion())
                    throw SourceWorkspace.conflict("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
                if(!sessions.transition(current,terminal?SourceRepairSession.Status.ABORTED:SourceRepairSession.Status.EXPIRED) || !workspaces.releaseLease(workspace))
                    throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
                events.workspace(released(workspace),current.taskId(),current.id(),
                        terminal?"任务已结束，源码编辑会话已释放":"源码编辑会话已过期",
                        terminal?"Task ended; source editing session released":"Source editing session expired");
                return true;
            }));
            if(changed)expired++;
            } catch(RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Source session expiry deferred sessionId={} failureType={}",
                        candidate.id(),failure.getClass().getSimpleName());
            }
        }
        return expired;
    }

    public SourceRepairSession requireActive(SourceRepairSession expected) {
        var current=sessions.find(expected.projectId(),expected.id()).orElseThrow(()->SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST"));
        current.requireOwner(expected.projectId(),expected.actorId(),expected.taskId(),expected.attemptId());
        if(current.leaseGeneration()!=expected.leaseGeneration()) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        current.requireActive(requireWorkspace(expected.projectId()),now());return current;
    }

    private SourceWorkspace requireWorkspace(UUID project) {
        return workspaces.find(project).orElseThrow(()->SourceWorkspace.conflict("SOURCE_WORKSPACE_UNINITIALIZED"));
    }
    private OffsetDateTime now() { return OffsetDateTime.now(clock); }
    private SourceWorkspace released(SourceWorkspace workspace) {
        return new SourceWorkspace(workspace.projectId(),workspace.originType(),workspace.initialCommit(),workspace.baselineCommit(),workspace.headCommit(),
                workspace.baselineRevisionId(),workspace.headRevisionId(),workspace.hasPendingBaseline()?SourceWorkspace.State.BASELINE_PENDING:SourceWorkspace.State.READY,
                workspace.version()+1,workspace.baselineGeneration(),workspace.leaseGeneration(),workspace.repositoryPath());
    }
    private void requireContext(SourceRepairSession expected,TaskExecutionContext context) {
        // VERIFY_REPAIR 是任务溯源、API 触发的会话：发布/放弃均不在 attempt 包围内执行。
        if(expected.taskId()==null || expected.kind()==SourceRepairSession.Kind.VERIFY_REPAIR) {
            if(context!=null) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
        } else {
            if(context==null) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
            expected.requireOwner(context.task().projectId(),context.task().createdBy(),context.task().id(),context.attemptId());
        }
    }
    private <T> T fenced(TaskExecutionContext context,Supplier<T> operation) { return context==null?operation.get():context.publish(operation); }
}
