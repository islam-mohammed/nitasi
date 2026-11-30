package sa.nitasi.core.tenancy.routing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.NoTransaction
import sa.nitasi.core.tenancy.NotThisTenantsConnection
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLFeatureNotSupportedException
import java.sql.Savepoint
import java.sql.Statement
import java.time.Duration
import java.util.UUID

/**
 * The connection that the routing hands out, and the `DataSource` in front of it
 * (docs/tenancy.md, rules R7 and R8). No database is needed: a stand-in connection records what
 * it was asked to do.
 */
class RoutedConnectionTest {

    private val tenant = TenantId.of(UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70"))
    private val other = TenantId.of(UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f71"))

    /** Records what the connection was asked to do, and keeps the auto-commit mode as a real one does. */
    private class StandIn {
        val calls = mutableListOf<String>()
        var autoCommit = true

        val connection: Connection = proxy(Connection::class.java) { method, arguments ->
            when (method.name) {
                "getAutoCommit" -> autoCommit
                "setAutoCommit" -> {
                    autoCommit = arguments[0] as Boolean
                    calls += "setAutoCommit($autoCommit)"
                    null
                }
                "prepareStatement" -> {
                    calls += "prepare: ${arguments[0]}"
                    statement(PreparedStatement::class.java)
                }
                "prepareCall" -> {
                    calls += "call: ${arguments[0]}"
                    statement(CallableStatement::class.java)
                }
                "createStatement" -> {
                    calls += "createStatement"
                    statement(Statement::class.java)
                }
                "setSavepoint" -> {
                    calls += "setSavepoint"
                    proxy(Savepoint::class.java) { _, _ -> null }
                }
                else -> {
                    calls += method.name
                    null
                }
            }
        }

        private fun <T : Statement> statement(type: Class<T>): T = proxy(type) { method, arguments ->
            when (method.name) {
                "setString" -> {
                    calls += "  parameter ${arguments[0]} = ${arguments[1]}"
                    null
                }
                "execute" -> {
                    calls += "  execute"
                    true
                }
                else -> null
            }
        }

        companion object {
            fun <T : Any> proxy(type: Class<T>, answer: (Method, Array<Any?>) -> Any?): T = type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments -> answer(method, arguments ?: emptyArray()) },
            )
        }
    }

    private val setsTheTenant = listOf(
        "prepare: select set_config('nitasi.tenant_id', ?, true)",
        "  parameter 1 = $tenant",
        "  execute",
    )

    @Test
    fun `the first statement of a transaction is the tenant, set for that transaction only`() {
        val standIn = StandIn()
        val routed = RoutedConnection(standIn.connection, tenant)

        TenantBinder.bind(tenant) {
            routed.autoCommit = false
            routed.prepareStatement("select 1")
            routed.createStatement()
        }

        // `true` as the third argument is what makes it last for the transaction only (rule R7).
        assertThat(standIn.calls)
            .containsExactly("setAutoCommit(false)", *setsTheTenant.toTypedArray(), "prepare: select 1", "createStatement")
    }

    @Test
    fun `each transaction on the connection sets the tenant again`() {
        val standIn = StandIn()
        val routed = RoutedConnection(standIn.connection, tenant)
        val setting = setsTheTenant.first()

        TenantBinder.bind(tenant) {
            routed.autoCommit = false
            routed.createStatement()
            routed.createStatement()
            assertThat(standIn.calls.count { it == setting }).describedAs("once in the first transaction").isEqualTo(1)

            routed.commit()
            routed.createStatement()
            assertThat(standIn.calls.count { it == setting }).describedAs("again after a commit").isEqualTo(2)

            routed.rollback()
            routed.setSavepoint()
            assertThat(standIn.calls.count { it == setting }).describedAs("again after a rollback, and before the savepoint").isEqualTo(3)
            assertThat(standIn.calls.last()).isEqualTo("setSavepoint")

            routed.autoCommit = true
            routed.autoCommit = false
            routed.prepareCall("call something()")
            assertThat(standIn.calls.count { it == setting }).describedAs("again after auto-commit went on and off").isEqualTo(4)
        }
    }

    /** Every way that `java.sql.Connection` has to make a statement or a savepoint, in this Java or a later one. */
    private val makers: List<Method> = Connection::class.java.methods.filter {
        Statement::class.java.isAssignableFrom(it.returnType) || Savepoint::class.java.isAssignableFrom(it.returnType)
    }

    private fun call(maker: Method, on: Connection): Throwable? {
        val arguments = maker.parameterTypes.map { type ->
            when (type) {
                Int::class.javaPrimitiveType -> 0
                String::class.java -> "select 1"
                IntArray::class.java -> IntArray(0)
                Array<String>::class.java -> emptyArray<String>()
                else -> null
            }
        }
        return try {
            maker.invoke(on, *arguments.toTypedArray())
            null
        } catch (e: InvocationTargetException) {
            e.targetException
        }
    }

