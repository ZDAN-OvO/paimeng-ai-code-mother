BEGIN;

CREATE TABLE IF NOT EXISTS public.app_source_backup_queue (
    app_id BIGINT NOT NULL REFERENCES public.app_source_workspace (app_id),
    repository_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    generation BIGINT NOT NULL CHECK (generation > 0),
    commit_id TEXT NOT NULL CHECK (commit_id ~ '^[0-9a-f]{40}$'),
    phase TEXT NOT NULL DEFAULT 'QUEUED' CHECK (phase IN ('QUEUED', 'COVERED', 'ABANDONED')),
    queued_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (app_id, repository_id, revision)
);
CREATE INDEX IF NOT EXISTS app_source_backup_queue_pending ON public.app_source_backup_queue (queued_at, app_id)
    WHERE phase = 'QUEUED';

CREATE TABLE IF NOT EXISTS public.app_source_backup (
    backup_id UUID PRIMARY KEY,
    app_id BIGINT NOT NULL,
    repository_id UUID NOT NULL,
    generation BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    head TEXT NOT NULL CHECK (head ~ '^[0-9a-f]{40}$'),
    retained TEXT NOT NULL,
    git_manifest TEXT,
    bundle_key TEXT NOT NULL UNIQUE,
    manifest_key TEXT NOT NULL UNIQUE,
    bundle_bytes BIGINT CHECK (bundle_bytes > 0),
    bundle_sha TEXT CHECK (bundle_sha ~ '^[0-9a-f]{64}$'),
    manifest_bytes BIGINT CHECK (manifest_bytes > 0),
    manifest_sha TEXT CHECK (manifest_sha ~ '^[0-9a-f]{64}$'),
    put_bundle_started BOOLEAN NOT NULL DEFAULT FALSE,
    put_bundle_settled BOOLEAN NOT NULL DEFAULT FALSE,
    put_manifest_started BOOLEAN NOT NULL DEFAULT FALSE,
    put_manifest_settled BOOLEAN NOT NULL DEFAULT FALSE,
    phase TEXT NOT NULL CHECK (phase IN ('PINNING', 'PINNED', 'STAGED', 'VERIFIED', 'RETIRED', 'DELETE_PENDING', 'DELETED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    verified_at TIMESTAMPTZ,
    retry_after TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (app_id, repository_id, revision) REFERENCES public.app_source_backup_queue (app_id, repository_id, revision),
    UNIQUE (app_id, repository_id, backup_id),
    CHECK (NOT put_bundle_settled OR put_bundle_started),
    CHECK (NOT put_manifest_settled OR put_manifest_started),
    CHECK (phase <> 'VERIFIED' OR (verified_at IS NOT NULL AND put_bundle_settled AND put_manifest_settled))
);
ALTER TABLE public.app_source_backup
    ADD COLUMN IF NOT EXISTS put_bundle_absence_evidence TEXT,
    ADD COLUMN IF NOT EXISTS put_manifest_absence_evidence TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS app_source_backup_inflight ON public.app_source_backup (app_id, repository_id)
    WHERE phase IN ('PINNING', 'PINNED', 'STAGED');
CREATE INDEX IF NOT EXISTS app_source_backup_available ON public.app_source_backup (app_id, repository_id, revision DESC, verified_at DESC)
    WHERE phase = 'VERIFIED';

CREATE TABLE IF NOT EXISTS public.app_source_backup_ref (
    app_id BIGINT NOT NULL,
    repository_id UUID NOT NULL,
    ref_id UUID NOT NULL,
    backup_id UUID NOT NULL,
    target_commit TEXT NOT NULL CHECK (target_commit ~ '^[0-9a-f]{40}$'),
    kind TEXT NOT NULL CHECK (kind IN ('PUBLICATION', 'RECOVERY')),
    PRIMARY KEY (app_id, repository_id, ref_id),
    FOREIGN KEY (app_id, repository_id, backup_id) REFERENCES public.app_source_backup (app_id, repository_id, backup_id)
);
CREATE INDEX IF NOT EXISTS app_source_backup_ref_backup ON public.app_source_backup_ref (backup_id);

CREATE TABLE IF NOT EXISTS public.app_source_recovery (
    recovery_id UUID PRIMARY KEY,
    app_id BIGINT NOT NULL REFERENCES public.app_source_workspace (app_id),
    repository_id UUID NOT NULL,
    reclaimed_generation BIGINT NOT NULL CHECK (reclaimed_generation > 0),
    backup_id UUID,
    head TEXT CHECK (head ~ '^[0-9a-f]{40}$'),
    lost_after_revision BIGINT,
    lost_through_revision BIGINT,
    phase TEXT NOT NULL CHECK (phase IN ('ISOLATING', 'RECLAIMED', 'RESTORING', 'RESTORED', 'NO_BACKUP', 'CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (app_id, repository_id, backup_id) REFERENCES public.app_source_backup (app_id, repository_id, backup_id),
    UNIQUE (app_id, repository_id, reclaimed_generation),
    CHECK ((backup_id IS NULL) = (head IS NULL))
);

ALTER TABLE public.app_source_recovery
    ADD COLUMN IF NOT EXISTS build_stop_proofs JSONB NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(build_stop_proofs) = 'array');

CREATE TABLE IF NOT EXISTS public.app_source_tombstone (
    app_id BIGINT NOT NULL REFERENCES public.app_source_workspace (app_id),
    repository_id UUID NOT NULL,
    generation BIGINT NOT NULL CHECK (generation > 0),
    deletion_requested_at TIMESTAMPTZ NOT NULL,
    object_key TEXT NOT NULL UNIQUE,
    verified_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    PRIMARY KEY (app_id, repository_id),
    CHECK (completed_at IS NULL OR verified_at IS NOT NULL)
);

COMMIT;
