-- outbox_event comes under the table pattern (docs/tenancy.md, rules T1 to T6): every event
-- belongs to a tenant, and PostgreSQL refuses to return or change another tenant's events.

-- Nothing writes events yet, so the table is empty. If it is not, stop with a clear message:
-- a row that has no tenant cannot be given one here.
do $$
begin
    if exists (select from outbox_event) then
        raise exception 'outbox_event holds rows that belong to no tenant; this migration cannot assign one';
    end if;
end
$$;

alter table outbox_event
    add column tenant_id uuid not null references tenant (id),
    alter column id set default uuidv7(),
    drop constraint outbox_event_pkey,
    add primary key (tenant_id, id);

alter table outbox_event enable row level security;
alter table outbox_event force row level security;
create policy tenant_isolation on outbox_event
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);

-- A module adds its event and may read its own tenant's events. Marking events as published
-- belongs to the relay, which gets its rights when it is built (P1-07).
grant select, insert on outbox_event to nitasi_core;
