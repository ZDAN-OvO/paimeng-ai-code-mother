BEGIN;

ALTER TABLE public.app
    ADD COLUMN IF NOT EXISTS "agAppMemory" TEXT NOT NULL DEFAULT '' CHECK (octet_length("agAppMemory") <= 4096),
    ADD COLUMN IF NOT EXISTS "agAppMemoryVersion" BIGINT NOT NULL DEFAULT 0 CHECK ("agAppMemoryVersion" >= 0);

ALTER TABLE public."user"
    ADD COLUMN IF NOT EXISTS "agUserPreference" TEXT NOT NULL DEFAULT '' CHECK (octet_length("agUserPreference") <= 4096),
    ADD COLUMN IF NOT EXISTS "agUserPreferenceVersion" BIGINT NOT NULL DEFAULT 0 CHECK ("agUserPreferenceVersion" >= 0),
    ADD COLUMN IF NOT EXISTS "agUserPortrait" TEXT NOT NULL DEFAULT '' CHECK (octet_length("agUserPortrait") <= 4096),
    ADD COLUMN IF NOT EXISTS "agUserPortraitVersion" BIGINT NOT NULL DEFAULT 0 CHECK ("agUserPortraitVersion" >= 0);

ALTER TABLE public.generation_task
    ADD COLUMN IF NOT EXISTS memory_mode TEXT NOT NULL DEFAULT 'legacy'
        CHECK (memory_mode IN ('legacy', 'enabled', 'read-only')),
    ADD COLUMN IF NOT EXISTS memory_stages JSONB NOT NULL DEFAULT '[]',
    ADD COLUMN IF NOT EXISTS memory_changes JSONB,
    ADD COLUMN IF NOT EXISTS memory_outcomes JSONB,
    ADD COLUMN IF NOT EXISTS chat_only BOOLEAN NOT NULL DEFAULT FALSE;

-- 逻辑删除和清除记忆在同一次行更新中执行，覆盖所有软删除入口。
CREATE OR REPLACE FUNCTION public.clear_deleted_agent_memory()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_TABLE_NAME = 'app' THEN
        NEW."agAppMemory" := '';
        NEW."agAppMemoryVersion" := LEAST(OLD."agAppMemoryVersion"::numeric + 1, 9223372036854775807);
    ELSE
        NEW."agUserPreference" := '';
        NEW."agUserPortrait" := '';
        NEW."agUserPreferenceVersion" := LEAST(OLD."agUserPreferenceVersion"::numeric + 1, 9223372036854775807);
        NEW."agUserPortraitVersion" := LEAST(OLD."agUserPortraitVersion"::numeric + 1, 9223372036854775807);
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER clear_deleted_agent_memory
    BEFORE UPDATE OF "isDelete" ON public.app
    FOR EACH ROW WHEN (OLD."isDelete" = 0 AND NEW."isDelete" <> 0)
    EXECUTE FUNCTION public.clear_deleted_agent_memory();

CREATE OR REPLACE TRIGGER clear_deleted_agent_memory
    BEFORE UPDATE OF "isDelete" ON public."user"
    FOR EACH ROW WHEN (OLD."isDelete" = 0 AND NEW."isDelete" <> 0)
    EXECUTE FUNCTION public.clear_deleted_agent_memory();

COMMIT;
