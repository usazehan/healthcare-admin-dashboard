-- Bootstrap only. The PostgreSQL entrypoint runs this on an empty V1 volume.
\set ON_ERROR_STOP on
\set VERBOSITY sqlstate
\getenv database POSTGRES_DB
\getenv app_user DB_USERNAME
\getenv app_password DB_PASSWORD
\getenv migrator MIGRATION_USERNAME
\getenv migration_password MIGRATION_PASSWORD
\getenv target_id DB_TARGET_ID
\getenv admin_password POSTGRES_PASSWORD

BEGIN;
SET LOCAL log_min_error_statement = 'panic';
-- Fail the whole bootstrap before creating logins with empty or reused secrets.
SELECT NOT (length(trim(:'app_password')) > 0 AND length(trim(:'migration_password')) > 0
            AND :'app_password' <> :'migration_password'
            AND :'admin_password' NOT IN (:'app_password', :'migration_password')) AS invalid_credentials \gset
\if :invalid_credentials
    DO $$ BEGIN RAISE EXCEPTION 'Invalid bootstrap credentials'; END $$;
\endif
CREATE ROLE :"app_user" LOGIN PASSWORD :'app_password';
CREATE ROLE :"migrator" LOGIN PASSWORD :'migration_password';
REVOKE ALL ON DATABASE :"database" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"database" TO :"app_user", :"migrator";
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO :"app_user", :"migrator";
GRANT CREATE ON SCHEMA public TO :"migrator";
ALTER ROLE :"app_user" IN DATABASE :"database" SET search_path = public;
ALTER ROLE :"migrator" IN DATABASE :"database" SET search_path = public;

-- Keep extension objects and the project identity outside Flyway's public schema.
CREATE SCHEMA bootstrap;
CREATE EXTENSION btree_gist WITH SCHEMA bootstrap;
CREATE TABLE bootstrap.target (
    target_id text PRIMARY KEY CHECK (target_id ~ '^[0-9a-f]{32}$'),
    runtime_user name NOT NULL,
    migration_user name NOT NULL
);
INSERT INTO bootstrap.target VALUES (:'target_id', :'app_user', :'migrator');
GRANT USAGE ON SCHEMA bootstrap TO :"migrator";
GRANT SELECT ON bootstrap.target TO :"migrator";
COMMIT;
