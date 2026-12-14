-- What the outbox relay needs from the database, and what guards the events it publishes
-- (P1-07, docs/events.md, "Marking and clearing" and "When Kafka refuses an event"). Agreed by the
-- owner on 14 December 2026.

-- The relay reads each tenant's oldest unpublished events in the order of their IDs, with the
-- tenant bound. It reads by ID, not by occurred_at: that is when the transaction started, and a
-- transaction that started first can commit second. So the index that V1 made on occurred_at,
-- which nothing reads, gives way to one on the tenant and the ID of the unpublished events.
drop index outbox_event_unpublished_idx;
create index outbox_event_unpublished on outbox_event (tenant_id, id) where published_at is null;

-- What Kafka would refuse is refused when the event is written, so it never waits in the outbox
-- holding back the events after it: a kind of record that no topic can be named after, and a
-- payload larger than half of what Kafka accepts by default.
alter table outbox_event
    add constraint outbox_event_kind_is_a_name check (aggregate_type ~ '^[A-Z][A-Za-z0-9]{0,99}$'),
    add constraint outbox_event_payload_at_most_512_kib check (octet_length(payload::text) <= 524288);

-- The relay marks an event as published once Kafka has confirmed it, and deletes it some days
-- after. The core may change no other column of an event: its tenant, type, record and payload
-- stay as the module wrote them. Row-level security keeps both to the bound tenant's events.
-- Locking the events while they are sent (`for update`) needs the right to change one column.
grant update (published_at), delete on outbox_event to nitasi_core;

-- No code of the core can lose an event by deleting it before it is published, or hide that an
-- event was sent by marking it again. The function runs as the one who changes the row, under
-- the policy, like any statement (never `security definer`), and names no tenant.
create function outbox_event_keeps_what_was_sent() returns trigger
    language plpgsql
as $$
begin
    if tg_op = 'DELETE' then
        if old.published_at is null then
            raise exception 'An event that is not published cannot be deleted (docs/events.md, "Marking and clearing")'
                using errcode = 'restrict_violation';
        end if;
        return old;
    end if;
    if old.published_at is not null and new.published_at is distinct from old.published_at then
        raise exception 'An event marked as published keeps its mark (docs/events.md, "Marking and clearing")'
            using errcode = 'restrict_violation';
    end if;
    return new;
end
$$;

-- Nobody calls it but the trigger, which needs no right to.
revoke all on function outbox_event_keeps_what_was_sent() from public;

create trigger outbox_event_keeps_what_was_sent
    before update of published_at or delete on outbox_event
    for each row execute function outbox_event_keeps_what_was_sent();
