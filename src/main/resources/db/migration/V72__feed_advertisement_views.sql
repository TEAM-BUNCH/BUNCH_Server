-- Which BUNCH SPOT a member has been shown, so every place is shown once before any repeats (feed 6.1.5).
CREATE SEQUENCE feed_advertisement_view_order;

CREATE TABLE feed_advertisement_views (
    member_id BIGINT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    advertisement_id BIGINT NOT NULL REFERENCES feed_advertisements(id) ON DELETE CASCADE,
    -- False once the member has been through every place and a new round started.
    in_cycle BOOLEAN NOT NULL,
    -- The highest value is the place shown last.
    view_order BIGINT NOT NULL,
    PRIMARY KEY (member_id, advertisement_id)
);

CREATE INDEX ix_advertisement_views_advertisement ON feed_advertisement_views (advertisement_id);
