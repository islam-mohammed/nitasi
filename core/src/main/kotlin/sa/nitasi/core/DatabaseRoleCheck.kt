package sa.nitasi.core

import org.springframework.beans.factory.InitializingBean
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/**
 * Before the core serves anything, it checks that its own database role keeps rules R2, R4 and
 * R5 of docs/tenancy.md. These are settings, and a setting can be wrong; a wrong one would open
 * a way round row-level security. If any rule is broken the core does not start.
 *
 * The same rules can be asked about any other role, which is how the structure test checks
 * every login that may connect to a tenant database.
 *
 * Step 5 of P1-01 moves this check into the routing, where it runs once for each database and
 * stops only that database from being served (rule R6).
 */
@Component
internal class DatabaseRoleCheck(private val jdbc: JdbcOperations) : InitializingBean {

    override fun afterPropertiesSet() {
        val problems = findProblems(jdbc)
        check(problems.isEmpty()) {
            val (role, database) = jdbc.queryForList("select current_user, current_database()")
                .single().values.map { it.toString() }
            "The core's database role $role in database $database breaks the rules in " +
                "docs/tenancy.md:\n" + problems.joinToString("\n") { " - $it" }
        }
    }

    companion object {

        /** The group role that every table grant goes to (rule R3). */
        const val CORE_GROUP = "nitasi_core"

        /**
         * Every rule that [role] breaks in the current database; empty if none. Without a role,
         * the role of this connection is checked.
         */
        fun findProblems(jdbc: JdbcOperations, role: String? = null): List<String> {
            val subject = role ?: jdbc.queryForObject("select current_user::text", String::class.java)
            val parameters = mapOf("role" to subject)
            val named = NamedParameterJdbcTemplate(jdbc)
            return rules.mapNotNull { rule ->
                val found = named.queryForList(rule.query, parameters, String::class.java)
                if (found.isEmpty()) null else "${rule.id}: ${rule.problem}: ${found.joinToString(", ")}"
            }
        }

        private class Rule(val id: String, val problem: String, val query: String)

        /** The role under examination. Every rule reads it from here, so it is named once. */
        private const val SUBJECT =
            "subject as (select r.oid, r.rolname from pg_roles r where r.rolname = :role)"
        private const val CURRENT_DATABASE =
            "(select oid from pg_database where datname = current_database())"

        private val rules = listOf(
            Rule(
                "R4",
                "there is no such role",
                """
                select :role::text
                 where not exists (select 1 from pg_roles where rolname = :role)
                """,
            ),
            Rule(
                "R2",
                "the role has powers that bypass or change security",
                """
                with $SUBJECT
                select v.power
                  from subject s
                  join pg_roles r on r.oid = s.oid,
                       lateral (values ('superuser', r.rolsuper),
                                       ('bypasses row-level security', r.rolbypassrls),
                                       ('creates roles', r.rolcreaterole),
                                       ('creates databases', r.rolcreatedb),
                                       ('reads the replication stream', r.rolreplication)) as v(power, held)
                 where v.held
                """,
            ),
            // Membership lends everything the other role holds, including what the server gives
            // its built-in roles (reading files on the server, reading every table). So the only
            // membership allowed is the group, and the group must be nothing but a holder of
            // table rights.
            Rule(
                "R2",
                "the role is a member of a role other than $CORE_GROUP, or $CORE_GROUP has powers of its own",
                """
                with $SUBJECT
                select r.rolname
                  from subject s, pg_roles r
                 where r.oid <> s.oid
                   and pg_has_role(s.oid, r.oid, 'MEMBER')
                   and (r.rolname <> '$CORE_GROUP'
                        or r.rolsuper or r.rolbypassrls or r.rolcreaterole or r.rolcreatedb
                        or r.rolreplication or r.rolcanlogin)
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role owns objects in this database, itself or through a role it belongs to",
                """
                with $SUBJECT,
                owner as (
                    select datdba as id from pg_database where datname = current_database()
                    union select nspowner from pg_namespace
                    union select relowner from pg_class
                    union select proowner from pg_proc
                    union select typowner from pg_type
                    union select extowner from pg_extension
                )
                select r.rolname
                  from subject s,
                       owner o
                  join pg_roles r on r.oid = o.id
                 where pg_has_role(s.oid, o.id, 'MEMBER')
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role can create objects",
                """
                with $SUBJECT
                select 'in the database'
                  from subject s
                 where has_database_privilege(s.oid, current_database(), 'CREATE')
                union all
                select 'temporary tables'
                  from subject s
                 where has_database_privilege(s.oid, current_database(), 'TEMPORARY')
                union all
                (select 'in schema ' || n.nspname
                   from subject s, pg_namespace n
                  where has_schema_privilege(s.oid, n.oid, 'CREATE')
                  order by 1)
                """,
            ),
            Rule(
                "R2",
                "the role holds a right beyond select, insert, update and delete on",
                """
                with $SUBJECT
                select c.oid::regclass::text
                  from subject s, pg_class c
                 where c.relkind in ('r', 'p', 'v', 'm', 'f')
                   and c.relnamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace)
                   and has_table_privilege(s.oid, c.oid, 'TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
                 order by 1
                """,
            ),
            // The server keeps some functions from ordinary roles: reading files, managing
            // replication, signalling other sessions. One grant of such a function is a way round.
            Rule(
                "R2",
                "the role may run a function that ordinary roles may not",
                """
                with $SUBJECT
                select p.oid::regprocedure::text
                  from subject s, pg_proc p
                 where not has_function_privilege('public', p.oid, 'EXECUTE')
                   and has_function_privilege(s.oid, p.oid, 'EXECUTE')
                 order by 1
                """,
            ),
            Rule(
                "R4",
                "the role is not a direct member of $CORE_GROUP",
                """
                with $SUBJECT
                select '$CORE_GROUP'
                  from subject s
                 where not exists (
                       select 1
                         from pg_auth_members m
                         join pg_roles g on g.oid = m.roleid
                        where g.rolname = '$CORE_GROUP'
                          and m.member = s.oid)
                """,
            ),
            Rule(
                "R4",
                "every role (PUBLIC) may connect to this database or make temporary tables in it",
                """
                select 'PUBLIC'
                  from pg_database d
                 where d.datname = current_database()
                   and (d.datacl is null
                        or exists (select 1
                                     from aclexplode(d.datacl) a
                                    where a.grantee = 0
                                      and a.privilege_type in ('CONNECT', 'TEMPORARY')))
                """,
            ),
            Rule(
                "R4",
                "the role may connect to other databases",
                """
                with $SUBJECT
                select d.datname
                  from subject s, pg_database d
                 where d.datallowconn
                   and d.datname <> current_database()
                   and has_database_privilege(s.oid, d.oid, 'CONNECT')
                 order by 1
                """,
            ),
            Rule(
                "R5",
                "a tenant or another nitasi setting is preset",
                """
                with $SUBJECT
                select setting
                  from subject s, pg_db_role_setting x, unnest(x.setconfig) as setting
                 where setting like 'nitasi.%'
                   and x.setrole in (0, s.oid)
                   and x.setdatabase in (0, $CURRENT_DATABASE)
                union all
                select 'on this connection: nitasi.tenant_id=' || current_setting('nitasi.tenant_id', true)
                  from subject s
                 where s.rolname = current_user
                   and coalesce(current_setting('nitasi.tenant_id', true), '') <> ''
                """,
            ),
        )
    }
}
