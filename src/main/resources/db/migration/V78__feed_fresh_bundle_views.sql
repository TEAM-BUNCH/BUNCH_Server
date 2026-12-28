-- Which just-published bundle of the member's own bunch was already put at the top of the member's feed,
-- so it is shown once per member (feed 6.1.1 logic 7). Only these bundles are recorded, nothing else.
CREATE TABLE feed_fresh_bundle_views (
    member_id BIGINT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    bundle_id BIGINT NOT NULL REFERENCES bundles(id) ON DELETE CASCADE,
    seen_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (member_id, bundle_id)
);

CREATE INDEX ix_feed_fresh_bundle_views_bundle ON feed_fresh_bundle_views (bundle_id);
