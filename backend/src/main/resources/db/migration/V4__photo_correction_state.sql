-- Durable correction attempts are retained until the owning listing is deleted.
ALTER TABLE listing
    ADD COLUMN photo_correction_revision bigint NOT NULL DEFAULT 0
        CHECK (photo_correction_revision >= 0),
    ADD COLUMN photo_correction_id uuid;

-- Preserve the legacy UUID-v7 order, then make active order an explicit property.
ALTER TABLE photo ADD COLUMN sort_order integer;
UPDATE photo p SET sort_order = ranked.position
FROM (
    SELECT id, row_number() OVER (PARTITION BY listing_id ORDER BY id) - 1 AS position
    FROM photo
) ranked
WHERE p.id = ranked.id;
ALTER TABLE photo ALTER COLUMN sort_order SET NOT NULL;
ALTER TABLE photo ADD CONSTRAINT photo_sort_order_nonnegative CHECK (sort_order >= 0);
ALTER TABLE photo ADD COLUMN archive_for_id uuid;
ALTER TABLE photo ADD CONSTRAINT photo_not_archived_for_self CHECK (archive_for_id IS NULL OR archive_for_id <> id);
ALTER TABLE photo ADD CONSTRAINT photo_listing_id_id_key UNIQUE (listing_id, id);
ALTER TABLE photo ADD CONSTRAINT photo_archive_for_same_listing_fk
    FOREIGN KEY (listing_id, archive_for_id) REFERENCES photo (listing_id, id)
    ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;
CREATE UNIQUE INDEX photo_active_order_idx ON photo (listing_id, sort_order)
    WHERE archive_for_id IS NULL;
CREATE INDEX photo_active_listing_order_idx ON photo (listing_id, sort_order, id)
    WHERE archive_for_id IS NULL;

CREATE FUNCTION photo_assign_sort_order() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    -- Serializes even direct repository inserts; normal mutation paths already hold this lock.
    PERFORM 1 FROM listing WHERE id = NEW.listing_id FOR UPDATE;
    IF NEW.archive_for_id IS NULL AND NEW.sort_order IS NULL THEN
        SELECT COALESCE(MAX(sort_order) + 1, 0) INTO NEW.sort_order
        FROM photo WHERE listing_id = NEW.listing_id AND archive_for_id IS NULL;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER photo_assign_sort_order_before_insert
    BEFORE INSERT ON photo FOR EACH ROW EXECUTE FUNCTION photo_assign_sort_order();

CREATE TABLE photo_correction (
    id uuid PRIMARY KEY,
    listing_id uuid NOT NULL REFERENCES listing ON DELETE CASCADE,
    source_photo_id uuid NOT NULL,
    improvement_type text NOT NULL CHECK (improvement_type IN ('clutter')),
    instruction text NOT NULL CHECK (instruction ~ '\S'),
    status text NOT NULL CHECK (status IN ('processing', 'ready', 'failed')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    deadline_at timestamptz NOT NULL,
    completed_at timestamptz,
    preview_file_key text UNIQUE,
    preview_mime_type text CHECK (preview_mime_type IN ('image/jpeg', 'image/png')),
    preview_size_bytes integer CHECK (preview_size_bytes > 0),
    error_code text,
    error_detail text,
    CHECK (deadline_at > created_at),
    UNIQUE (listing_id, id),
    CHECK ((status = 'ready' AND preview_file_key IS NOT NULL AND btrim(preview_file_key) <> ''
        AND preview_mime_type IS NOT NULL AND preview_size_bytes IS NOT NULL
        AND preview_size_bytes BETWEEN 1 AND 15000000)
        OR (status <> 'ready' AND preview_file_key IS NULL
        AND preview_mime_type IS NULL AND preview_size_bytes IS NULL)),
    CHECK ((status = 'processing') = (completed_at IS NULL)),
    CHECK (status <> 'ready' OR completed_at IS NOT NULL),
    CHECK ((status = 'failed' AND error_code IS NOT NULL AND btrim(error_code) <> ''
        AND error_detail IS NOT NULL AND btrim(error_detail) <> '')
        OR (status <> 'failed' AND error_code IS NULL AND error_detail IS NULL))
);
CREATE INDEX photo_correction_listing_created_idx
    ON photo_correction (listing_id, created_at DESC);
CREATE INDEX photo_correction_expiry_idx
    ON photo_correction (deadline_at) WHERE status = 'processing';
ALTER TABLE listing ADD CONSTRAINT listing_current_photo_correction_fk
    FOREIGN KEY (id, photo_correction_id) REFERENCES photo_correction (listing_id, id)
    DEFERRABLE INITIALLY DEFERRED;
