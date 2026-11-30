-- The migration step reads its databases from the catalogue (docs/tenancy.md, "Changing the
-- databases"), and it logs in to each one as that database's owner role. So each database in the
-- catalogue also names the credential of its owner role. As with the core's own login, only the
-- name is kept here; the secret comes from the secrets store (P1-30), or from environment
-- variables on a developer machine and in the pipeline.

-- No database was registered before this migration, so the table is empty. If it is not, stop
-- with a clear message: an owner credential cannot be invented for a row that has none.
do $$
begin
    if exists (select from tenant_database) then
        raise exception 'tenant_database holds rows that name no owner credential; this migration cannot assign one';
    end if;
end
$$;

alter table tenant_database
    add column owner_credential_name text not null
        check (owner_credential_name ~ '^[a-z0-9][a-z0-9._/-]{0,127}$'),
    -- The core's own login and the owner role must never be the same credential (rule R1).
    add constraint owner_is_not_the_core_login check (owner_credential_name <> credential_name);

-- The running core never holds an owner role's credential (rule R1), so it need not know its
-- name either. It reads every column of this table except that one.
revoke select on tenant_database from nitasi_core;
grant select (id, kind, host, port, database_name, credential_name) on tenant_database to nitasi_core;
