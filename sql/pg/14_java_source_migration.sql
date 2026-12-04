-- 生产只由离线迁移命令在停写批次、专用会话锁和单一数据库事务内执行。
CREATE TABLE IF NOT EXISTS public.app_source_migration (
    app_id BIGINT PRIMARY KEY REFERENCES public.app (id),
    migration_id UUID NOT NULL UNIQUE,
    repository_id UUID NOT NULL UNIQUE,
    owner_id BIGINT NOT NULL,
    epoch TEXT NOT NULL CHECK (length(epoch) > 0),
    source_fingerprint TEXT NOT NULL CHECK (source_fingerprint ~ '^[0-9a-f]{64}$'),
    input_fingerprint TEXT NOT NULL CHECK (input_fingerprint ~ '^[0-9a-f]{64}$'),
    inventory_fingerprint TEXT NOT NULL CHECK (inventory_fingerprint ~ '^[0-9a-f]{64}$'),
    commit_id TEXT CHECK (commit_id ~ '^[0-9a-f]{40}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at TIMESTAMPTZ,
    CHECK (commit_id IS NULL OR completed_at IS NOT NULL),
    UNIQUE (app_id, repository_id, migration_id)
);

CREATE TABLE IF NOT EXISTS public.app_source_legacy_delivery (
    app_id BIGINT PRIMARY KEY REFERENCES public.app (id),
    preview_relative TEXT,
    download_relative TEXT,
    deploy_key TEXT
);

ALTER TABLE public.generation_source_revision
    ALTER COLUMN task_id DROP NOT NULL,
    ADD COLUMN IF NOT EXISTS kind TEXT NOT NULL DEFAULT 'GENERATION',
    ADD COLUMN IF NOT EXISTS migration_id UUID;

ALTER TABLE public.generation_source_revision
    DROP CONSTRAINT IF EXISTS generation_source_revision_origin,
    DROP CONSTRAINT IF EXISTS generation_source_revision_migration_fk,
    ADD CONSTRAINT generation_source_revision_origin CHECK (
        (kind = 'GENERATION' AND task_id IS NOT NULL AND migration_id IS NULL)
        OR (kind = 'IMPORT' AND task_id IS NULL AND migration_id IS NOT NULL)
    ),
    ADD CONSTRAINT generation_source_revision_migration_fk
        FOREIGN KEY (app_id, repository_id, migration_id)
        REFERENCES public.app_source_migration (app_id, repository_id, migration_id);

CREATE UNIQUE INDEX IF NOT EXISTS generation_source_revision_one_import
    ON public.generation_source_revision (migration_id) WHERE migration_id IS NOT NULL;
