-- Phone push notifications (the RaidzOn app). Each signed-in phone registers its Expo push token.
-- A token belongs to one device at a time: if another account signs in on that phone, the token moves.
CREATE TABLE push_tokens (
    token text PRIMARY KEY CHECK (token ~ '^Expo(nent)?PushToken\[[A-Za-z0-9_-]{1,190}\]$'),
    account_id uuid NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
    device_id uuid NOT NULL REFERENCES auth_devices(id) ON DELETE CASCADE,
    platform text NOT NULL CHECK (platform IN ('ios', 'android')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX push_tokens_account ON push_tokens(account_id);

-- "Match started" and "Full time" go out once per match, even if a tap is undone and redone.
CREATE TABLE match_push_sent (
    match_id uuid NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('STARTED', 'FULL_TIME')),
    sent_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (match_id, kind)
);
