-- Zitadel's own database for a developer machine and the pipeline (docs/sign-in.md, decision 9).
-- Production gets the same layout from the infrastructure (P1-29), on the catalogue's server, with
-- the password from the secrets store (P1-30). This script is never run there.
--
-- compose.yaml runs it once, when Zitadel's database container is first created, as that
-- container's superuser. Zitadel itself never logs in as the superuser.
--
-- What it makes:
--   zitadel   Zitadel's login. It owns its database, because Zitadel changes its own tables while
--             it runs. It is not a superuser and can create neither roles nor databases.
--
-- Only zitadel may connect to its database (rule R4 of docs/tenancy.md): by default every role
-- may connect to every database on a server.

\set ON_ERROR_STOP on

\getenv password NITASI_ZITADEL_DB_PASSWORD
\if :{?password}
\else
    \echo 'Set NITASI_ZITADEL_DB_PASSWORD to the password for Zitadel''s login.'
    select 1 / 0 as nitasi_zitadel_db_password_is_not_set;
\endif

create role zitadel login nosuperuser nocreatedb nocreaterole noinherit password :'password';
create database zitadel owner zitadel;
revoke all on database zitadel from public;
