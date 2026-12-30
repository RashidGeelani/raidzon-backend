-- "Report a problem": a signed-in person writes to RaidzOn, optionally about one match (also used to appeal a
-- removed match). Admins close reports and may reply; the reply reaches the person as an in-app notification.
CREATE TABLE problem_reports (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES user_accounts(id),
    category text NOT NULL CHECK (category IN ('NOT_WORKING', 'WRONG_STATS', 'ACCOUNT', 'MATCH_REMOVED', 'OTHER')),
    message text NOT NULL CHECK (char_length(message) BETWEEN 1 AND 1000),
    match_id uuid REFERENCES matches(id),
    app_version text CHECK (app_version IS NULL OR char_length(app_version) <= 60),
    page text CHECK (page IS NULL OR char_length(page) <= 200),
    platform text CHECK (platform IS NULL OR char_length(platform) <= 100),
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    reply text CHECK (reply IS NULL OR char_length(reply) BETWEEN 1 AND 300),
    created_at timestamptz NOT NULL DEFAULT now(),
    closed_at timestamptz,
    closed_by uuid REFERENCES user_accounts(id),
    CHECK ((status = 'OPEN') = (closed_at IS NULL))
);
CREATE INDEX problem_reports_status ON problem_reports(status, created_at DESC);
CREATE INDEX problem_reports_account ON problem_reports(account_id, created_at DESC);

ALTER TABLE notifications DROP CONSTRAINT notifications_kind_check;
ALTER TABLE notifications ADD CONSTRAINT notifications_kind_check CHECK (kind IN (
    'JOIN_REQUEST_RECEIVED', 'JOIN_REQUEST_WITHDRAWN', 'JOIN_REQUEST_APPROVED', 'JOIN_REQUEST_REJECTED', 'MATCH_REMOVED',
    'TEAM_INVITE', 'TEAM_INVITE_DECLINED', 'PROBLEM_REPLY'));

-- Same lockdown as every other table: only the backend reads reports, never Supabase's public API roles.
ALTER TABLE problem_reports ENABLE ROW LEVEL SECURITY;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['anon', 'authenticated'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON problem_reports FROM %I', r);
        END IF;
    END LOOP;
END
$$;
