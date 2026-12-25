-- Bunches a member opened from the bunch search, kept per member and current bunch (feed 6.4.2).
CREATE TABLE bunch_recent_searches (
    member_id BIGINT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    bunch_id BIGINT NOT NULL REFERENCES bunches(id) ON DELETE CASCADE,
    target_bunch_id BIGINT NOT NULL REFERENCES bunches(id) ON DELETE CASCADE,
    searched_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (member_id, bunch_id, target_bunch_id),
    CONSTRAINT ck_recent_search_not_self CHECK (bunch_id <> target_bunch_id)
);

CREATE INDEX ix_bunch_recent_searches_order
    ON bunch_recent_searches (member_id, bunch_id, searched_at DESC, target_bunch_id DESC);
