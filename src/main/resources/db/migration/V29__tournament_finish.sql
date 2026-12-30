-- "Finish tournament": the organizer closes a tournament for good. Registration closes and nothing can be
-- changed afterwards (teams, rosters, format, fixtures, details). Results and the champion stay as they are.
ALTER TABLE tournaments ADD COLUMN finished_at timestamptz;
