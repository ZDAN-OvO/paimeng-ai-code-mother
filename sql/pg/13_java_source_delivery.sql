BEGIN;

CREATE TABLE IF NOT EXISTS public.app_source_artifact (
    artifact_id UUID PRIMARY KEY,
    app_id BIGINT NOT NULL REFERENCES public.app(id),
    repository_id UUID NOT NULL,
    generation BIGINT NOT NULL,
    commit_id TEXT NOT NULL,
    revision BIGINT NOT NULL,
    history BOOLEAN NOT NULL,
    capability UUID NOT NULL UNIQUE,
    hashes JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ,
    ready BOOLEAN NOT NULL DEFAULT FALSE,
    invalidated BOOLEAN NOT NULL DEFAULT FALSE,
    retired BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS app_source_artifact_current ON public.app_source_artifact
    (app_id, generation, revision DESC, created_at DESC)
    WHERE ready AND NOT history AND NOT invalidated AND NOT retired;

CREATE TABLE IF NOT EXISTS public.app_source_confirmation (
    confirmation_id UUID PRIMARY KEY,
    token_hash TEXT NOT NULL UNIQUE,
    app_id BIGINT NOT NULL REFERENCES public.app(id),
    owner_id BIGINT NOT NULL,
    repository_id UUID NOT NULL,
    artifact_id UUID NOT NULL REFERENCES public.app_source_artifact(artifact_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL
);
ALTER TABLE public.app_source_confirmation
    ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();
CREATE INDEX IF NOT EXISTS app_source_confirmation_artifact ON public.app_source_confirmation (artifact_id, expires_at);

CREATE TABLE IF NOT EXISTS public.app_source_release (
    release_id UUID PRIMARY KEY REFERENCES public.app_source_confirmation(confirmation_id),
    app_id BIGINT NOT NULL REFERENCES public.app(id),
    repository_id UUID NOT NULL,
    generation BIGINT NOT NULL,
    artifact_id UUID NOT NULL REFERENCES public.app_source_artifact(artifact_id),
    deploy_key TEXT NOT NULL,
    previous_id UUID REFERENCES public.app_source_release(release_id),
    backup_id UUID NOT NULL REFERENCES public.app_source_backup(backup_id),
    phase TEXT NOT NULL CHECK (phase IN ('PREPARING', 'STAGED', 'CURRENT', 'SUPERSEDED', 'ABORTED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    recovered_at TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    superseded_at TIMESTAMPTZ,
    backup_verified BOOLEAN NOT NULL DEFAULT FALSE,
    backup_attempt_at TIMESTAMPTZ,
    backup_checked_at TIMESTAMPTZ,
    retired BOOLEAN NOT NULL DEFAULT FALSE,
    reference_released BOOLEAN NOT NULL DEFAULT FALSE,
    screenshot_attempt_at TIMESTAMPTZ,
    screenshot_done BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS app_source_release_current ON public.app_source_release (app_id)
    WHERE phase = 'CURRENT';
CREATE UNIQUE INDEX IF NOT EXISTS app_source_release_pending ON public.app_source_release (app_id)
    WHERE phase IN ('PREPARING', 'STAGED');

COMMIT;
