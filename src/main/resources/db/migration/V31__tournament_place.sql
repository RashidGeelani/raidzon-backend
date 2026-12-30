-- Where a tournament is held, for the district filter in Explore. Optional: existing tournaments stay blank
-- until their organizer sets it (never guessed from the venue text).
ALTER TABLE tournaments
    ADD COLUMN state text CHECK (state IS NULL OR char_length(state) BETWEEN 1 AND 60),
    ADD COLUMN district text CHECK (district IS NULL OR char_length(district) BETWEEN 1 AND 60),
    ADD CONSTRAINT tournaments_district_needs_state CHECK (district IS NULL OR state IS NOT NULL);
