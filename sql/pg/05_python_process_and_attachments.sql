-- 在 Python 历史数据库执行，依赖 04_python_generation_history.sql。
BEGIN;

ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS process_record JSONB;
ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS attachments JSONB;
ALTER TABLE generation_message_tasks ALTER COLUMN status TYPE VARCHAR(16);

DO $$
DECLARE
    old_constraint text;
BEGIN
    FOR old_constraint IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attname = 'status'
        WHERE c.conrelid = 'generation_message_tasks'::regclass
          AND c.contype = 'c'
          AND c.conkey = ARRAY[a.attnum]
          -- 扩宽 VARCHAR 时 PostgreSQL 可能将数组类型转换移到每个元素。
          AND pg_get_expr(c.conbin, c.conrelid) IN (
              '((status)::text = ANY ((ARRAY[''success''::character varying, ''failed''::character varying])::text[]))',
              '((status)::text = ANY (ARRAY[(''success''::character varying)::text, (''failed''::character varying)::text]))'
          )
    LOOP
        EXECUTE format('ALTER TABLE generation_message_tasks DROP CONSTRAINT %I', old_constraint);
    END LOOP;

    IF NOT EXISTS (
        SELECT FROM pg_constraint
        WHERE conrelid = 'generation_message_tasks'::regclass
          AND conname = 'chk_generation_message_tasks_status'
    ) THEN
        ALTER TABLE generation_message_tasks
            ADD CONSTRAINT chk_generation_message_tasks_status CHECK (status IN ('success', 'failed', 'cancelled'));
    END IF;
END;
$$;

COMMIT;
