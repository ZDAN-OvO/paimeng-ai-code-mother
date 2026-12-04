-- 由离线迁移命令与 SQL 14 在同一会话锁及事务中执行。
-- 每个迁入应用独立签名；状态不写库，撤销时轮换种子。
ALTER TABLE public.app_source_legacy_delivery
    ADD COLUMN IF NOT EXISTS preview_secret uuid NOT NULL DEFAULT gen_random_uuid();

-- 即使新版后来被退役，也不能重新接受旧能力链接。
CREATE INDEX IF NOT EXISTS app_source_artifact_fixed_delivery ON public.app_source_artifact (app_id, repository_id)
    WHERE ready AND NOT history;
