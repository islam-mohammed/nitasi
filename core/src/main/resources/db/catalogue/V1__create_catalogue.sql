-- The catalogue (docs/tenancy.md, "Where data lives"). One in each cell. It lists the tenants,
-- the databases their data lives in and the web addresses that lead to them. It holds no
-- patient data and no password.
--
-- It is not a tenant database. It describes every tenant of the cell, so it has no tenant column
-- and no row-level security. The core's login here can only read it; the command that creates
-- a tenant (step 8 of P1-01) writes to it as the owner role.
--
-- A foreign key here only refuses, as in the tenant databases: nothing is deleted or changed by
-- itself.

-- A database that holds tenant data. Its address is kept in parts, never as one connection
-- string, so that a password cannot ride along in it.
create table tenant_database (
    id              uuid not null default uuidv7() primary key,
    -- A dedicated database holds one tenant; a shared one holds many.
    kind            text not null check (kind in ('dedicated', 'shared')),
    host            text not null check (host ~ '^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$'),
    port            integer not null default 5432 check (port between 1 and 65535),
    database_name   text not null check (database_name ~ '^[a-z][a-z0-9_]{0,62}$'),
    -- The name under which the secrets store keeps this database's login, never the login
    -- itself. Letters, digits and . _ / - only: no room for a password's other characters or a
    -- connection string.
    credential_name text not null check (credential_name ~ '^[a-z0-9][a-z0-9._/-]{0,127}$'),
    unique (host, port, database_name),
    -- What the tenant table refers to, so that it knows each database's kind.
    unique (id, kind)
);

-- A customer of the cell.
create table tenant (
    -- The same ID as in the tenant's own database, where it is not generated (V2 there). A
    -- version 7 UUID; PostgreSQL gives no version for an ID of another variant, so none is refused.
    id              uuid not null default uuidv7() primary key
                    check (coalesce(uuid_extract_version(id), 0) = 7),
    -- The part of the customer's Nitasi web address before the domain, such as demo-clinic.
    short_name      text not null unique check (short_name ~ '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$'),
    -- Only an active tenant is served.
    status          text not null default 'setting_up'
                    check (status in ('setting_up', 'active', 'suspended', 'closed')),
    database_id     uuid not null,
    database_kind   text not null,
    -- What the sign-in page shows, read before anyone signs in. No tenant database is read then.
    display_name_ar text not null check (btrim(display_name_ar) <> ''),
    display_name_en text not null check (btrim(display_name_en) <> ''),
    -- The languages the sign-in page offers; the first one is its default.
    languages       text[] not null default '{ar,en}'
                    check (languages::text in ('{ar}', '{en}', '{ar,en}', '{en,ar}')),
    -- PNG or WebP only: an SVG image can carry a script. At most 256 KiB.
    logo            bytea check (octet_length(logo) <= 262144),
    logo_type       text check (logo_type in ('image/png', 'image/webp')),
    check ((logo is null) = (logo_type is null)),
    foreign key (database_id, database_kind) references tenant_database (id, kind)
);

-- A dedicated database accepts one tenant only.
create unique index tenant_one_in_each_dedicated_database
    on tenant (database_id)
    where database_kind = 'dedicated';

-- A web address that leads to a tenant: its Nitasi address, and the customer's own domain if it
-- chose one. Stored in lower case, as a full name with no scheme, port or path.
create table tenant_address (
    host      text not null primary key
              check (length(host) <= 253
                     and host ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'),
    tenant_id uuid not null references tenant (id)
);

create index tenant_address_tenant_idx on tenant_address (tenant_id);

-- The core reads the catalogue and never changes it.
grant select on tenant_database, tenant, tenant_address to nitasi_core;
