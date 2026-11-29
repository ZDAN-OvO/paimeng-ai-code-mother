BEGIN;

CREATE TABLE IF NOT EXISTS user_image_attachment (
    id bigint PRIMARY KEY,
    user_id bigint NOT NULL,
    app_id bigint,
    object_key text NOT NULL UNIQUE,
    public_object_key text,
    public_url text,
    published_at timestamptz,
    mime_type text NOT NULL,
    size_bytes bigint NOT NULL CHECK (size_bytes BETWEEN 1 AND 5242880),
    width integer NOT NULL CHECK (width BETWEEN 1 AND 16000),
    height integer NOT NULL CHECK (height BETWEEN 1 AND 16000),
    create_time timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (width::bigint * height <= 40000000),
    CHECK ((public_object_key IS NULL) = (public_url IS NULL)),
    CHECK (published_at IS NULL OR public_object_key IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS user_image_attachment_user_created_idx
    ON user_image_attachment(user_id, create_time DESC);

ALTER TABLE app ADD COLUMN IF NOT EXISTS init_image_ids jsonb;
ALTER TABLE generation_task
    ADD COLUMN IF NOT EXISTS image_attachments jsonb,
    ADD COLUMN IF NOT EXISTS image_asset_reservations jsonb,
    ADD COLUMN IF NOT EXISTS asset_publish_manifest jsonb;

COMMIT;
