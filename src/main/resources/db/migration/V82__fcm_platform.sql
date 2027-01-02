-- The draft V81 contract was Android-only. Its FIDs can be retained.
-- Fail closed if a trial registration token exists: never relabel a token as a FID.
ALTER TABLE push_devices DROP CONSTRAINT ck_push_devices_provider;
UPDATE push_devices SET provider = 'FCM_ANDROID' WHERE provider = 'FCM_FID';
ALTER TABLE push_devices ADD CONSTRAINT ck_push_devices_provider
    CHECK (provider IN ('APNS', 'FCM_ANDROID', 'FCM_IOS'));
