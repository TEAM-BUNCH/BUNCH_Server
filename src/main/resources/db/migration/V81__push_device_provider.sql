-- Older iOS-only writers omit provider. Keep their inserts and pending jobs valid.
ALTER TABLE push_devices
    ADD COLUMN provider VARCHAR(16) NOT NULL DEFAULT 'APNS',
    ADD CONSTRAINT ck_push_devices_provider CHECK (provider IN ('APNS', 'FCM_TOKEN', 'FCM_FID'));

-- During migration FCM accepts a FID in the token field too. One binding per target.
CREATE UNIQUE INDEX uk_push_devices_provider_environment_topic_token
    ON push_devices(environment, topic, token_hash, (provider = 'APNS'));
DROP INDEX uk_push_devices_environment_topic_token;
