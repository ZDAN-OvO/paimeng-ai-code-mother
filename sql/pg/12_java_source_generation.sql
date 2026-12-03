BEGIN;

ALTER TABLE public.generation_task
    ALTER COLUMN staging_path DROP NOT NULL,
    ALTER COLUMN current_path DROP NOT NULL,
    ALTER COLUMN backup_path DROP NOT NULL,
    ADD COLUMN IF NOT EXISTS source_repository_id UUID,
    ADD COLUMN IF NOT EXISTS source_generation BIGINT,
    ADD COLUMN IF NOT EXISTS source_settled BOOLEAN NOT NULL DEFAULT FALSE;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'public.generation_task'::regclass AND conname = 'generation_task_source_location'
    ) THEN
        ALTER TABLE public.generation_task ADD CONSTRAINT generation_task_source_location CHECK (
            (source_repository_id IS NULL AND source_generation IS NULL
                AND staging_path IS NOT NULL AND current_path IS NOT NULL AND backup_path IS NOT NULL)
            OR
            (source_repository_id IS NOT NULL AND source_generation IS NOT NULL AND source_generation > 0
                AND staging_path IS NULL AND current_path IS NULL AND backup_path IS NULL)
        );
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS public.generation_source_operation (
    task_id UUID NOT NULL REFERENCES public.generation_task (task_id),
    kind TEXT NOT NULL,
    operation_id UUID NOT NULL,
    fingerprint TEXT NOT NULL,
    intent JSONB,
    result JSONB,
    payload BYTEA,
    PRIMARY KEY (task_id, kind, operation_id)
);
CREATE INDEX IF NOT EXISTS generation_source_operation_pending ON public.generation_source_operation (task_id, kind, operation_id)
    WHERE result IS NULL;

CREATE TABLE IF NOT EXISTS public.generation_source_revision (
    app_id BIGINT NOT NULL,
    repository_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    commit_id TEXT NOT NULL,
    task_id UUID NOT NULL REFERENCES public.generation_task (task_id),
    PRIMARY KEY (app_id, repository_id, revision),
    UNIQUE (app_id, repository_id, commit_id)
);

CREATE TABLE IF NOT EXISTS public.generation_source_build (
    build_id UUID PRIMARY KEY,
    task_id UUID NOT NULL REFERENCES public.generation_task (task_id),
    operation_id UUID NOT NULL,
    phase TEXT NOT NULL,
    history BOOLEAN NOT NULL,
    commit_id TEXT NOT NULL,
    revision BIGINT NOT NULL,
    input_hash TEXT NOT NULL,
    lockfile_hash TEXT,
    fingerprint TEXT NOT NULL,
    execution_token_hash TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('preparing', 'running', 'received', 'succeeded', 'failed', 'cancelled')),
    result JSONB,
    receipt JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (task_id, operation_id, phase)
);
CREATE INDEX IF NOT EXISTS generation_source_build_pending ON public.generation_source_build (task_id, build_id)
    WHERE status IN ('preparing', 'running', 'received');

COMMIT;
