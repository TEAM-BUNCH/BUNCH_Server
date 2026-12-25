CREATE TABLE photo_upload_sessions (
    id UUID PRIMARY KEY,
    bunch_id BIGINT NOT NULL REFERENCES bunches(id) ON DELETE CASCADE,
    member_id BIGINT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    staging_object_key TEXT NOT NULL UNIQUE,
    content_type VARCHAR(32) NOT NULL,
    content_length BIGINT NOT NULL,
    expected_file_hash VARCHAR(64),
    upload_batch_id UUID NOT NULL,
    captured_date DATE,
    captured_time TIME,
    captured_millis INTEGER,
    captured_utc_offset VARCHAR(6),
    original_file_hash VARCHAR(64),
    source_type VARCHAR(16),
    device_model VARCHAR(64),
    status VARCHAR(16) NOT NULL,
    photo_id BIGINT REFERENCES photos(id) ON DELETE SET NULL,
    upload_result VARCHAR(32),
    error_code VARCHAR(32),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_photo_upload_session_content_length
        CHECK (content_length BETWEEN 1 AND 31457280),
    CONSTRAINT ck_photo_upload_session_expected_hash
        CHECK (expected_file_hash IS NULL OR expected_file_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_photo_upload_session_original_hash
        CHECK (original_file_hash IS NULL OR original_file_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_photo_upload_session_captured_time
        CHECK (captured_time IS NULL OR captured_date IS NOT NULL),
    CONSTRAINT ck_photo_upload_session_captured_millis
        CHECK (captured_millis IS NULL OR (captured_millis BETWEEN 0 AND 999 AND captured_time IS NOT NULL)),
    CONSTRAINT ck_photo_upload_session_status
        CHECK (status IN ('PRESIGNED', 'PROCESSING', 'READY', 'FAILED')),
    CONSTRAINT ck_photo_upload_session_upload_result
        CHECK (upload_result IS NULL OR upload_result IN ('STORED', 'MERGED', 'ALREADY_UPLOADED'))
);

CREATE INDEX idx_photo_upload_sessions_owner
    ON photo_upload_sessions (bunch_id, member_id, created_at DESC);

CREATE INDEX idx_photo_upload_sessions_status_expires
    ON photo_upload_sessions (status, expires_at);
