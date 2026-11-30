package sa.nitasi.migrate

import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import sa.nitasi.core.DatabaseRoleCheck

/**
 * What a tenant database may hold besides tables that follow the pattern in docs/tenancy.md.
 *
 * Every entry is a hole in the rule "each table keeps tenants apart", made on purpose. Add one
 * only with a reason that a reviewer can check, and never to make a table pass.
 */
object TenantDatabaseExceptions {

    /**
     * Rule T10: tables that are the same for every tenant. They have no tenant column, and the
     * core's role can at most read them. Name (with its schema) to reason.
     */
    val sharedTables: Map<String, String> = mapOf(
        "public.flyway_schema_history" to
            "Flyway's own record of which migrations ran. It holds no customer data.",
    )

    /** Rule T7: policies besides tenant_isolation. None yet. */
    val extraPolicies: List<ExtraPolicy> = emptyList()

    /**
     * Logins besides the core's that may connect to a tenant database, each for one job that
     * never serves a request, such as taking backups (docs/tenancy.md, known limit 5). Role to
     * reason. They are held to the same rules as the core's login, except that they must not be
     * in the core's group. None yet.
     */
    val otherLogins: Map<String, String> = emptyMap()

    /**
     * Extensions that a tenant database may hold. An extension can bring functions that read
     * what the policy hides, such as the server's write-ahead log, so each one is a decision.
     * Name to reason.
     */
    val extensions: Map<String, String> = mapOf(
        "plpgsql" to "PostgreSQL's own procedure language. It comes with every database.",
    )
}

/**
 * A policy besides tenant_isolation (rule T7). It is for exactly one role, never for everyone
 * and never for the core: policies add up, so one written for the core's group or for everyone
 * opens the table to every request. The role may also hold rights on that table.
 */
data class ExtraPolicy(val table: String, val policy: String, val role: String, val reason: String) {
    init {
        require(role.isNotBlank() && role.lowercase() !in listOf("public", DatabaseRoleCheck.CORE_GROUP)) {
            "The policy $policy on $table must name one role that is neither everyone nor the core's group"
        }
        require(reason.isNotBlank()) { "The policy $policy on $table needs a reason" }
    }
}

/**
 * The structure test's rules (docs/tenancy.md, "Tests that prove it"). After the migrations have
 * run, they read the database's own lists of tables, partitions, keys, constraints, indexes,
 * policies, views, functions, sequences and grants, and name everything that breaks rules T1 to
 * T10, R1 to R5 or the "Not allowed" list. A new table cannot merge without isolation.
 *
 * Any role may run them; the database's lists are open to read. `TenantDatabaseStructureIT`
 * runs them against the migrated databases, and plants faults to prove that each rule can fail.
 */
object TenantDatabaseStructure {

