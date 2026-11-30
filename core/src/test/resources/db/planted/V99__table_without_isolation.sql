-- A planted fault, for MigrationFromRegisterIT. Never part of the real migrations: only a test
-- adds this location. It makes a table that holds no tenant column and no row-level security,
-- and gives the core a right on it, which is what a careless migration could do.
create table planted_leak (
    id   uuid primary key,
    note text
);
grant select on planted_leak to nitasi_core;
