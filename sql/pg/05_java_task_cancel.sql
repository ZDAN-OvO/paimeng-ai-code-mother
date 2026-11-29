BEGIN;

ALTER TABLE generation_task ADD COLUMN IF NOT EXISTS cancel_requested_at TIMESTAMP;

DO $$
DECLARE
    status_check name;
BEGIN
    FOR status_check IN
        SELECT constraint_row.conname
        FROM pg_constraint AS constraint_row
        JOIN pg_attribute AS column_row
          ON column_row.attrelid = constraint_row.conrelid
         AND column_row.attname = 'status'
         AND constraint_row.conkey = ARRAY[column_row.attnum]
        WHERE constraint_row.conrelid = 'generation_task'::regclass
          AND constraint_row.contype = 'c'
    LOOP
        EXECUTE format('ALTER TABLE generation_task DROP CONSTRAINT %I', status_check);
    END LOOP;
END $$;

ALTER TABLE generation_task ADD CONSTRAINT generation_task_status_check
    CHECK (status IN ('RUNNING', 'COMMITTING', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

COMMIT;