    /** Every broken rule in the current database; empty if none. */
    fun findProblems(
        jdbc: JdbcOperations,
        sharedTables: Set<String> = TenantDatabaseExceptions.sharedTables.keys,
        extraPolicies: List<ExtraPolicy> = TenantDatabaseExceptions.extraPolicies,
        otherLogins: Set<String> = TenantDatabaseExceptions.otherLogins.keys,
        extensions: Set<String> = TenantDatabaseExceptions.extensions.keys,
    ): List<String> {
        (sharedTables + extensions + extraPolicies.flatMap { listOf(it.table, it.policy, it.role) }).forEach {
            require(',' !in it && ';' !in it) { "A name in the exceptions holds a separator: $it" }
        }
        val parameters = mapOf(
            "shared" to sharedTables.joinToString(","),
            "policies" to extraPolicies.joinToString(";") { "${it.policy} on ${it.table} to ${it.role}" },
            "grantees" to extraPolicies.joinToString(";") { "${it.role} on ${it.table}" },
            "presets" to DatabaseRoleCheck.PRESETS_REFUSED.joinToString(","),
            "extensions" to extensions.joinToString(","),
        )
        // One connection for every rule, with the settings that decide how names are printed
        // fixed for the length of the check. A preset on the role or the database, such as
        // quote_all_identifiers, would otherwise change the names that the rules compare.
        return jdbc.execute(ConnectionCallback { connection ->
            val one = JdbcTemplate(SingleConnectionDataSource(connection, true))
            one.execute("set quote_all_identifiers = off")
            try {
                val named = NamedParameterJdbcTemplate(one)
                val objects = rules.mapNotNull { rule ->
                    val found = named.queryForList(rule.query, parameters, String::class.java)
                    if (found.isEmpty()) null else "${rule.id}: ${rule.problem}: ${found.joinToString(", ")}"
                }
                // Rules R2, R4 and R5 are about roles. Every login that may connect is held to
                // them, whether the core uses it or not. One that is not listed is taken for a
                // core login.
                val logins = one.queryForList(LOGINS_THAT_MAY_CONNECT, String::class.java)
                val roles = logins.flatMap { login ->
                    val kind = if (login in otherLogins) DatabaseRoleCheck.Login.OTHER_JOB else DatabaseRoleCheck.Login.CORE
                    DatabaseRoleCheck.findProblems(one, login, kind).map { "login $login: $it" }
                }
                objects + roles
            } finally {
                one.execute("reset quote_all_identifiers")
            }
        })!!
    }

    private class Rule(val id: String, val problem: String, select: String) {
        val query = PRELUDE + select
    }

    /** The table that every other table refers to (rules T2 and T9). */
    private const val TENANT = "public.tenant"

    private const val CORE_GROUP = DatabaseRoleCheck.CORE_GROUP

    private const val NOT_ALLOWED = "Not allowed"

    /** A schema that is ours, not the server's. Expects the schema as `n`. */
    private const val OUR_SCHEMA =
        "n.nspname not in ('pg_catalog', 'information_schema') and n.nspname !~ '^pg_(toast|temp)'"

    /** The pattern's policy, as PostgreSQL stores it. `%s` is the tenant column. */
    private const val POLICY = "format('(%s = (current_setting(''nitasi.tenant_id''::text))::uuid)', t.key_column)"

    private const val LOGINS_THAT_MAY_CONNECT = """
        select r.rolname
          from pg_roles r
         where r.rolcanlogin
           and not r.rolsuper
           and r.oid <> (select datdba from pg_database where datname = current_database())
           and has_database_privilege(r.oid, current_database(), 'CONNECT')
         order by 1
    """

    /**
     * Names used by every rule:
     * - `relation`: everything in our schemas (tables, partitions, indexes, views, sequences);
     * - `tenant_table`: each table and partition that must follow the pattern, with the name of
     *   its tenant column (`tenant_id`, or `id` on the tenant table itself);
     * - `keyed`: the same, with that column's number;
     * - `owner`: the database's owner;
     * - `granted`: every right held by a role other than the owner, on a relation or a column.
     */
    private const val PRELUDE = """
        with relation as (
            select c.oid, format('%I.%I', n.nspname, c.relname) as name, c.relkind, c.relispartition,
                   c.relowner, c.relacl, c.relrowsecurity, c.relforcerowsecurity, c.reloptions
              from pg_class c
              join pg_namespace n on n.oid = c.relnamespace
             where $OUR_SCHEMA
        ),
        tenant_table as (
            select r.*, case when r.name = '$TENANT' then 'id' else 'tenant_id' end as key_column
              from relation r
             where r.relkind in ('r', 'p')
               and r.name <> all (string_to_array(:shared, ','))
        ),
        keyed as (
            select t.*,
                   (select a.attnum
                      from pg_attribute a
                     where a.attrelid = t.oid and a.attname = t.key_column and not a.attisdropped) as key_attnum
              from tenant_table t
        ),
        owner as (
            select datdba as id from pg_database where datname = current_database()
        ),
        granted as (
            select r.name, r.name as shown, r.relkind, r.relispartition, a.privilege_type, a.is_grantable,
                   case when a.grantee = 0 then 'PUBLIC' else a.grantee::regrole::text end as grantee
              from relation r, aclexplode(r.relacl) a
             where a.grantee <> r.relowner
            union all
            select r.name, format('%s (%I)', r.name, c.attname), r.relkind, r.relispartition, a.privilege_type, a.is_grantable,
                   case when a.grantee = 0 then 'PUBLIC' else a.grantee::regrole::text end
              from relation r
              join pg_attribute c on c.attrelid = r.oid and c.attnum > 0 and not c.attisdropped,
                   aclexplode(c.attacl) a
             where a.grantee <> r.relowner
        )
    """

