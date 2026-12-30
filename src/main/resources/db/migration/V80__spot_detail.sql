ALTER TABLE feed_advertisements ADD COLUMN description TEXT;
ALTER TABLE spot_drafts ADD COLUMN description TEXT;

-- Keep the first photo on the parent for existing readers. Drafts and ads share an id sequence.
CREATE TABLE spot_extra_photos (
    advertisement_id BIGINT REFERENCES feed_advertisements(id) ON DELETE CASCADE,
    draft_id BIGINT REFERENCES spot_drafts(id) ON DELETE CASCADE,
    spot_id BIGINT GENERATED ALWAYS AS (COALESCE(advertisement_id, draft_id)) STORED,
    position SMALLINT NOT NULL CHECK (position BETWEEN 2 AND 4),
    photo_asset_id BIGINT REFERENCES image_assets(id) ON DELETE RESTRICT,
    photo_url TEXT,
    PRIMARY KEY (spot_id, position),
    CHECK (num_nonnulls(advertisement_id, draft_id) = 1),
    CHECK (num_nonnulls(photo_asset_id, photo_url) = 1)
);
