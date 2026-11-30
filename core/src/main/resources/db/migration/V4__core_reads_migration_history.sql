-- When the core first connects to a database, it checks which migrations that database has, and
-- does not serve a database that is behind (docs/tenancy.md, "Changing the databases"). So it may
-- read Flyway's record of them. The record holds script names and versions, no customer data; it
-- is on the list of tables that are the same for every tenant (TenantDatabaseExceptions).
grant select on flyway_schema_history to nitasi_core;
