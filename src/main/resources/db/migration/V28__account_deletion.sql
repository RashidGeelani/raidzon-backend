-- "Delete my account" (required by the App Store and Google Play). Personal data is removed or anonymised;
-- match history stays exactly as recorded (match_events is append-only by design), so scores and standings hold.

-- A deleted account keeps its id (matches, teams and tournaments still point at it) but loses its phone number,
-- so the same number can sign up again later as a brand-new account. UNIQUE still applies to real numbers.
ALTER TABLE user_accounts ALTER COLUMN phone DROP NOT NULL;
ALTER TABLE user_accounts ADD COLUMN deleted_at timestamptz;

-- The person's player profile is anonymised ("Deleted player") and detached from their phone number,
-- so a later sign-up with that number starts fresh instead of reclaiming the old stats.
ALTER TABLE player_profiles ADD COLUMN deleted_at timestamptz;

-- A tournament whose organizer deleted their account (and has nobody to hand it to) is hidden from public lists.
ALTER TABLE tournaments ADD COLUMN hidden_at timestamptz;
