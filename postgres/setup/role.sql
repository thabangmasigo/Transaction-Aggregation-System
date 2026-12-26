-- One service's user and schema; included by setup.sql with :role and :password set.

SELECT format('DO $x$ BEGIN RAISE EXCEPTION %L; END $x$', 'The password for ' || :'role' || ' is shorter than 16 characters')
WHERE length(:'password') < 16 \gexec

-- The user, created if missing, with the password from the environment (set every time, for rotation).
SELECT format('CREATE ROLE %I LOGIN', :'role') WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = :'role') \gexec
ALTER ROLE :"role" WITH LOGIN PASSWORD :'password';

-- The master user may act as it, to hand it its schema and tables (on RDS the master user isn't a superuser).
SELECT format('GRANT %I TO CURRENT_USER WITH INHERIT TRUE, SET TRUE', :'role')
WHERE NOT pg_has_role(current_user, :'role', 'SET') \gexec

-- Its schema, owned by it. Nobody else gets access to it.
SELECT format('CREATE SCHEMA %I AUTHORIZATION %I', :'role', :'role')
WHERE NOT EXISTS (SELECT FROM pg_namespace WHERE nspname = :'role') \gexec
ALTER SCHEMA :"role" OWNER TO :"role";

\ir owners.sql
