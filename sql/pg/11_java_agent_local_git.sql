BEGIN;

-- 旧源码历史使用另一套路径布局，由下面的工作区模式约束接管。
ALTER TABLE generation_task DROP CONSTRAINT IF EXISTS generation_task_source_location;

ALTER TABLE generation_task
    ALTER COLUMN staging_path DROP NOT NULL,
    ALTER COLUMN current_path DROP NOT NULL,
    ALTER COLUMN backup_path DROP NOT NULL,
    ADD COLUMN IF NOT EXISTS workspace_mode VARCHAR(16) NOT NULL DEFAULT 'legacy',
    ADD COLUMN IF NOT EXISTS writer_pending BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS writer_token_hash TEXT,
    ADD COLUMN IF NOT EXISTS validation_build_id TEXT,
    ADD COLUMN IF NOT EXISTS validation_tree_oid TEXT,
    ADD COLUMN IF NOT EXISTS validation_artifact_digest TEXT,
    ADD COLUMN IF NOT EXISTS validation_checked_at TIMESTAMPTZ;

CREATE TABLE IF NOT EXISTS workspace_validation_attempt (
    task_id UUID NOT NULL REFERENCES generation_task(task_id) ON DELETE CASCADE,
    build_id TEXT NOT NULL,
    PRIMARY KEY (task_id, build_id)
);

CREATE TABLE IF NOT EXISTS generation_terminal_event (
    task_id UUID PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    delivered_at TIMESTAMPTZ
);

ALTER TABLE generation_terminal_event
    DROP CONSTRAINT IF EXISTS generation_terminal_event_task_id_fkey;
ALTER TABLE generation_terminal_event
    ADD CONSTRAINT generation_terminal_event_task_id_fkey
    FOREIGN KEY (task_id) REFERENCES generation_task(task_id) ON DELETE CASCADE;

INSERT INTO generation_terminal_event(task_id, event_id, delivered_at)
SELECT task_id, task_id, cleaned_at FROM generation_task
WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND result_committed AND commit_payload IS NOT NULL
ON CONFLICT DO NOTHING;

CREATE UNIQUE INDEX IF NOT EXISTS generation_task_one_writer_pending
    ON generation_task (app_id) WHERE writer_pending;

ALTER TABLE generation_task
    DROP CONSTRAINT IF EXISTS generation_task_workspace_mode_check;
ALTER TABLE generation_task
    ADD CONSTRAINT generation_task_workspace_mode_check
    CHECK (
        (workspace_mode = 'legacy' AND NOT writer_pending AND (
            (staging_path IS NOT NULL AND current_path IS NOT NULL AND backup_path IS NOT NULL)
            OR (status IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND result_committed AND cleaned_at IS NOT NULL)
        ))
        OR (workspace_mode = 'direct' AND current_path IS NOT NULL AND staging_path IS NULL AND backup_path IS NULL)
    );

CREATE TABLE IF NOT EXISTS workspace_publication (
    publication_id UUID PRIMARY KEY,
    app_id BIGINT NOT NULL,
    deploy_key VARCHAR(64) NOT NULL,
    prepare_path TEXT NOT NULL,
    previous_path TEXT,
    artifact_digest TEXT NOT NULL CHECK (artifact_digest ~ '^[0-9a-f]{64}$'),
    phase VARCHAR(32) NOT NULL CHECK (phase IN ('PREPARING', 'READY', 'OLD_MOVED', 'COMPLETED', 'ROLLED_BACK')),
    finished_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE UNIQUE INDEX IF NOT EXISTS workspace_publication_pending_app
    ON workspace_publication (app_id) WHERE finished_at IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS workspace_publication_pending_key
    ON workspace_publication (LOWER(RTRIM(deploy_key))) WHERE finished_at IS NULL;

COMMIT;
