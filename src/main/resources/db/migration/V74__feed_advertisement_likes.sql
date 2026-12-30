-- One like of a bunch on a BUNCH SPOT (feed 6.1.5). Who pressed it is not kept, so leaving the service keeps it.
CREATE TABLE feed_advertisement_likes (
    bunch_id BIGINT NOT NULL REFERENCES bunches(id) ON DELETE CASCADE,
    advertisement_id BIGINT NOT NULL REFERENCES feed_advertisements(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (bunch_id, advertisement_id)
);

CREATE INDEX ix_advertisement_likes_advertisement ON feed_advertisement_likes (advertisement_id);
