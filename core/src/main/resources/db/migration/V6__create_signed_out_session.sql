-- Sessions signed out while their instance of Zitadel could not be told (docs/sign-in.md, "Signing
-- out while the instance cannot be reached"; known limit 14, closed on 12 December 2026).
--
-- Until the instance is told, it still takes the session's refresh token. So the core keeps each
-- such session here, and every copy of the core looks here at the session's re-check, before it
-- asks the instance; a copy that has just started finds it too. A row lasts until the session would
-- be over anyway, and goes when its tenant next records one: the core gets the right to delete for
-- that. Nothing here is a token: only a hash of the instance's issuer and the refresh token.

create table signed_out_session (
    tenant_id  uuid        not null references tenant (id),
    id         uuid        not null default uuidv7(),
    -- SHA-256 in hex, as the core computes it for its re-checks.
    token_hash text        not null,
    -- When the session would be over anyway: 30 minutes after its last re-check, or 12 hours after
    -- the sign-in, whichever comes first, and a minute more for clocks that differ.
    over_at    timestamptz not null,
    primary key (tenant_id, id),
    unique (tenant_id, token_hash),
    constraint signed_out_session_token_hash check (token_hash ~ '^[0-9a-f]{64}$')
);

alter table signed_out_session enable row level security;
alter table signed_out_session force row level security;
create policy tenant_isolation on signed_out_session
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);

grant select, insert, delete on signed_out_session to nitasi_core;
