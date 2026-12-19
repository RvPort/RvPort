--liquibase formatted sql
--changeset rvport:0146-source-git-origins

CREATE TABLE source_git_import_manifests (
    id uuid PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES projects(id),
    import_id uuid NOT NULL REFERENCES source_imports(id),
    task_id uuid NOT NULL REFERENCES tasks(id),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, id)
);
ALTER TABLE source_revisions ADD COLUMN git_origin_id uuid;
ALTER TABLE source_revisions ADD CONSTRAINT source_revisions_origin_project_fk
    FOREIGN KEY (project_id, git_origin_id) REFERENCES source_git_import_manifests(project_id, id);

CREATE TABLE source_git_fetch_checkpoints (
    import_id uuid PRIMARY KEY REFERENCES source_imports(id),
    project_id uuid NOT NULL REFERENCES projects(id),
    task_id uuid NOT NULL REFERENCES tasks(id),
    repository_url text NOT NULL,
    upstream_commit varchar(64) NOT NULL CHECK (upstream_commit ~ '^[0-9a-f]{40}([0-9a-f]{24})?$'),
    strategy_version text NOT NULL CHECK (strategy_version = 'flatten-v1'),
    created_at timestamptz NOT NULL DEFAULT now()
);

--changeset rvport:0146-source-git-origins-immutable splitStatements:false
CREATE FUNCTION rvport_reject_git_origin_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'source Git origin facts are immutable';
END;
$$;
CREATE TRIGGER source_git_origin_immutable BEFORE UPDATE ON source_git_import_manifests
    FOR EACH ROW EXECUTE FUNCTION rvport_reject_git_origin_update();
CREATE TRIGGER source_git_checkpoint_immutable BEFORE UPDATE ON source_git_fetch_checkpoints
    FOR EACH ROW EXECUTE FUNCTION rvport_reject_git_origin_update();
