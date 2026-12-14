package cn.rvport.backend.source.submodule;

import cn.rvport.backend.source.baseline.SourceWorkspace;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.stereotype.Repository;

/** 所有写入必须位于所属任务的 publish 围栏/源码登记事务中。 */
@Repository
public class GitOriginRepository {
    private final DSLContext dsl;
    private static final ObjectMapper JSON = new ObjectMapper();
    public GitOriginRepository(DSLContext dsl) { this.dsl = dsl; }

    public String pinned(UUID project, UUID task, UUID importId, String url) {
        var row = dsl.fetchOptional("select project_id, task_id, repository_url, upstream_commit from source_git_fetch_checkpoints where import_id=?", importId).orElse(null);
        if (row == null) return null;
        if (!project.equals(row.get("project_id", UUID.class)) || !task.equals(row.get("task_id", UUID.class))
                || !url.equals(row.get("repository_url", String.class))) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        return row.get("upstream_commit", String.class);
    }

    public String pin(UUID project, UUID task, UUID importId, String url, String commit) {
        SourceWorkspace.requireCommit(commit);
        dsl.execute("""
                insert into source_git_fetch_checkpoints(import_id, project_id, task_id, repository_url, upstream_commit, strategy_version)
                select id, project_id, task_id, ?, ?, 'flatten-v1' from source_imports
                where id=? and project_id=? and task_id=? on conflict(import_id) do nothing
                """, url, commit, importId, project, task);
        String pinned = pinned(project, task, importId, url);
        if (!commit.equals(pinned)) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        return pinned;
    }

    public void attach(UUID project, UUID revision, GitOrigin origin) {
        if (origin == null) return;
        String payload = encode(origin);
        dsl.execute("""
                insert into source_git_import_manifests(id, project_id, import_id, task_id, payload)
                select i.id, i.project_id, i.id, i.task_id, ?::jsonb from source_imports i
                join source_git_fetch_checkpoints c on c.import_id=i.id and c.project_id=i.project_id and c.task_id=i.task_id
                where i.id=? and i.project_id=? and c.upstream_commit=? and c.repository_url=? and c.strategy_version=?
                on conflict(id) do nothing
                """, payload, origin.manifestId(), project,origin.upstreamCommit(),origin.repositoryUrl(),origin.strategyVersion());
        var stored = dsl.fetchOptional("select payload from source_git_import_manifests where id=? and project_id=?", origin.manifestId(), project)
                .orElseThrow(()->SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED"));
        if (!origin.equals(decode(stored.get("payload", JSONB.class)))) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        if (dsl.execute("update source_revisions set git_origin_id=? where id=? and project_id=? and git_origin_id is null",
                origin.manifestId(), revision, project) != 1) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
    }

    public static String encode(GitOrigin origin) {
        try { return JSON.writeValueAsString(origin); }
        catch (java.io.IOException ex) { throw new IllegalStateException("SOURCE_GIT_ORIGIN_INVALID", ex); }
    }

    public static GitOrigin decode(JSONB json) {
        if (json == null) return null;
        try { return JSON.readValue(json.data(), GitOrigin.class); }
        catch (java.io.IOException ex) { throw new IllegalStateException("SOURCE_GIT_ORIGIN_INVALID", ex); }
    }
}
