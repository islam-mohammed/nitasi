package sa.nitasi.core.tenancy.routing.planted

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement
import javax.sql.DataSource

/*
 * Planted faults for DatabaseAccessRuleTest: each class reaches a database in one of the ways
 * that go round the routing. None of this code is ever run.
 */

class Unwraps {
    fun driverConnection(connection: Connection): Connection = connection.unwrap(Connection::class.java)
}

class AsksWhatIsBehind {
    fun isDriver(connection: Connection): Boolean = connection.isWrapperFor(Connection::class.java)
}

class UnwrapsAStatement {
    fun driverStatement(statement: PreparedStatement): Statement = statement.unwrap(Statement::class.java)
}

class UnwrapsADataSource {
    fun driverSource(source: DataSource): DataSource = source.unwrap(DataSource::class.java)
}

class UnwrapsThroughAReference {
    val unwrap: (Connection, Class<Connection>) -> Connection = Connection::unwrap
}

class UnwrapsInsideALambda {
    fun later(connection: Connection): () -> Connection = { connection.unwrap(Connection::class.java) }
}

class TakesTheConnectionOfAStatement {
    fun behind(statement: Statement): Connection = statement.connection
}

class TakesTheConnectionOfTheMetadata {
    fun behind(connection: Connection): Connection = connection.metaData.connection
}

class TakesAConnectionByHand {
    fun open(source: DataSource): Connection = source.connection
}

class OpensAConnectionOfItsOwn {
    fun open(): Connection = DriverManager.getConnection("jdbc:postgresql://db.example.sa/synthetic")
}

class MakesADataSourceOfItsOwn {
    fun make(): DataSource = SingleConnectionDataSource("jdbc:postgresql://db.example.sa/synthetic", true)
}

/** The way that is allowed. */
class UsesTheTemplate {
    fun read(jdbc: JdbcTemplate): List<Map<String, Any?>> = jdbc.queryForList("select 1")

    fun readWithTheConnection(jdbc: JdbcTemplate): Boolean? =
        jdbc.execute { connection: Connection -> connection.createStatement().use { it.execute("select 1") } }
}
