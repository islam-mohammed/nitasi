-- Database roles and databases for a developer machine and the pipeline (docs/tenancy.md, rules
-- R1 to R5). Production gets the same layout from the infrastructure (P1-29), with passwords
-- from the secrets store (P1-30). This script is never run there.
--
-- Run it as a superuser with psql 15 or later. It is safe to run again: it creates what is
-- missing and puts back any right that has drifted.
--
--   NITASI_DEV_ROLE_PASSWORD=nitasi-local-only psql -U nitasi -d nitasi -f database/dev-setup.sql
--
-- compose.yaml runs it once, when the local PostgreSQL is first created.
--
-- What it makes:
--   nitasi_owner               owns the databases and their tables; runs the migrations
--   nitasi_core                group role that every table grant goes to; cannot log in
--   nitasi_core_catalogue      the core's login to nitasi_catalogue
--   nitasi_core_shared_01      the core's login to nitasi_shared_01 (several clinics)
--   nitasi_core_dedicated_01   the core's login to nitasi_dedicated_01 (one hospital)

\set ON_ERROR_STOP on
\set QUIET on
set client_min_messages = warning;

\getenv password NITASI_DEV_ROLE_PASSWORD
\if :{?password}
\else
    \echo 'Set NITASI_DEV_ROLE_PASSWORD to the password for the development roles.'
    select 1 / 0 as nitasi_dev_role_password_is_not_set;
\endif

-- Roles. Only the logins have a password; all of them use the same one, because it protects
-- nothing but a throwaway database.
select format('create role %I', name)
  from unnest(array['nitasi_owner', 'nitasi_core', 'nitasi_core_catalogue',
                    'nitasi_core_shared_01', 'nitasi_core_dedicated_01']) as name
 where not exists (select 1 from pg_roles where rolname = name)
\gexec

-- R1: the owner is not a superuser and cannot bypass row-level security.
alter role nitasi_owner login nosuperuser nobypassrls nocreatedb nocreaterole noreplication password :'password';
-- R3: the group that every grant goes to cannot log in.
alter role nitasi_core nologin nosuperuser nobypassrls nocreatedb nocreaterole noreplication;
-- R2 and R4: one login for each database, a member of nitasi_core and of nothing else.
alter role nitasi_core_catalogue login nosuperuser nobypassrls nocreatedb nocreaterole noreplication password :'password';
alter role nitasi_core_shared_01 login nosuperuser nobypassrls nocreatedb nocreaterole noreplication password :'password';
alter role nitasi_core_dedicated_01 login nosuperuser nobypassrls nocreatedb nocreaterole noreplication password :'password';

grant nitasi_core to nitasi_core_catalogue, nitasi_core_shared_01, nitasi_core_dedicated_01;

-- R5: no tenant is preset on any of these roles, in any database.
select format('alter role %I%s reset all', r.rolname,
              case when s.setdatabase = 0 then '' else format(' in database %I', d.datname) end)
  from pg_db_role_setting s
  join pg_roles r on r.oid = s.setrole
  left join pg_database d on d.oid = s.setdatabase
 where r.rolname in ('nitasi_owner', 'nitasi_core', 'nitasi_core_catalogue',
                     'nitasi_core_shared_01', 'nitasi_core_dedicated_01')
\gexec

-- Databases, owned by the owner role. The owner also owns each one's public schema.
select format('create database %I owner nitasi_owner', name)
  from unnest(array['nitasi_catalogue', 'nitasi_shared_01', 'nitasi_dedicated_01']) as name
 where not exists (select 1 from pg_database where datname = name)
\gexec

-- R4: by default every role may connect to every database. Take that away everywhere, then give
-- each database to its own login only. The superuser keeps its access.
select format('revoke connect, temporary on database %I from public', datname)
  from pg_database
 where datallowconn
\gexec

grant connect on database nitasi_catalogue to nitasi_core_catalogue;
grant connect on database nitasi_shared_01 to nitasi_core_shared_01;
grant connect on database nitasi_dedicated_01 to nitasi_core_dedicated_01;

-- R5: nothing is preset on the databases.
alter database nitasi_catalogue reset all;
alter database nitasi_shared_01 reset all;
alter database nitasi_dedicated_01 reset all;

-- R2: no role may create a large object. A large object is not a table, so no policy guards it:
-- one made while serving one tenant could be read by the same login while serving another.
-- The right belongs to each database, so it is withdrawn in each one, and in template1, which
-- every database made later is copied from. Only a superuser can do this.
\c template1
revoke execute on function lo_creat(integer), lo_create(oid), lo_from_bytea(oid, bytea) from public;
\c nitasi_catalogue
revoke execute on function lo_creat(integer), lo_create(oid), lo_from_bytea(oid, bytea) from public;
\c nitasi_shared_01
revoke execute on function lo_creat(integer), lo_create(oid), lo_from_bytea(oid, bytea) from public;
\c nitasi_dedicated_01
revoke execute on function lo_creat(integer), lo_create(oid), lo_from_bytea(oid, bytea) from public;

\echo 'Development roles and databases are ready.'
