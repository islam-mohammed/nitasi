-- Each tenant's Zitadel instance and the core's application in it (docs/sign-in.md, "Setting up a
-- tenant", P1-02 step 3). The command that creates tenants fills these in once it has made the
-- instance, while the tenant is still being set up; the core reads them with the rest of the table.
--
-- The application's key is never here: Zitadel makes it once, and the command puts it in the
-- secrets store under sign_in_key_name, as the databases' owner credentials are kept by name today.
--
-- Tenants made before this migration, on developer machines, have none; the command that makes the
-- development tenants makes their instances. A tenant without one cannot be signed in to.

alter table tenant
    add column sign_in_instance_id text
        check (sign_in_instance_id ~ '^[0-9]{1,40}$'),
    add column sign_in_client_id text
        check (sign_in_client_id ~ '^[A-Za-z0-9@._-]{1,200}$'),
    add column sign_in_key_name text
        check (sign_in_key_name ~ '^[a-z0-9]([a-z0-9-]{0,198}[a-z0-9])?$'),
    -- All three or none: a client without its key, or a key without its instance, is no sign-in.
    add constraint tenant_sign_in_complete
        check ((sign_in_instance_id is null) = (sign_in_client_id is null)
               and (sign_in_client_id is null) = (sign_in_key_name is null)),
    -- One instance for each tenant (decision 1), and one key.
    add constraint tenant_sign_in_instance_key unique (sign_in_instance_id),
    add constraint tenant_sign_in_key_name_key unique (sign_in_key_name);

-- The core reads the whole table already (V1): these columns with the rest.
