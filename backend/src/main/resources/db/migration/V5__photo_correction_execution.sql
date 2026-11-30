ALTER TABLE photo_correction ADD COLUMN execution_started_at timestamptz;

-- A reservation outlives the correction row so cascade deletion cannot lose an
-- in-flight artifact. Keys are unique and are never reused.
CREATE TABLE photo_correction_artifact (
    file_key text PRIMARY KEY,
    correction_id uuid NOT NULL,
    state text NOT NULL CHECK (state IN ('writing', 'retained', 'delete_pending')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (btrim(file_key) <> '')
);
CREATE INDEX photo_correction_artifact_state_idx
    ON photo_correction_artifact (state, created_at);

-- Preserve previews created by the V4 state foundation as retained artifacts.
INSERT INTO photo_correction_artifact(file_key, correction_id, state)
SELECT preview_file_key, id, 'retained'
FROM photo_correction
WHERE preview_file_key IS NOT NULL
ON CONFLICT (file_key) DO NOTHING;

CREATE FUNCTION photo_correction_queue_artifact() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.preview_file_key IS NOT NULL THEN
            INSERT INTO photo_correction_artifact(file_key, correction_id, state)
            VALUES (OLD.preview_file_key, OLD.id, 'delete_pending')
            ON CONFLICT (file_key) DO UPDATE SET state = 'delete_pending';
            INSERT INTO file_cleanup(file_key) VALUES (OLD.preview_file_key) ON CONFLICT DO NOTHING;
        END IF;
        RETURN OLD;
    END IF;
    IF OLD.preview_file_key IS NOT NULL AND OLD.preview_file_key IS DISTINCT FROM NEW.preview_file_key THEN
        INSERT INTO photo_correction_artifact(file_key, correction_id, state)
        VALUES (OLD.preview_file_key, OLD.id, 'delete_pending')
        ON CONFLICT (file_key) DO UPDATE SET state = 'delete_pending';
        INSERT INTO file_cleanup(file_key) VALUES (OLD.preview_file_key) ON CONFLICT DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER photo_correction_queue_artifact_update
    AFTER UPDATE OF preview_file_key ON photo_correction
    FOR EACH ROW EXECUTE FUNCTION photo_correction_queue_artifact();
CREATE TRIGGER photo_correction_queue_artifact_delete
    AFTER DELETE ON photo_correction
    FOR EACH ROW EXECUTE FUNCTION photo_correction_queue_artifact();
