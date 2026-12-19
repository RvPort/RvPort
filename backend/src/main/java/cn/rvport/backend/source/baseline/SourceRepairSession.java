package cn.rvport.backend.source.baseline;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/** 会话不是访问授权；外层仍须校验当前项目权限及任务 attempt。 */
public record SourceRepairSession(UUID id, UUID projectId, UUID actorId, UUID taskId, UUID attemptId,
        Kind kind, String expectedHead, long expectedVersion, long leaseGeneration, Status status,
        OffsetDateTime expiresAt, String candidatePath) {
    public enum Kind { MANUAL_REPAIR, AI_REPAIR, AI_REVERT, IMPORT, VERIFY_REPAIR, OPTIMIZE_REPAIR }
    public enum Status { ACTIVE, PUBLISHING, PUBLISHED, ABORTED, EXPIRED, RECOVERY_REQUIRED }

    public SourceRepairSession {
        Objects.requireNonNull(id); Objects.requireNonNull(projectId); Objects.requireNonNull(actorId);
        Objects.requireNonNull(kind); Objects.requireNonNull(status); Objects.requireNonNull(expiresAt);
        Objects.requireNonNull(candidatePath); SourceWorkspace.requireCommit(expectedHead);
        if (expectedVersion < 1 || leaseGeneration < 1
                || (kind == Kind.AI_REPAIR && taskId == null) || (kind == Kind.VERIFY_REPAIR && taskId == null)
                || (kind == Kind.OPTIMIZE_REPAIR && taskId == null)
                || kind != Kind.VERIFY_REPAIR && kind != Kind.OPTIMIZE_REPAIR && (taskId == null) != (attemptId == null))
            throw new IllegalArgumentException("SOURCE_SESSION_INVALID");    }

    public void requireOwner(UUID project, UUID actor, UUID task, UUID attempt) {
        if (!projectId.equals(project) || !actorId.equals(actor) || !Objects.equals(taskId, task)
                || !Objects.equals(attemptId, attempt)) throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
    }

    public void requireActive(SourceWorkspace workspace, OffsetDateTime now) {
        if (status != Status.ACTIVE || !expiresAt.isAfter(now) || !projectId.equals(workspace.projectId())
                || workspace.state() != SourceWorkspace.State.EDITING || !expectedHead.equals(workspace.headCommit())
                || expectedVersion != workspace.version() || leaseGeneration != workspace.leaseGeneration())
            throw SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST");
    }
}
