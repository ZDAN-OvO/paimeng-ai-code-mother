-- 在 Python 历史库执行，保留已有会话记录。
BEGIN;

ALTER TABLE chat_sessions
    ADD COLUMN IF NOT EXISTS summary TEXT,
    ADD COLUMN IF NOT EXISTS summary_through_at TIMESTAMP(0) WITHOUT TIME ZONE,
    ADD COLUMN IF NOT EXISTS summary_through_id BIGINT;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'chat_sessions'::regclass AND conname = 'chk_chat_sessions_summary_cursor'
    ) THEN
        ALTER TABLE chat_sessions ADD CONSTRAINT chk_chat_sessions_summary_cursor CHECK (
            (summary IS NULL AND summary_through_at IS NULL AND summary_through_id IS NULL)
            OR (summary IS NOT NULL AND summary_through_at IS NOT NULL AND summary_through_id IS NOT NULL)
        );
    END IF;
END $$;

COMMIT;
