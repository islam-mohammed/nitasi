package sa.nitasi.core

import org.springframework.beans.factory.InitializingBean
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.stereotype.Component

/**
 * Before the core serves anything, it checks that its own database role keeps rules R2, R4 and
 * R5 of docs/tenancy.md. These are settings, and a setting can be wrong; a wrong one would open
 * a way round row-level security. If any rule is broken the core does not start.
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

        /** Every broken rule for the current role in the current database; empty if none. */
        fun findProblems(jdbc: JdbcOperations): List<String> =
            rules.mapNotNull { rule ->
                val found = jdbc.queryForList(rule.query, String::class.java)
                if (found.isEmpty()) null else "${rule.id}: ${rule.problem}: ${found.joinToString(", ")}"
            }

        private class Rule(val id: String, val problem: String, val query: String)

        private const val CURRENT_ROLE = "(select oid from pg_roles where rolname = current_user)"
        private const val CURRENT_DATABASE =
            "(select oid from pg_database where datname = current_database())"

        private val rules = listOf(
            Rule(
                "R2",
                "the role has powers that bypass or change security",
                """
                select v.power
                  from pg_roles r,
                       lateral (values ('superuser', r.rolsuper),
                                       ('bypasses row-level security', r.rolbypassrls),
                                       ('creates roles', r.rolcreaterole),
                                       ('creates databases', r.rolcreatedb)) as v(power, held)
                 where r.rolname = current_user and v.held
                """,
            ),
            Rule(
                "R2",
                "the role is a member of a role with such powers",
                """
                select r.rolname
                  from pg_roles r
                 where r.rolname <> current_user
                   and (r.rolsuper or r.rolbypassrls or r.rolcreaterole or r.rolcreatedb)
                   and pg_has_role(current_user, r.oid, 'MEMBER')
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role owns objects in this database, itself or through a role it belongs to",
                """
                with owner as (
                    select datdba as id from pg_database where datname = current_database()
                    union select nspowner from pg_namespace
                    union select relowner from pg_class
                    union select proowner from pg_proc
                    union select typowner from pg_type
                    union select extowner from pg_extension
                )
                select r.rolname
                  from owner o
                  join pg_roles r on r.oid = o.id
                 where pg_has_role(current_user, o.id, 'MEMBER')
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role can create objects",
                """
                select 'in the database'
                 where has_database_privilege(current_database(), 'CREATE')
                union all
                select 'temporary tables'
                 where has_database_privilege(current_database(), 'TEMPORARY')
                union all
                (select 'in schema ' || nspname
                   from pg_namespace
                  where has_schema_privilege(oid, 'CREATE')
                  order by 1)
                """,
            ),
            Rule(
                "R2",
                "the role can truncate or add triggers to",
                """
                select c.oid::regclass::text
                  from pg_class c
                 where c.relkind in ('r', 'p')
                   and c.relnamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace)
                   and (has_table_privilege(c.oid, 'TRUNCATE') or has_table_privilege(c.oid, 'TRIGGER'))
                 order by 1
                """,
            ),
            Rule(
                "R4",
                "the role is not a direct member of $CORE_GROUP",
                """
                select '$CORE_GROUP'
                 where not exists (
                       select 1
                         from pg_auth_members m
                         join pg_roles g on g.oid = m.roleid
                        where g.rolname = '$CORE_GROUP'
                          and m.member = $CURRENT_ROLE)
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
                select datname
                  from pg_database
                 where datallowconn
                   and datname <> current_database()
                   and has_database_privilege(oid, 'CONNECT')
                 order by 1
                """,
            ),
            Rule(
                "R5",
                "a tenant or another nitasi setting is preset",
                """
                select setting
                  from pg_db_role_setting s, unnest(s.setconfig) as setting
                 where setting like 'nitasi.%'
                   and s.setrole in (0, $CURRENT_ROLE)
                   and s.setdatabase in (0, $CURRENT_DATABASE)
                union all
                select 'on this connection: nitasi.tenant_id=' || current_setting('nitasi.tenant_id', true)
                 where coalesce(current_setting('nitasi.tenant_id', true), '') <> ''
                """,
            ),
        )
    }
}
