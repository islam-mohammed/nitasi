-- Where the staff of each web address sign in (docs/sign-in.md, P1-02 step 2). Each tenant has its
-- own Zitadel instance, and each of its web addresses has the address of that instance's sign-in
-- pages that belongs to it: demo-clinic.login.nitasi.sa for demo-clinic.nitasi.sa, and
-- login.his-hospital.example for a customer's own domain his-hospital.example.
--
-- The core accepts a sign-in for an address only from the sign-in address that this table pairs
-- with it, never from one that a token names. So one sign-in address belongs to one web address
-- (the unique key below), and is never a web address itself (the command that creates tenants
-- refuses that, because a check cannot compare rows).
--
-- Addresses made before this migration, on developer machines, have none; the command that makes
-- the development tenants fills them in. An address without one cannot be signed in to.

alter table tenant_address
    add column sign_in_host text
        check (length(sign_in_host) <= 253
               and sign_in_host ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'
               and sign_in_host <> host),
    add constraint tenant_address_sign_in_host_key unique (sign_in_host);

-- The core reads the whole table already (V1): this column with the rest.
