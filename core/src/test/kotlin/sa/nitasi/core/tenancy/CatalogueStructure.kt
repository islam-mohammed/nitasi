package sa.nitasi.core.tenancy

import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import sa.nitasi.core.DatabaseRoleCheck

/**
 * The rules for the catalogue (docs/tenancy.md, "Where data lives"). The catalogue lists every
 * tenant of the cell, so it has no tenant column and no row-level security; the tenant database
 * rules (TenantDatabaseStructure) do not apply to it. What must hold instead:
 *
 * - C1: the owner role owns the database and everything in it, and is not a superuser and cannot
 *   bypass row-level security (as rule R1).
 * - C2: the core can only read. Neither its group nor any role in the group holds any other right
 *   on a table, view or sequence, or may pass a right on.
 * - C3: everyone (PUBLIC) holds no right on a table, view or sequence.
 * - C4: no column whose name says it holds a password, a key, a token or a connection string.
 *   The catalogue names a credential; the secret stays in the secrets store.
 * - C5: no function that runs as its owner, and no rule on a table. Either would let the core's
 *   reading role change what it cannot change itself.
 * - C6: the core's group, and every role in it, cannot read the name of an owner credential. The
 *   running core never holds an owner role's credential (rule R1), so it need not know the name.
 *
 * Each rule returns what breaks it. Run as any role that can connect to the catalogue.
 */
object CatalogueStructure {

    fun findProblems(jdbc: JdbcOperations, group: String = DatabaseRoleCheck.CORE_GROUP): List<String> {
        val named = NamedParameterJdbcTemplate(jdbc)
        return rules.mapNotNull { rule ->
            val found = named.queryForList(rule.query, mapOf("group" to group), String::class.java)
            if (found.isEmpty()) null else "${rule.id}: ${rule.problem}: ${found.joinToString(", ")}"
        }
    }

    private class Rule(val id: String, val problem: String, val query: String)

    private const val OURS =
        "c.relnamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace, 'pg_toast'::regnamespace)"

    private val rules = listOf(
        Rule(
            "C1",
            "the catalogue's owner is a superuser or can bypass row-level security",
            """
            select r.rolname
              from pg_database d
              join pg_roles r on r.oid = d.datdba
             where d.datname = current_database()
               and (r.rolsuper or r.rolbypassrls or r.rolreplication)
            """,
        ),
        Rule(
            "C1",
            "an object that the catalogue's owner does not own",
            """
            select c.relnamespace::regnamespace::text || '.' || c.relname || ' (' || pg_get_userbyid(c.relowner) || ')'
              from pg_class c
             where $OURS
               and c.relowner <> (select datdba from pg_database where datname = current_database())
            union all
            select p.oid::regprocedure::text || ' (' || pg_get_userbyid(p.proowner) || ')'
              from pg_proc p
             where p.pronamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace)
               and p.proowner <> (select datdba from pg_database where datname = current_database())
            order by 1
            """,
        ),
        Rule(
            "C2",
            "the core's group, or a role in it, holds a right beyond reading",
            """
            select distinct r.rolname || ' on ' || c.relnamespace::regnamespace::text || '.' || c.relname
              from pg_class c, pg_roles r
             where $OURS
               and c.relkind in ('r', 'p', 'v', 'm', 'f', 'S')
               -- A superuser counts as a member of every role; it is outside this design (known limit 6).
               and pg_has_role(r.oid, :group, 'MEMBER')
               and not r.rolsuper
               and r.oid <> c.relowner
               and (case when c.relkind = 'S'
                         then has_sequence_privilege(r.oid, c.oid, 'USAGE, UPDATE, SELECT WITH GRANT OPTION')
                         else has_table_privilege(r.oid, c.oid,
                                  'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, ' ||
                                  'SELECT WITH GRANT OPTION')
                    end)
             order by 1
            """,
        ),
        Rule(
            "C3",
            "everyone (PUBLIC) holds a right on",
            """
            select distinct c.relnamespace::regnamespace::text || '.' || c.relname || ' (' || a.privilege_type || ')'
              from pg_class c, aclexplode(c.relacl) a
             where $OURS
               and a.grantee = 0
             order by 1
            """,
        ),
        Rule(
            "C4",
            "a column whose name says it holds a secret or a connection string",
            """
            select c.relnamespace::regnamespace::text || '.' || c.relname || '.' || a.attname
              from pg_class c
              join pg_attribute a on a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped
             where $OURS
               and c.relkind in ('r', 'p', 'v', 'm', 'f')
               and a.attname ~* '(password|passwd|secret|token|private_key|api_key|jdbc|connection_string|dsn)'
             order by 1
            """,
        ),
        Rule(
            "C6",
            "a role of the core can read the name of an owner credential",
            """
            select distinct r.rolname || ' can read tenant_database.owner_credential_name'
              from pg_roles r
             where pg_has_role(r.oid, :group, 'MEMBER')
               and not r.rolsuper
               and has_column_privilege(r.oid, 'public.tenant_database'::regclass, 'owner_credential_name', 'SELECT')
             order by 1
            """,
        ),
        Rule(
            "C5",
            "a function that runs as its owner, or a rule on a table",
            """
            select p.oid::regprocedure::text
              from pg_proc p
             where p.pronamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace)
               and p.prosecdef
            union all
            select w.rulename || ' on ' || c.relnamespace::regnamespace::text || '.' || c.relname
              from pg_rewrite w
              join pg_class c on c.oid = w.ev_class
             where $OURS
               and c.relkind <> 'v'
            order by 1
            """,
        ),
    )
}
