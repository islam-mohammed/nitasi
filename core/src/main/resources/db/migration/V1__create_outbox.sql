-- Transactional outbox.
-- A module writes its event here in the same transaction as its data change.
-- A relay then publishes each row to the event backbone and sets published_at.
-- Because the write and the event commit together, no event is lost and none is invented.
create table outbox_event (
    id             uuid        primary key,
    aggregate_type text        not null,
    aggregate_id   text        not null,
    event_type     text        not null,
    payload        jsonb       not null,
    occurred_at    timestamptz not null default now(),
    published_at   timestamptz
);

-- The relay reads unpublished rows in order; this index keeps that read small.
create index outbox_event_unpublished_idx
    on outbox_event (occurred_at)
    where published_at is null;
