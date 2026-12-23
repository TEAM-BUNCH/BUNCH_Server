-- A personal hide and a shown place are about the place, not about the advertisement (feed 6.1.5).
-- An operator may move an advertisement to another place later, so the place is kept as it was at that time.

ALTER TABLE feed_advertisement_hides
    ADD COLUMN place_provider VARCHAR(32),
    ADD COLUMN place_external_id VARCHAR(128);

UPDATE feed_advertisement_hides h
SET place_provider = a.place_provider, place_external_id = a.place_external_id
FROM feed_advertisements a
WHERE a.id = h.advertisement_id;

ALTER TABLE feed_advertisement_hides
    ALTER COLUMN place_provider SET NOT NULL,
    ALTER COLUMN place_external_id SET NOT NULL;

-- One advertisement can be hidden once for each place it has had. The place an advertisement was moved to
-- is hidden by its own row, while the row of the place it left stays.
ALTER TABLE feed_advertisement_hides DROP CONSTRAINT feed_advertisement_hides_pkey;
ALTER TABLE feed_advertisement_hides
    ADD PRIMARY KEY (member_id, advertisement_id, place_provider, place_external_id);

CREATE INDEX ix_advertisement_hides_member_place
    ON feed_advertisement_hides (member_id, place_provider, place_external_id);

-- V72 remembered which advertisement was shown. The round is by place, and a place stays counted when its
-- advertisement is moved or deleted, so the views are rebuilt with the place as the key.
CREATE TABLE feed_advertisement_place_views (
    member_id BIGINT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    place_provider VARCHAR(32) NOT NULL,
    place_external_id VARCHAR(128) NOT NULL,
    -- False once the member has been through every place and a new round started.
    in_cycle BOOLEAN NOT NULL,
    -- The highest value is the place shown last.
    view_order BIGINT NOT NULL,
    PRIMARY KEY (member_id, place_provider, place_external_id)
);

INSERT INTO feed_advertisement_place_views (member_id, place_provider, place_external_id, in_cycle, view_order)
SELECT v.member_id, a.place_provider, a.place_external_id, bool_or(v.in_cycle), max(v.view_order)
FROM feed_advertisement_views v
JOIN feed_advertisements a ON a.id = v.advertisement_id
GROUP BY v.member_id, a.place_provider, a.place_external_id;

DROP TABLE feed_advertisement_views;
ALTER TABLE feed_advertisement_place_views RENAME TO feed_advertisement_views;
ALTER INDEX feed_advertisement_place_views_pkey RENAME TO feed_advertisement_views_pkey;
