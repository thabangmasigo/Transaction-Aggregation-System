-- Gives each service its own database user, owning only its own schema (named like the user), and sets the users'
-- passwords. Run as the master user (on AWS by the db-setup task, locally by the db-setup service), on every deploy
-- or start: it changes only what isn't as described here, so it's safe to run again, and setting the passwords each
-- time is how a rotated password reaches the database.
--
-- The passwords come from the environment: AGGREGATION_DB_PASSWORD, FILE_INGESTION_DB_PASSWORD, GATEWAY_DB_PASSWORD,
-- and KEYCLOAK_DB_PASSWORD where Keycloak uses this database (AWS only).
\set ON_ERROR_STOP on
\set QUIET on

\getenv aggregation_password AGGREGATION_DB_PASSWORD
\getenv file_ingestion_password FILE_INGESTION_DB_PASSWORD
\getenv gateway_password GATEWAY_DB_PASSWORD
\getenv keycloak_password KEYCLOAK_DB_PASSWORD

\if :{?aggregation_password}
\else
  DO $$ BEGIN RAISE EXCEPTION 'AGGREGATION_DB_PASSWORD is not set'; END $$;
\endif
\if :{?file_ingestion_password}
\else
  DO $$ BEGIN RAISE EXCEPTION 'FILE_INGESTION_DB_PASSWORD is not set'; END $$;
\endif
\if :{?gateway_password}
\else
  DO $$ BEGIN RAISE EXCEPTION 'GATEWAY_DB_PASSWORD is not set'; END $$;
\endif

-- The aggregation API. Its table and Flyway history used to be in public: moved, not copied, so no data is touched.
\set role aggregation
\set password :aggregation_password
\ir role.sql
SELECT 'ALTER TABLE public.transactions SET SCHEMA aggregation'
WHERE to_regclass('public.transactions') IS NOT NULL AND to_regclass('aggregation.transactions') IS NULL \gexec
SELECT 'ALTER TABLE public.flyway_schema_history SET SCHEMA aggregation'
WHERE to_regclass('public.flyway_schema_history') IS NOT NULL
  AND to_regclass('aggregation.flyway_schema_history') IS NULL \gexec
\ir owners.sql

-- The ingestion worker (file ingestion's tracking).
\set role file_ingestion
\set password :file_ingestion_password
\ir role.sql

-- The gateway (sessions).
\set role gateway
\set password :gateway_password
\ir role.sql

-- Keycloak, where it uses this database.
\if :{?keycloak_password}
  \set role keycloak
  \set password :keycloak_password
  \ir role.sql
\endif

\echo 'Database users and schemas are set up.'
