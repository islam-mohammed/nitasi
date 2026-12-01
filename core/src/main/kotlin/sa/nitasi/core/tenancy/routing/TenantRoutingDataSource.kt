package sa.nitasi.core.tenancy.routing

import org.springframework.jdbc.datasource.AbstractDataSource
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.NoTransaction
import sa.nitasi.core.tenancy.NotThisTenantsConnection
import sa.nitasi.core.tenancy.TenantId
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLFeatureNotSupportedException
import java.sql.Savepoint
import java.sql.Statement

/**
 * The only way module code reaches a database (docs/tenancy.md, "How one request reaches its
 * data"). It is the core's `DataSource`, so `JdbcTemplate`, `JdbcClient` and `@Transactional`
 * all go through it.
 *
 * **No tenant, no connection.** It reads the bound tenant and asks for that tenant's database.
 * With no tenant bound it refuses before any database is touched. It never takes a tenant from
 * anywhere else.
 */
internal class TenantRoutingDataSource(private val connectionFor: (TenantId) -> Connection) : AbstractDataSource() {

    override fun getConnection(): Connection = connectionFor(CurrentTenant.get())

    /** Each database has one login for the core, which the catalogue names. A caller cannot choose another. */
    override fun getConnection(username: String?, password: String?): Connection =
        throw SQLFeatureNotSupportedException("The core's login to a tenant database comes from the catalogue")
}

/**
 * A connection taken for one tenant.
 *
 * - **The tenant is the first statement of each transaction** (rule R7). Before the first
 *   statement of a transaction is made, this sets `nitasi.tenant_id` for that transaction only.
 *   PostgreSQL forgets it when the transaction ends, so the next transaction sets it again.
 * - **No statement outside a transaction** (rule R8). With auto-commit on, each statement would
 *   be a transaction of its own with no tenant, so it is refused here with a clear message.
 * - **Only while its own tenant is bound.** A statement is made only while the bound tenant is
 *   the one this connection was taken for. A connection kept beyond its work, used under another
 *   tenant's work or handed to another thread is refused.
 *
 * - **The driver's own connection is not handed out.** `unwrap` is refused. The pool does not
 *   follow the driver's connection, so one that code kept would go on working after this
 *   connection went back to the pool, for whichever tenant uses it next.
 *
 * What this class does not follow (docs/tenancy.md, known limit 11):
 *
 * - A statement or an open result, once made, is checked no more. If code keeps one where another
 *   tenant's work can reach it while this connection's transaction is still open, it still
 *   answers for this connection's tenant.
 * - The driver's connection can still be reached in two steps, through a statement or the
 *   metadata. While this connection is out, that finds no tenant set or this connection's own.
 *   Kept beyond that, it finds whichever tenant uses the connection next.
 *
 * Both take code that manages a connection by hand. A build rule (`DatabaseAccessRuleTest`)
 * refuses the calls that do so in the core's own code.
 */
internal class RoutedConnection(private val connection: Connection, val tenant: TenantId) : Connection by connection {

    @Volatile
    private var tenantSet = false

    private fun <T> forTenant(make: () -> T): T {
        if (CurrentTenant.orNull() != tenant) throw NotThisTenantsConnection()
        if (connection.autoCommit) throw NoTransaction()
        if (!tenantSet) {
            connection.prepareStatement("select set_config('nitasi.tenant_id', ?, true)").use {
                it.setString(1, tenant.toString())
                it.execute()
            }
            tenantSet = true
        }
        return make()
    }

    // Each of these ends a transaction or may start one. The next statement sets the tenant again.

    override fun setAutoCommit(autoCommit: Boolean) {
        tenantSet = false
        connection.autoCommit = autoCommit
    }

    override fun commit() {
        tenantSet = false
        connection.commit()
    }

    override fun rollback() {
        tenantSet = false
        connection.rollback()
    }

    // Everything that makes a statement. A savepoint is a statement too, and the tenant must be
    // set before it, so that going back to the savepoint keeps the tenant.

    override fun createStatement(): Statement = forTenant { connection.createStatement() }

    override fun createStatement(resultSetType: Int, resultSetConcurrency: Int): Statement =
        forTenant { connection.createStatement(resultSetType, resultSetConcurrency) }

    override fun createStatement(resultSetType: Int, resultSetConcurrency: Int, resultSetHoldability: Int): Statement =
        forTenant { connection.createStatement(resultSetType, resultSetConcurrency, resultSetHoldability) }

    override fun prepareStatement(sql: String?): PreparedStatement = forTenant { connection.prepareStatement(sql) }

    override fun prepareStatement(sql: String?, resultSetType: Int, resultSetConcurrency: Int): PreparedStatement =
        forTenant { connection.prepareStatement(sql, resultSetType, resultSetConcurrency) }

    override fun prepareStatement(sql: String?, resultSetType: Int, resultSetConcurrency: Int, resultSetHoldability: Int): PreparedStatement =
        forTenant { connection.prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability) }

    override fun prepareStatement(sql: String?, autoGeneratedKeys: Int): PreparedStatement =
        forTenant { connection.prepareStatement(sql, autoGeneratedKeys) }

    override fun prepareStatement(sql: String?, columnIndexes: IntArray?): PreparedStatement =
        forTenant { connection.prepareStatement(sql, columnIndexes) }

    override fun prepareStatement(sql: String?, columnNames: Array<out String>?): PreparedStatement =
        forTenant { connection.prepareStatement(sql, columnNames) }

    override fun prepareCall(sql: String?): CallableStatement = forTenant { connection.prepareCall(sql) }

    override fun prepareCall(sql: String?, resultSetType: Int, resultSetConcurrency: Int): CallableStatement =
        forTenant { connection.prepareCall(sql, resultSetType, resultSetConcurrency) }

    override fun prepareCall(sql: String?, resultSetType: Int, resultSetConcurrency: Int, resultSetHoldability: Int): CallableStatement =
        forTenant { connection.prepareCall(sql, resultSetType, resultSetConcurrency, resultSetHoldability) }

    override fun setSavepoint(): Savepoint = forTenant { connection.setSavepoint() }

    override fun setSavepoint(name: String?): Savepoint = forTenant { connection.setSavepoint(name) }

    // The driver's own connection is not handed out (see above).

    override fun <T : Any?> unwrap(iface: Class<T>?): T =
        throw SQLFeatureNotSupportedException("The routing does not hand out the driver's own connection (docs/tenancy.md)")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    override fun toString() = "RoutedConnection(tenant=$tenant)"
}
