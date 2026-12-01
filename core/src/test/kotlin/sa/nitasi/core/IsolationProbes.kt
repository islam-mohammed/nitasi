package sa.nitasi.core

import org.springframework.context.annotation.Profile
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.StatementCallback
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import sa.nitasi.core.organisation.Code
import sa.nitasi.core.organisation.DepartmentKind
import sa.nitasi.core.organisation.FacilityId
import sa.nitasi.core.organisation.Names
import sa.nitasi.core.organisation.NewDepartment
import sa.nitasi.core.organisation.NewFacility
import sa.nitasi.core.organisation.OrganisationChangeRefused
import sa.nitasi.core.organisation.OrganisationChanges
import sa.nitasi.core.organisation.OrganisationDirectory
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.web.TenantFromAddress
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The profile under which the end-to-end isolation tests add [IsolationProbes] to the core. */
internal const val ISOLATION_TEST_PROFILE = "isolation-test"

/**
 * What the end-to-end isolation tests ask for through a web address, since the core has no
 * screens yet. Nothing like it is in the core itself.
 *
 * The first half is a module as a screen will call it: the organisation module's own lookup and
 * changes. The second half is what must stay harmless whoever writes it: SQL of the caller's
 * choosing run as the bound tenant, work handed to another thread, and a second binding. Each
 * answers in plain text, and a refusal as `refused: <kind>: <message>` with status 409, so that a
 * test can read why.
 */
@Profile(ISOLATION_TEST_PROFILE)
@RestController
@RequestMapping(IsolationProbes.PATH)
internal class IsolationProbes(
    private val directory: OrganisationDirectory,
    private val changes: OrganisationChanges,
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
) {

    /** How many requests got as far as this class. A request refused at the door must not. */
    val calls = AtomicInteger()

    private val riyadh = ZoneId.of("Asia/Riyadh")

    @ModelAttribute
    fun count() {
        calls.incrementAndGet()
    }

    // ---- A module, as a screen will call it ----

    /** The bound tenant's facilities, one `CODE=id` on each line. */
    @GetMapping("/facilities")
    fun facilities(): String = directory.facilities().joinToString("\n") { "${it.code}=${it.id.value}" }

    @GetMapping("/facilities/{id}")
    fun facility(@PathVariable id: UUID): ResponseEntity<String> =
        directory.facility(FacilityId(id))?.let { ResponseEntity.ok(it.code.value) } ?: ResponseEntity.notFound().build()

    @PostMapping("/facilities")
    fun addFacility(@RequestParam code: String): ResponseEntity<String> = answering {
        changes.addFacility(NewFacility(Code.of(code), Names("منشأة تجريبية", "Synthetic Facility"), riyadh)).id.value.toString()
    }

    @PostMapping("/departments")
    fun addDepartment(@RequestParam facility: UUID, @RequestParam code: String): ResponseEntity<String> = answering {
        changes.addDepartment(NewDepartment(FacilityId(facility), Code.of(code), Names("قسم تجريبي", "Synthetic Department"), DepartmentKind.WARD))
            .id.value.toString()
    }

    // ---- What must stay harmless, whoever writes it ----

    /**
     * Runs each line of the body as one statement, all in one transaction, through the template
     * that every module gets. It stands for code that forgets the tenant, and for SQL that an
     * attacker managed to have the core run. Answers one line for each statement: its rows, with
     * `|` between columns and `;` between rows, or the number of rows it changed.
     */
    @PostMapping("/sql")
    fun sql(@RequestBody statements: String): ResponseEntity<String> = answering { transactions.execute { run(statements) }!! }

    /** The same with no transaction, which the routing refuses (rule R8). */
    @PostMapping("/sql-outside-a-transaction")
    fun sqlOutsideATransaction(@RequestBody statements: String): ResponseEntity<String> = answering { run(statements) }

    /** Reads the facilities on another thread, as code that hands its work on would: [how] is the kind of thread. */
    @GetMapping("/on-another-thread")
    fun onAnotherThread(@RequestParam how: String): ResponseEntity<String> = answering {
        val reading = Callable { directory.facilities().joinToString(",") { it.code.value } }
        when (how) {
            "platform-thread" -> Executors.newSingleThreadExecutor().use { it.submit(reading).get() }
            "virtual-thread" -> Executors.newVirtualThreadPerTaskExecutor().use { it.submit(reading).get() }
            "common-pool" -> CompletableFuture.supplyAsync { reading.call() }.get()
            else -> throw IllegalArgumentException("Unknown kind of thread: $how")
        }
    }

    /** Tries to bind [tenant] inside a request that already has its own, and to read as it. */
    @GetMapping("/bind-again")
    fun bindAgain(@RequestParam tenant: String): ResponseEntity<String> = answering {
        TenantBinder.bind(TenantId.parse(tenant)) { directory.facilities().joinToString(",") { it.code.value } }
    }

    private fun run(statements: String): String = statements.lines().filter { it.isNotBlank() }.joinToString("\n") { sql ->
        jdbc.execute(
            StatementCallback { statement ->
                if (!statement.execute(sql)) return@StatementCallback statement.updateCount.toString()
                statement.resultSet.use { rows ->
                    val columns = rows.metaData.columnCount
                    buildList {
                        while (rows.next()) add((1..columns).joinToString("|") { rows.getString(it) ?: "null" })
                    }.joinToString(";")
                }
            },
        )!!
    }

    private fun answering(work: () -> String): ResponseEntity<String> =
        try {
            ResponseEntity.ok(work())
        } catch (failure: Exception) {
            // A refusal of the routing is for the door to answer (TenantFromAddress).
            if (TenantFromAddress.notServed(failure) != null) throw failure
            val cause = generateSequence<Throwable>(failure) { it.cause }.take(50).last()
            val why = if (cause is OrganisationChangeRefused) cause.reason.name else cause.message
            ResponseEntity.status(409).body("refused: ${cause.javaClass.simpleName}: $why")
        }

    companion object {
        const val PATH = "/api/test/isolation"
    }
}
