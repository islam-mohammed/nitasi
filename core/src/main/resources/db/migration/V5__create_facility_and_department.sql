-- Facilities and departments: where a tenant gives care (docs/tenancy.md, "Where data lives").
--
-- A facility is one site, such as a hospital or a branch clinic. A department is a unit inside
-- one facility, such as a ward or the pharmacy, and may sit under another department of the same
-- facility. The organisation module writes both, with an event for each change, in one
-- transaction. Records refer to them, so they are switched off, never deleted: the core gets no
-- right to delete.
--
-- The checks below repeat what the module checks itself, so a row that breaks them cannot be
-- written by any other way either.

create table facility (
    tenant_id uuid    not null references tenant (id),
    id        uuid    not null default uuidv7(),
    code      text    not null,
    name_ar   text    not null,
    name_en   text    not null,
    -- An IANA region, such as Asia/Riyadh. The module checks that Java knows it.
    time_zone text    not null,
    active    boolean not null default true,
    primary key (tenant_id, id),
    unique (tenant_id, code),
    -- Short and Latin, so that it reads the same on an Arabic and an English screen.
    constraint facility_code check (code ~ '^[A-Z0-9]([A-Z0-9-]{0,18}[A-Z0-9])?$'),
    constraint facility_name_ar check (char_length(name_ar) <= 200 and name_ar ~ '^[^[:space:][:cntrl:]]([^[:cntrl:]]*[^[:space:][:cntrl:]])?$'),
    constraint facility_name_en check (char_length(name_en) <= 200 and name_en ~ '^[^[:space:][:cntrl:]]([^[:cntrl:]]*[^[:space:][:cntrl:]])?$'),
    constraint facility_time_zone check (time_zone ~ '^[A-Za-z]+(/[A-Za-z0-9_+-]+)+$')
);

alter table facility enable row level security;
alter table facility force row level security;
create policy tenant_isolation on facility
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);

-- Update also lets the module lock a facility's row while it changes that facility's departments.
grant select, insert, update on facility to nitasi_core;

create table department (
    tenant_id   uuid    not null references tenant (id),
    id          uuid    not null default uuidv7(),
    facility_id uuid    not null,
    parent_id   uuid,
    code        text    not null,
    name_ar     text    not null,
    name_en     text    not null,
    -- The list the clinical advisor gave on 1 December 2026 (docs/tenancy.md).
    kind        text    not null,
    active      boolean not null default true,
    primary key (tenant_id, id),
    unique (tenant_id, facility_id, code),
    -- What the parent's key refers to: a department's parent is in the same facility.
    unique (tenant_id, facility_id, id),
    foreign key (tenant_id, facility_id) references facility (tenant_id, id),
    foreign key (tenant_id, facility_id, parent_id) references department (tenant_id, facility_id, id),
    constraint department_not_its_own_parent check (parent_id <> id),
    constraint department_code check (code ~ '^[A-Z0-9]([A-Z0-9-]{0,18}[A-Z0-9])?$'),
    constraint department_name_ar check (char_length(name_ar) <= 200 and name_ar ~ '^[^[:space:][:cntrl:]]([^[:cntrl:]]*[^[:space:][:cntrl:]])?$'),
    constraint department_name_en check (char_length(name_en) <= 200 and name_en ~ '^[^[:space:][:cntrl:]]([^[:cntrl:]]*[^[:space:][:cntrl:]])?$'),
    constraint department_kind check (kind in (
        'outpatient_clinic', 'emergency', 'day_care', 'ward', 'critical_care', 'procedural_unit',
        'laboratory', 'imaging', 'pharmacy', 'rehabilitation', 'administration'
    ))
);

-- The departments under a parent, which the module reads before it switches the parent off.
create index department_parent_idx on department (tenant_id, facility_id, parent_id);

alter table department enable row level security;
alter table department force row level security;
create policy tenant_isolation on department
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);

grant select, insert, update on department to nitasi_core;
