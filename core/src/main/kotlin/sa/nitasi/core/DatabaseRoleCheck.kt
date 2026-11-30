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

    /** What a login is for, which decides how it relates to the core's group. */
    enum class Login {
        /** The core's own login: a direct member of the group, and of nothing else. */
        CORE,

        /**
         * A login for another job, listed as an exception with its reason, such as a role that
         * takes backups. It stands alone: in the group it would gain all of the core's rights.
         */
        OTHER_JOB,
    }

    companion object {

        /** The group role that every table grant goes to (rule R3). */
        const val CORE_GROUP = "nitasi_core"

        /**
         * Settings that may be preset for a role or a database (rule R5): time limits and the
         * time zone. Anything else is refused, because a preset changes every statement without
         * any code asking for it: a preset tenant, a search path, or replica mode, which
         * switches foreign keys off. Compared in lower case.
         */
        val PRESETS_ALLOWED = listOf(
            "statement_timeout", "lock_timeout", "transaction_timeout",
            "idle_in_transaction_session_timeout", "idle_session_timeout", "timezone",
        )

        /**
         * Every rule that [role] breaks in the current database; empty if none. Without a role,
         * the role of this connection is checked.
         */
        fun findProblems(jdbc: JdbcOperations, role: String? = null, login: Login = Login.CORE): List<String> {
            val subject = role ?: jdbc.queryForObject("select current_user::text", String::class.java)
            val parameters = mapOf("role" to subject, "presets" to PRESETS_ALLOWED.joinToString(","))
            val named = NamedParameterJdbcTemplate(jdbc)
            return rules.filter { it.appliesTo == null || it.appliesTo == login }.mapNotNull { rule ->
                val found = named.queryForList(rule.query, parameters, String::class.java)
                if (found.isEmpty()) null else "${rule.id}: ${rule.problem}: ${found.joinToString(", ")}"
            }
        }

        private class Rule(val id: String, val problem: String, val query: String, val appliesTo: Login? = null)

        /** The role under examination. Every rule reads it from here, so it is named once. */
        private const val SUBJECT =
            "subject as (select r.oid, r.rolname from pg_roles r where r.rolname = :role)"
        private const val CURRENT_DATABASE =
            "(select oid from pg_database where datname = current_database())"
        private const val SYSTEM_SCHEMAS = "('pg_catalog'::regnamespace, 'information_schema'::regnamespace)"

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
                Login.CORE,
            ),
            Rule(
                "R2",
                "the role is a member of another role; a login for another job stands alone",
                """
                with $SUBJECT
                select r.rolname
                  from subject s, pg_roles r
                 where r.oid <> s.oid
                   and pg_has_role(s.oid, r.oid, 'MEMBER')
                 order by 1
                """,
                Login.OTHER_JOB,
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
            // A large object is not a table, so no policy guards it. One made while serving one
            // tenant can be read by the same login while serving another. The right to make them
            // is withdrawn from every role in each tenant database (database/dev-setup.sql).
            Rule(
                "R2",
                "the role can create large objects",
                """
                with $SUBJECT
                select p.oid::regprocedure::text
                  from subject s, pg_proc p
                 where p.pronamespace = 'pg_catalog'::regnamespace
                   and p.proname in ('lo_creat', 'lo_create', 'lo_from_bytea')
                   and has_function_privilege(s.oid, p.oid, 'EXECUTE')
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role holds a right beyond select, insert, update and delete, or may pass a right on, on",
                """
                with $SUBJECT
                select c.oid::regclass::text
                  from subject s, pg_class c
                 where c.relkind in ('r', 'p', 'v', 'm', 'f')
                   and c.relnamespace not in $SYSTEM_SCHEMAS
                   and has_table_privilege(s.oid, c.oid,
                           'TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, SELECT WITH GRANT OPTION, ' ||
                           'INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION, DELETE WITH GRANT OPTION')
                 order by 1
                """,
            ),
            // The server's own tables hold what the policy hides: statistics keep sample values
            // of every tenant, and other tables keep passwords. Ordinary roles cannot read those.
            Rule(
                "R2",
                "the role holds a right on a system table that ordinary roles lack",
                """
                with $SUBJECT
                select distinct c.oid::regclass::text
                  from subject s, pg_class c,
                       unnest(array['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN'])
                           as right_(name)
                 where c.relnamespace in $SYSTEM_SCHEMAS
                   and c.relkind in ('r', 'p', 'v', 'm', 'f', 'S')
                   and has_table_privilege(s.oid, c.oid, right_.name)
                   and not has_table_privilege('public', c.oid, right_.name)
                union
                select distinct format('%s (%I)', c.oid::regclass, a.attname)
                  from subject s, pg_class c
                  join pg_attribute a on a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped,
                       unnest(array['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) as right_(name)
                 where c.relnamespace in $SYSTEM_SCHEMAS
                   and c.relkind in ('r', 'p', 'v', 'm', 'f')
                   and has_column_privilege(s.oid, c.oid, a.attnum, right_.name)
                   and not has_column_privilege('public', c.oid, a.attnum, right_.name)
                   and not has_table_privilege(s.oid, c.oid, right_.name)
                 order by 1
                """,
            ),
            // The server keeps some functions from ordinary roles: reading files, managing
            // replication, signalling other sessions. One grant of such a function is a way round.
            // A function of our own that only the group may run is not one of these.
            Rule(
                "R2",
                "the role may run a function that ordinary roles may not",
                """
                with $SUBJECT
                select p.oid::regprocedure::text
                  from subject s, pg_proc p
                 where p.proowner <> (select datdba from pg_database where datname = current_database())
                   and not has_function_privilege('public', p.oid, 'EXECUTE')
                   and has_function_privilege(s.oid, p.oid, 'EXECUTE')
                 order by 1
                """,
            ),
            Rule(
                "R2",
                "the role may change a server setting that ordinary roles may not",
                """
                with $SUBJECT
                select a.parname
                  from subject s, pg_parameter_acl a
                 where has_parameter_privilege(s.oid, a.parname, 'SET')
                    or has_parameter_privilege(s.oid, a.parname, 'ALTER SYSTEM')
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
                Login.CORE,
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
                "a setting is preset for the role or the database; only time limits and the time zone may be",
                """
                with $SUBJECT
                select setting
                  from subject s, pg_db_role_setting x, unnest(x.setconfig) as setting
                 where lower(split_part(setting, '=', 1)) <> all (string_to_array(:presets, ','))
                   and x.setrole in (0, s.oid)
                   and x.setdatabase in (0, $CURRENT_DATABASE)
                 order by 1
                """,
            ),
            // What a connection carries can be seen only from that connection, so these two are
            // found only when a role checks itself.
            Rule(
                "R5",
                "this connection carries a tenant, or has foreign keys and triggers switched off",
                """
                with $SUBJECT
                select 'nitasi.tenant_id=' || current_setting('nitasi.tenant_id', true)
                  from subject s
                 where s.rolname = current_user
                   and coalesce(current_setting('nitasi.tenant_id', true), '') <> ''
                union all
                select 'session_replication_role=' || current_setting('session_replication_role')
                  from subject s
                 where s.rolname = current_user
                   and current_setting('session_replication_role') <> 'origin'
                """,
            ),
        )
    }
}
