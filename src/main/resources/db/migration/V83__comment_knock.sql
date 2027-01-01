ALTER TABLE bundle_requests ADD COLUMN knock_result TEXT;

ALTER TABLE notifications DROP CONSTRAINT ck_notifications_type,
    ADD CONSTRAINT ck_notifications_type
        CHECK (type IN (
            'DRAFT_PARTICIPANT_ADDED',
            'DRAFT_ACTIVITY',
            'COMMENT_REMINDER',
            'COMMENT_KNOCK',
            'DRAFT_PARTICIPANT_REMOVED',
            'DRAFT_READY_TO_PUBLISH',
            'DRAFT_PARTICIPANTS_INSUFFICIENT',
            'BUNDLE_PUBLISHED',
            'CANDIDATE_CREATED',
            'CHARACTER_GROWN',
            'MEMBER_JOINED',
            'CO_OWNER_GRANTED',
            'CO_OWNER_REVOKED',
            'OWNER_TRANSFERRED',
            'MEMBER_REMOVED',
            'BUNCH_DELETED',
            'BUNCH_VISIBILITY_CHANGED',
            'BUNCH_FOLLOWED',
            'FOLLOW_REQUESTED',
            'FOLLOW_REQUEST_APPROVED',
            'SOCIAL_COMMENT_CREATED',
            'BUNDLE_LIKED'
        ));

ALTER TABLE push_jobs DROP CONSTRAINT ck_push_jobs_type,
    ADD CONSTRAINT ck_push_jobs_type
        CHECK (type IN (
            'DRAFT_PARTICIPANT_ADDED',
            'DRAFT_ACTIVITY',
            'COMMENT_REMINDER',
            'COMMENT_KNOCK',
            'DRAFT_PARTICIPANT_REMOVED',
            'DRAFT_READY_TO_PUBLISH',
            'DRAFT_PARTICIPANTS_INSUFFICIENT',
            'BUNDLE_PUBLISHED',
            'CANDIDATE_CREATED',
            'CHARACTER_GROWN',
            'MEMBER_JOINED',
            'CO_OWNER_GRANTED',
            'CO_OWNER_REVOKED',
            'OWNER_TRANSFERRED',
            'MEMBER_REMOVED',
            'BUNCH_DELETED',
            'BUNCH_VISIBILITY_CHANGED',
            'BUNCH_FOLLOWED',
            'FOLLOW_REQUESTED',
            'FOLLOW_REQUEST_APPROVED',
            'SOCIAL_COMMENT_CREATED',
            'BUNDLE_LIKED',
            'BUNCH_SUSPENDED',
            'BUNCH_SUSPENSION_RELEASED',
            'MEMBER_SUSPENDED',
            'MEMBER_SUSPENSION_RELEASED'
        ));

CREATE INDEX ix_notifications_knock_bundle_time
    ON notifications ((target ->> 'bundleId'), created_at DESC)
    WHERE type = 'COMMENT_KNOCK';
