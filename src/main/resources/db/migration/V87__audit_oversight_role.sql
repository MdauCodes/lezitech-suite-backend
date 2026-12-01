-- V87: one audit feed for the control panel. The business activity log is fenced per business (row-level security),
-- so the feed reads it through a narrow, read-only role that the app switches to for that one query
-- (SET LOCAL ROLE inside a transaction, so it ends with the transaction). The app's own login stays an ordinary role:
-- no superuser, no BYPASSRLS, and the per-business policy on activity_log is untouched.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'suite_oversight') THEN
        CREATE ROLE suite_oversight NOLOGIN;
    END IF;
END $$;

-- suite_app may SET ROLE to it but must NOT inherit it: a policy written TO suite_oversight applies to every role that
-- inherits from it, which would show every business's rows on all of the app's ordinary queries.
DO $$
BEGIN
    IF current_setting('server_version_num')::int >= 160000 THEN
        EXECUTE 'GRANT suite_oversight TO suite_app WITH INHERIT FALSE, SET TRUE';
    ELSE
        -- Older servers can't grant without inheriting, so the app's login stops inheriting roles at all. No migration
        -- gives suite_app another role; a role granted to it by hand would stop applying (our servers run 16 and 18).
        GRANT suite_oversight TO suite_app;
        ALTER ROLE suite_app NOINHERIT;
    END IF;
END $$;

GRANT SELECT ON activity_log, tenants TO suite_oversight;

CREATE POLICY activity_log_oversight ON activity_log FOR SELECT TO suite_oversight USING (true);

-- The feed lists every business's activity newest first, so it needs an index on time alone (the existing ones start
-- with the business).
CREATE INDEX IF NOT EXISTS activity_log_created_idx ON activity_log (created_at DESC);
