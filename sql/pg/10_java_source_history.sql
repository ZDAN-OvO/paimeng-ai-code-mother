BEGIN;

ALTER TABLE public.app
    ADD COLUMN IF NOT EXISTS source_versioned BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS public.app_source_workspace (
    app_id               BIGINT PRIMARY KEY REFERENCES public.app (id),
    owner_id             BIGINT NOT NULL,
    repository_id        UUID NOT NULL UNIQUE,
    workspace_generation BIGINT NOT NULL DEFAULT 1 CHECK (workspace_generation > 0),
    workspace_status     TEXT NOT NULL DEFAULT 'NEW'
                         CHECK (workspace_status IN ('NEW', 'ACTIVE', 'RECLAIMED', 'DELETING')),
    deletion_requested_at TIMESTAMPTZ,
    CHECK ((workspace_status = 'DELETING') = (deletion_requested_at IS NOT NULL))
);

ALTER TABLE public.app_source_workspace
    ADD COLUMN IF NOT EXISTS last_access_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();

COMMIT;
