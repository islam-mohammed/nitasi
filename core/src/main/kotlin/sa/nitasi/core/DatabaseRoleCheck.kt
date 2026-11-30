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
         * Settings that must not be preset for a role or a database (rule R5). Each changes what
         * a statement means or who runs it, with no code asking for it: the search path, replica
         * mode (which switches foreign keys and triggers off), a role to act as, libraries to
         * load, and the old rule that let every role read every large object. Any setting of our
         * own (`nitasi.`), above all the tenant, is refused as well.
         *
         * Settings that tune or log, such as time limits or memory, may be preset: refusing
         * those would turn an operator's tuning into an outage. Compared in lower case.
         */
        val PRESETS_REFUSED = listOf(
            "search_path", "session_replication_role", "role", "session_authorization",
            "session_preload_libraries", "local_preload_libraries", "lo_compat_privileges",
        )

        /**
         * Every rule that [role] breaks in the current database; empty if none. Without a role,
         * the role of this connection is checked. [group] is the core's group; only tests name
         * another, so that they need not touch the real one.
         */
        fun findProblems(
            jdbc: JdbcOperations,
            role: String? = null,
            login: Login = Login.CORE,
            group: String = CORE_GROUP,
        ): List<String> {
            val subject = role ?: jdbc.queryForObject("select current_user::text", String::class.java)
            val parameters = mapOf("role" to subject, "group" to group, "presets" to PRESETS_REFUSED.joinToString(","))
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
        private const val SERVER_SCHEMAS = "('pg_catalog'::regnamespace, 'pg_toast'::regnamespace)"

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
                "the role is a member of a role other than the core's group, or the group has powers of its own",
                """
                with $SUBJECT
                select r.rolname
                  from subject s, pg_roles r
                 where r.oid <> s.oid
                   and pg_has_role(s.oid, r.oid, 'MEMBER')
                   and (r.rolname <> :group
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
                "the role may hand its membership of a role on to other roles",
                """
                with $SUBJECT
                select g.rolname
                  from subject s
                  join pg_auth_members m on m.member = s.oid
                  join pg_roles g on g.oid = m.roleid
                 where m.admin_option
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
                   and c.relnamespace not in ('pg_catalog'::regnamespace, 'information_schema'::regnamespace)
                   and has_table_privilege(s.oid, c.oid,
                           'TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, SELECT WITH GRANT OPTION, ' ||
                           'INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION, DELETE WITH GRANT OPTION')
                 order by 1
                """,
            ),
            // The server's own tables hold what the policy hides. Its statistics keep sample
            // values of every tenant; the tables behind long values (TOAST) keep the values
            // themselves; some of its functions read the files of any table. A new server gives
            // none of that to ordinary roles. So every right on the server's own tables, columns,
            // functions and schemas is compared with what a new server gives, and any that was
            // added for this role, for a role it belongs to, or for everyone, is named. A right
            // given to everyone is the easy one to miss: it makes this role look ordinary.
            Rule(
                "R2",
                "a right on one of the server's own tables, functions or schemas that a new server does not give",
                """
                with $SUBJECT,
                given as (
                    select c.oid::regclass::text as object, c.relowner as owner,
                           coalesce(c.relacl, acldefault('r', c.relowner)) as now,
                           coalesce(i.initprivs, acldefault('r', c.relowner)) as new_server
                      from pg_class c
                      left join pg_init_privs i
                             on i.classoid = 'pg_class'::regclass and i.objoid = c.oid and i.objsubid = 0
                     where c.relnamespace in $SERVER_SCHEMAS
                    union all
                    select format('%s (%I)', c.oid::regclass, a.attname), c.relowner, a.attacl, i.initprivs
                      from pg_class c
                      join pg_attribute a on a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped
                                         and a.attacl is not null
                      left join pg_init_privs i
                             on i.classoid = 'pg_class'::regclass and i.objoid = c.oid and i.objsubid = a.attnum
                     where c.relnamespace in $SERVER_SCHEMAS
                    union all
                    select p.oid::regprocedure::text, p.proowner,
                           coalesce(p.proacl, acldefault('f', p.proowner)),
                           coalesce(i.initprivs, acldefault('f', p.proowner))
                      from pg_proc p
                      left join pg_init_privs i
                             on i.classoid = 'pg_proc'::regclass and i.objoid = p.oid and i.objsubid = 0
                     where p.pronamespace = 'pg_catalog'::regnamespace
                    union all
                    select 'schema ' || n.nspname, n.nspowner,
                           coalesce(n.nspacl, acldefault('n', n.nspowner)),
                           coalesce(i.initprivs, acldefault('n', n.nspowner))
                      from pg_namespace n
                      left join pg_init_privs i
                             on i.classoid = 'pg_namespace'::regclass and i.objoid = n.oid and i.objsubid = 0
                     where n.oid in $SERVER_SCHEMAS
                )
                select distinct g.object
                  from subject s, given g, aclexplode(g.now) a
                 where a.grantee <> g.owner
                   and (a.grantee = 0 or pg_has_role(s.oid, a.grantee, 'MEMBER'))
                   and not exists (select 1
                                     from aclexplode(g.new_server) i
                                    where i.grantee = a.grantee and i.privilege_type = a.privilege_type)
                 order by 1
                """,
            ),
            // An extension can also keep a function from ordinary roles. One grant of such a
            // function is a way round. A function of our own that only the group may run is not
            // one of these.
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
                "the role is not a direct member of the core's group",
                """
                with $SUBJECT
                select :group::text
                  from subject s
                 where not exists (
                       select 1
                         from pg_auth_members m
                         join pg_roles g on g.oid = m.roleid
                        where g.rolname = :group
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
                "a setting is preset for the role or the database that changes what a statement means or who runs it",
                """
                with $SUBJECT
                select setting
                  from subject s, pg_db_role_setting x, unnest(x.setconfig) as setting
                 where (lower(split_part(setting, '=', 1)) = any (string_to_array(:presets, ','))
                        or lower(setting) like 'nitasi.%')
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
