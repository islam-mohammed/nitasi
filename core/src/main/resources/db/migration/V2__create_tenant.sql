-- The tenants whose data this database holds (docs/tenancy.md, rules T2 and T9).
-- A dedicated database holds one row; a shared one holds a row for each clinic.
--
-- Every other table refers to this one, so a database refuses rows for a tenant it does not
-- hold, and a routing mistake cannot write into the wrong database. The ID is given by the
-- catalogue, never generated here, so that it is the same in both places.
create table tenant (
    id            uuid primary key,
    legal_name_ar text not null,
    legal_name_en text not null
);

-- The table pattern. This table is the one exception to the tenant_id column: its policy
-- compares its own id. A tenant sees its own row and no other.
alter table tenant enable row level security;
alter table tenant force row level security;
create policy tenant_isolation on tenant
    using      (id = current_setting('nitasi.tenant_id')::uuid)
    with check (id = current_setting('nitasi.tenant_id')::uuid);

-- The core can only read it. The command that creates a tenant writes it, as the owner role.
grant select on tenant to nitasi_core;