    @Test
    fun `no statement of any kind is made outside a transaction`() {
        assertThat(makers).hasSizeGreaterThanOrEqualTo(14)
        makers.forEach { maker ->
            val standIn = StandIn()
            val routed = RoutedConnection(standIn.connection, tenant)

            val refused = TenantBinder.bind(tenant) { call(maker, routed) }

            assertThat(refused).describedAs(maker.toString()).isInstanceOf(NoTransaction::class.java)
            assertThat(standIn.calls).describedAs("${maker.name} reached the database").isEmpty()
        }
    }

    @Test
    fun `no statement of any kind is made while another tenant, or none, is bound`() {
        makers.forEach { maker ->
            val standIn = StandIn().apply { autoCommit = false }
            val routed = RoutedConnection(standIn.connection, tenant)

            assertThat(call(maker, routed)).describedAs("nothing bound: $maker").isInstanceOf(NotThisTenantsConnection::class.java)
            assertThat(TenantBinder.bind(other) { call(maker, routed) }).describedAs("another tenant bound: $maker")
                .isInstanceOf(NotThisTenantsConnection::class.java)
            assertThat(standIn.calls).describedAs("${maker.name} reached the database").isEmpty()
        }
    }

    @Test
    fun `every kind of statement sets the tenant first`() {
        makers.forEach { maker ->
            val standIn = StandIn().apply { autoCommit = false }
            val routed = RoutedConnection(standIn.connection, tenant)

            assertThat(TenantBinder.bind(tenant) { call(maker, routed) }).describedAs(maker.toString()).isNull()

            assertThat(standIn.calls.take(3)).describedAs(maker.toString()).isEqualTo(setsTheTenant)
            assertThat(standIn.calls).describedAs("then the statement itself, and nothing else: $maker").hasSize(4)
        }
    }

    @Test
    fun `ending a transaction and closing need no tenant`() {
        val standIn = StandIn().apply { autoCommit = false }
        val routed = RoutedConnection(standIn.connection, tenant)

        routed.commit()
        routed.rollback()
        routed.autoCommit = true
        routed.close()

        assertThat(standIn.calls).containsExactly("commit", "rollback", "setAutoCommit(true)", "close")
    }

    // The DataSource

    @Test
    fun `the data source asks for the bound tenant's connection, and for nothing when none is bound`() {
        val asked = mutableListOf<TenantId>()
        val standIn = StandIn()
        val source = TenantRoutingDataSource {
            asked += it
            RoutedConnection(standIn.connection, it)
        }

        assertThatThrownBy { source.connection }.isInstanceOf(NoTenantBound::class.java)
        assertThat(asked).describedAs("nothing was asked of the routing").isEmpty()

        TenantBinder.bind(tenant) { assertThat((source.connection as RoutedConnection).tenant).isEqualTo(tenant) }
        assertThat(asked).containsExactly(tenant)
    }

    @Test
    fun `a caller cannot choose the login`() {
        val source = TenantRoutingDataSource { throw AssertionError("not reached") }

        assertThatThrownBy { TenantBinder.bind(tenant) { source.getConnection("nitasi_owner", "anything") } }
            .isInstanceOf(SQLFeatureNotSupportedException::class.java)
    }

    // Settings

    @Test
    fun `an SSL mode that can fall back to no encryption is refused`() {
        listOf("disable", "require", "verify-ca", "verify-full").forEach { PoolSettings(sslMode = it) }

        listOf("prefer", "allow", "", "VERIFY-FULL", "verify-full&options=-c nitasi.tenant_id=x").forEach {
            assertThatThrownBy { PoolSettings(sslMode = it) }.describedAs(it).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(PoolSettings().sslMode).describedAs("the default").isEqualTo("verify-full")
    }

    @Test
    fun `the catalogue's address carries no settings`() {
        fun settings(url: String) = TenancySettings(url, "nitasi_core_catalogue", "not-a-real-password")

        assertThat(settings("jdbc:postgresql://db.example.sa:5432/nitasi_catalogue").catalogueRefresh).isEqualTo(Duration.ofMinutes(1))
        listOf(
            "jdbc:postgresql://db.example.sa/nitasi_catalogue?options=-c%20nitasi.tenant_id=x",
            "jdbc:postgresql://db.example.sa/nitasi_catalogue?password=hunter2",
            "jdbc:mysql://db.example.sa/nitasi_catalogue",
            "db.example.sa",
        ).forEach {
            assertThatThrownBy { settings(it) }.describedAs(it).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(settings("jdbc:postgresql://db.example.sa/nitasi_catalogue").toString()).doesNotContain("not-a-real-password")
    }
}