    private val rules = listOf(
        // ---- Tables: T1 to T10 ----
        Rule(
            "T9", "there is no tenant table",
            "select '$TENANT' where to_regclass('$TENANT') is null",
        ),
        Rule(
            "T1", "no tenant column (tenant_id; id on the tenant table) that is a uuid and never empty",
            """
            select t.name
              from keyed t
             where not exists (
                   select 1
                     from pg_attribute a
                     join pg_constraint k on k.conrelid = a.attrelid and k.contype = 'n'
                                         and k.conkey = array[a.attnum] and k.convalidated
                    where a.attrelid = t.oid and a.attnum = t.key_attnum
                      and a.atttypid = 'uuid'::regtype and a.attnotnull)
             order by 1
            """,
        ),
        Rule(
            "T2", "tenant_id does not refer to the tenant table by an enforced, validated foreign key",
            """
            select t.name
              from keyed t
             where t.key_column = 'tenant_id'
               and not exists (
                   select 1
                     from pg_constraint k
                    where k.conrelid = t.oid and k.contype = 'f' and k.conenforced and k.convalidated
                      and k.confrelid = to_regclass('$TENANT')
                      and k.conkey = array[t.key_attnum]
                      and k.confkey = array[(select a.attnum from pg_attribute a
                                              where a.attrelid = k.confrelid and a.attname = 'id')])
             order by 1
            """,
        ),
        Rule(
            "T3", "no primary key that starts with the tenant column",
            """
            select t.name
              from keyed t
             where not exists (
                   select 1
                     from pg_constraint k
                    where k.conrelid = t.oid and k.contype = 'p' and k.conkey[1] = t.key_attnum)
             order by 1
            """,
        ),
        Rule(
            "T3", "an id column that is not a uuid",
            """
            select t.name
              from tenant_table t
              join pg_attribute a on a.attrelid = t.oid and a.attname = 'id' and not a.attisdropped
             where a.atttypid <> 'uuid'::regtype
             order by 1
            """,
        ),
        Rule(
            "T3", "an id column whose default is not uuidv7()",
            """
            select t.name
              from tenant_table t
              join pg_attribute a on a.attrelid = t.oid and a.attname = 'id' and not a.attisdropped
              join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
             where pg_get_expr(d.adbin, d.adrelid) !~ '^uuidv7\('
             order by 1
            """,
        ),
        Rule(
            "T4", "a unique index or exclusion constraint that leaves out the tenant column, or does not compare it with =",
            """
            select format('%s on %s', i.indexrelid::regclass, t.name)
              from keyed t
              join pg_index i on i.indrelid = t.oid
             where (i.indisunique or i.indisexclusion)
               and not exists (
                   select 1
                     from unnest(i.indkey) with ordinality as col(attnum, position)
                    where col.position <= i.indnkeyatts
                      and col.attnum = t.key_attnum
                      and not exists (
                          select 1
                            from pg_constraint k
                           where k.conindid = i.indexrelid and k.conrelid = t.oid
                             and k.conexclop is not null
                             and k.conexclop[col.position::int] <> 'pg_catalog.=(uuid,uuid)'::regoperator))
             order by 1
            """,
        ),
        Rule(
            "T5", "a foreign key to a tenant table that does not carry the tenant column on both sides, or is not enforced and validated",
            """
            select format('%s on %s', k.conname, src.name)
              from pg_constraint k
              join relation src on src.oid = k.conrelid
              join keyed dst on dst.oid = k.confrelid
              left join keyed own on own.oid = k.conrelid
             where k.contype = 'f'
               and not (k.conenforced and k.convalidated
                        and exists (select 1
                                      from generate_subscripts(k.conkey, 1) as p
                                     where k.conkey[p] = own.key_attnum
                                       and k.confkey[p] = dst.key_attnum))
             order by 1
            """,
        ),
        // When a foreign key deletes or changes rows by itself, PostgreSQL does it as the table's
        // owner with row-level security off, and any trigger on those rows runs the same way: it
        // sees every tenant. So a key may only refuse; the code removes the rows itself.
        Rule(
            "T5", "a foreign key that deletes or changes rows by itself (cascade, set null, set default); its triggers would run as the owner, outside the policy",
            """
            select format('%s on %s', k.conname, src.name)
              from pg_constraint k
              join relation src on src.oid = k.conrelid
             where k.contype = 'f'
               and (k.confdeltype not in ('a', 'r') or k.confupdtype not in ('a', 'r'))
               -- Between two shared tables only the owner can delete, so nothing is gained.
               and exists (select 1 from tenant_table t where t.oid in (k.conrelid, k.confrelid))
             order by 1
            """,
        ),
        Rule(
            "T2 and T5", "a foreign key whose check is switched off",
            """
            select distinct format('%s on %s', coalesce(k.conname, t.tgname), r.name)
              from pg_trigger t
              join relation r on r.oid = t.tgrelid
              left join pg_constraint k on k.oid = t.tgconstraint
             where t.tgisinternal
               and t.tgenabled <> 'O'
             order by 1
            """,
        ),
        Rule(
            "T6", "row-level security is not both enabled and forced",
            """
            select t.name
              from tenant_table t
             where not (t.relrowsecurity and t.relforcerowsecurity)
             order by 1
            """,
        ),
        Rule(
            "T6", "the tenant_isolation policy is missing or is not the pattern's",
            """
            select t.name
              from tenant_table t
             where not exists (
                   select 1
                     from pg_policy p
                    where p.polrelid = t.oid and p.polname = 'tenant_isolation'
                      and p.polpermissive and p.polcmd = '*' and p.polroles = '{0}'::oid[]
                      and pg_get_expr(p.polqual, p.polrelid) = $POLICY
                      and pg_get_expr(p.polwithcheck, p.polrelid) = $POLICY)
             order by 1
            """,
        ),
        // The rule above compares the policy as text, and text can be made to look right: an
        // operator of our own named "=" prints the same. A true pattern policy depends on its
        // table and on nothing else that is ours, and that cannot be dressed up.
        Rule(
            "T6", "a policy that uses a function, operator, type or table that is not the server's own",
            """
            select distinct format('%s on %s', p.polname, r.name)
              from pg_policy p
              join relation r on r.oid = p.polrelid
              join pg_depend d on d.classid = 'pg_policy'::regclass and d.objid = p.oid
             where not (d.refclassid = 'pg_class'::regclass and d.refobjid = p.polrelid)
             order by 1
            """,
        ),
        Rule(
            "T7", "a policy besides tenant_isolation for the core's group or one of its logins; it would open the table to every request",
            """
            select format('%s on %s to %s', p.polname, r.name, m.id::regrole)
              from pg_policy p
              join relation r on r.oid = p.polrelid,
                   unnest(p.polroles) as m(id)
             where p.polname <> 'tenant_isolation'
               and m.id <> 0
               and pg_has_role(m.id, (select g.oid from pg_roles g where g.rolname = '$CORE_GROUP'), 'MEMBER')
             order by 1
            """,
        ),
        Rule(
            "T7", "a policy besides tenant_isolation that is not a listed exception",
            """
            select format('%s on %s to %s', p.polname, r.name, roles.names)
              from pg_policy p
              join relation r on r.oid = p.polrelid,
                   lateral (select string_agg(case when m.id = 0 then 'PUBLIC' else m.id::regrole::text end, ','
                                              order by m.id) as names
                              from unnest(p.polroles) as m(id)) roles
             where p.polname <> 'tenant_isolation'
               and format('%s on %s to %s', p.polname, r.name, roles.names) <> all (string_to_array(:policies, ';'))
             order by 1
            """,
        ),
        Rule(
            "T8", "a partition that a role other than the owner holds rights on; grant the parent only",
            """
            select distinct format('%s to %s', g.shown, g.grantee)
              from granted g
             where g.relispartition
             order by 1
            """,
        ),
        // Every role can read how a table is partitioned. Split by tenant, the bounds would list
        // the tenants' IDs, and those are what injected SQL would need to pick another tenant.
        Rule(
            "T8", "a table partitioned by list or range on the tenant column; its bounds would show tenant IDs to every role",
            """
            select t.name
              from keyed t
              join pg_partitioned_table pt on pt.partrelid = t.oid
             where pt.partstrat in ('l', 'r')
               and exists (select 1 from unnest(pt.partattrs) as a(attnum) where a.attnum = t.key_attnum)
             order by 1
            """,
        ),
        // The same goes for everything else that every role can read about a table: the bounds of
        // a partition, a check, a default, the condition of an index, the text of a view. An ID
        // has no place in any of them; if it is a tenant's, it tells which tenants are here.
        Rule(
            "T8", "an ID written into a definition or comment that every role can read",
            """
            select found.place
              from (
                    select format('partition bound of %s', r.name) as place, pg_get_expr(c.relpartbound, c.oid) as text
                      from relation r
                      join pg_class c on c.oid = r.oid
                     where c.relpartbound is not null
                    union all
                    select format('check %s on %s', k.conname, r.name), pg_get_constraintdef(k.oid)
                      from pg_constraint k
                      join relation r on r.oid = k.conrelid
                     where k.contype = 'c'
                    union all
                    select format('default of %s (%I)', r.name, a.attname), pg_get_expr(d.adbin, d.adrelid)
                      from pg_attrdef d
                      join relation r on r.oid = d.adrelid
                      join pg_attribute a on a.attrelid = d.adrelid and a.attnum = d.adnum
                    union all
                    select format('index %s on %s', i.indexrelid::regclass, r.name),
                           concat_ws(' ', pg_get_expr(i.indpred, i.indrelid), pg_get_expr(i.indexprs, i.indrelid))
                      from pg_index i
                      join relation r on r.oid = i.indrelid
                     where i.indpred is not null or i.indexprs is not null
                    union all
                    select format('view %s', r.name), pg_get_viewdef(r.oid)
                      from relation r
                     where r.relkind = 'v'
                    union all
                    select format('trigger %s on %s', g.tgname, r.name), pg_get_triggerdef(g.oid)
                      from pg_trigger g
                      join relation r on r.oid = g.tgrelid
                     where not g.tgisinternal
                    union all
                    select format('function %s', p.oid::regprocedure), p.prosrc
                      from pg_proc p
                      join pg_namespace n on n.oid = p.pronamespace
                     where $OUR_SCHEMA
                    union all
                    select 'comment on ' || pg_describe_object(d.classoid, d.objoid, d.objsubid), d.description
                      from pg_description d
                    union all
                    select 'comment on ' || pg_describe_object(d.classoid, d.objoid, 0), d.description
                      from pg_shdescription d
                   ) found
             where found.text ~* '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
             order by 1
            """,
        ),
        Rule(
            "T10", "a partition and its parent of which only one is a shared table; rows read through the parent would skip the policy",
            """
            select format('%s is a partition of %s', c.name, p.name)
              from pg_inherits i
              join relation c on c.oid = i.inhrelid
              join relation p on p.oid = i.inhparent
             where c.relispartition
               and (exists (select 1 from tenant_table t where t.oid = c.oid))
                   <> (exists (select 1 from tenant_table t where t.oid = p.oid))
             order by 1
            """,
        ),
        Rule(
            "T10", "listed as a shared table but not in the database",
            """
            select s.name
              from unnest(string_to_array(:shared, ',')) as s(name)
             where to_regclass(s.name) is null
             order by 1
            """,
        ),
        Rule(
            "T2 and T10", "a role other than the owner can do more than read the tenant table or a shared table",
            """
            select distinct format('%s on %s to %s', g.privilege_type, g.shown, g.grantee)
              from granted g
             where (g.name = '$TENANT' or g.name = any (string_to_array(:shared, ',')))
               and g.privilege_type <> 'SELECT'
             order by 1
            """,
        ),

        // ---- Owner and rights: R1 to R4 ----
        Rule(
            "R1", "the database's owner is a superuser, can bypass row-level security or reads the replication stream",
            """
            select r.rolname
              from owner o
              join pg_roles r on r.oid = o.id
             where r.rolsuper or r.rolbypassrls or r.rolreplication
            """,
        ),
        Rule(
            "R1", "the database's owner is a member of another role, and so holds what that role holds",
            """
            select format('%s is a member of %s', me.rolname, r.rolname)
              from owner o
              join pg_roles me on me.oid = o.id,
                   pg_roles r
             where r.oid <> o.id
               and r.rolname <> 'pg_database_owner'
               and pg_has_role(o.id, r.oid, 'MEMBER')
             order by 1
            """,
        ),
        Rule(
            "R5", "a setting is preset for the owner or the database that changes what a statement means or who runs it",
            """
            select setting
              from owner o, pg_db_role_setting x, unnest(x.setconfig) as setting
             where x.setrole in (0, o.id)
               and x.setdatabase in (0, (select oid from pg_database where datname = current_database()))
               and (lower(split_part(setting, '=', 1)) = any (string_to_array(:presets, ','))
                    or lower(setting) like 'nitasi.%')
             order by 1
            """,
        ),
        Rule(
            "R1", "does not belong to the database's owner",
            """
            select format('%s (owner %s)', r.name, r.relowner::regrole)
              from relation r, owner o
             where r.relowner <> o.id
               and r.relkind not in ('i', 'I')
            union all
            select format('schema %s (owner %s)', n.nspname, n.nspowner::regrole)
              from pg_namespace n, owner o
             where $OUR_SCHEMA
               and n.nspowner not in (o.id, 'pg_database_owner'::regrole)
             order by 1
            """,
        ),
        Rule(
            "R3", "a right given to a role other than $CORE_GROUP; rights go to the group, table by table",
            """
            select distinct format('%s on %s to %s', g.privilege_type, g.shown, g.grantee)
              from granted g
             where g.grantee <> '$CORE_GROUP'
               and format('%s on %s', g.grantee, g.name) <> all (string_to_array(:grantees, ';'))
             order by 1
            """,
        ),
        Rule(
            "R3", "a right given together with the right to pass it on",
            """
            select distinct format('%s on %s to %s', g.privilege_type, g.shown, g.grantee)
              from granted g
             where g.is_grantable
             order by 1
            """,
        ),
        Rule(
            "R3", "default rights are set; rights are granted table by table, never by default",
            """
            select format('by %s for objects of kind %s%s', d.defaclrole::regrole, d.defaclobjtype,
                          case when d.defaclnamespace = 0 then ''
                               else ' in schema ' || d.defaclnamespace::regnamespace end)
              from pg_default_acl d
             order by 1
            """,
        ),
        Rule(
            "R2", "a right beyond select, insert, update and delete on a table or view",
            """
            select distinct format('%s on %s to %s', g.privilege_type, g.shown, g.grantee)
              from granted g
             where g.relkind in ('r', 'p', 'v')
               and g.privilege_type not in ('SELECT', 'INSERT', 'UPDATE', 'DELETE')
             order by 1
            """,
        ),
        Rule(
            "R2", "a role other than the owner may create objects in a schema",
            """
            select format('%s to %s', n.nspname, case when a.grantee = 0 then 'PUBLIC' else a.grantee::regrole::text end)
              from pg_namespace n, aclexplode(n.nspacl) a, owner o
             where $OUR_SCHEMA
               and a.privilege_type = 'CREATE'
               and a.grantee not in (o.id, 'pg_database_owner'::regrole)
             order by 1
            """,
        ),
        Rule(
            "R4", "the database is open to more than its owner and the logins that were given it",
            """
            select 'every role, by default'
              from pg_database d
             where d.datname = current_database() and d.datacl is null
            union all
            select format('%s to %s', a.privilege_type, case when a.grantee = 0 then 'PUBLIC' else a.grantee::regrole::text end)
              from pg_database d, aclexplode(d.datacl) a
             where d.datname = current_database()
               and a.grantee <> d.datdba
               and (a.grantee = 0 or a.privilege_type <> 'CONNECT')
             order by 1
            """,
        ),

        Rule(
            "R4", "the right to connect is held by a group, and so by every login in it; give it to one login",
            """
            select g.rolname
              from pg_database d
             cross join lateral aclexplode(d.datacl) a
              join pg_roles g on g.oid = a.grantee
             where d.datname = current_database()
               and a.privilege_type = 'CONNECT'
               and not g.rolcanlogin
             order by 1
            """,
        ),

        // ---- Not allowed ----
        // A table read through its parent is guarded by the parent's policy alone. If the parent
        // is a shared table, which has none, every tenant's rows come back.
        Rule(
            NOT_ALLOWED, "a table that inherits from another, other than a partition",
            """
            select format('%s inherits from %s', c.name, p.name)
              from pg_inherits i
              join relation c on c.oid = i.inhrelid
              join relation p on p.oid = i.inhparent
             where not c.relispartition
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "a view without security_invoker; it would read as its owner",
            """
            select r.name
              from relation r
             where r.relkind = 'v'
               and not coalesce((select o.option_value::boolean
                                   from pg_options_to_table(r.reloptions) o
                                  where o.option_name = 'security_invoker'), false)
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "a security definer function; it would run as its owner",
            """
            select p.oid::regprocedure::text
              from pg_proc p
              join pg_namespace n on n.oid = p.pronamespace
             where $OUR_SCHEMA
               and p.prosecdef
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "a materialized view or a foreign table; neither can have row-level security",
            """
            select r.name
              from relation r
             where r.relkind in ('m', 'f')
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "a sequence that a role other than the owner can use; it counts across tenants",
            """
            select distinct format('%s to %s', g.name, g.grantee)
              from granted g
             where g.relkind = 'S'
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "an identity column on a tenant table; it counts across tenants",
            """
            select format('%s (%I)', t.name, a.attname)
              from tenant_table t
              join pg_attribute a on a.attrelid = t.oid and a.attnum > 0 and not a.attisdropped
             where a.attidentity <> ''
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "an extension that is not listed; it can bring functions that read what the policy hides",
            """
            select e.extname
              from pg_extension e
             where e.extname <> all (string_to_array(:extensions, ','))
             order by 1
            """,
        ),
        Rule(
            NOT_ALLOWED, "a large object",
            "select 'large object ' || m.oid from pg_largeobject_metadata m order by m.oid",
        ),
        Rule(
            NOT_ALLOWED, "a rule on a table; it would act as the table's owner",
            """
            select format('%s on %s', w.rulename, r.name)
              from pg_rewrite w
              join relation r on r.oid = w.ev_class
             where w.rulename <> '_RETURN'
             order by 1
            """,
        ),
    )
}
