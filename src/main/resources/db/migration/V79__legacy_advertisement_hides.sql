-- V71 writers omit both columns. Keep explicit snapshots and let NOT NULL reject partial pairs.
CREATE FUNCTION fill_advertisement_hide_place() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    SELECT place_provider, place_external_id INTO NEW.place_provider, NEW.place_external_id
    FROM feed_advertisements WHERE id = NEW.advertisement_id FOR SHARE;
    IF NOT FOUND THEN
        RAISE foreign_key_violation USING MESSAGE = 'Missing advertisement for hide';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER legacy_advertisement_hide_place
    BEFORE INSERT ON feed_advertisement_hides
    FOR EACH ROW WHEN (NEW.place_provider IS NULL AND NEW.place_external_id IS NULL)
    EXECUTE FUNCTION fill_advertisement_hide_place();
