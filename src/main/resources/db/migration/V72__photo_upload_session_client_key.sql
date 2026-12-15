ALTER TABLE photo_upload_sessions
    ADD COLUMN client_key VARCHAR(128);

CREATE INDEX idx_photo_upload_sessions_batch
    ON photo_upload_sessions (member_id, upload_batch_id, bunch_id);
