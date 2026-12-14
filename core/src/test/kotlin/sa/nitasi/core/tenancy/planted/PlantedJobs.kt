package sa.nitasi.core.tenancy.planted

import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantTurn
import java.time.Duration

/*
 * Planted faults for TenantJobsRuleTest: jobs in each of the ways Kotlin can write one. None of it
 * runs; the rule reads the compiled classes. Never copy this into the core.
 */

class AJobOfItsOwn : TenantJob<Unit> {
    override val name = "planted"
    override fun forTenant() {}
    override fun afterRound(turns: List<TenantTurn<Unit>>, lastPause: Duration): Duration = Duration.ofSeconds(1)
}

object AJobAsAnObject : TenantJob<Int> {
    override val name = "planted"
    override fun forTenant() = 1
    override fun afterRound(turns: List<TenantTurn<Int>>, lastPause: Duration): Duration = Duration.ofSeconds(1)
}

class MakesAJobInside {
    fun job(): TenantJob<Unit> = object : TenantJob<Unit> {
        override val name = "planted"
        override fun forTenant() {}
        override fun afterRound(turns: List<TenantTurn<Unit>>, lastPause: Duration): Duration = Duration.ofSeconds(1)
    }
}

/** A job by inheritance: it is a job, whatever its own class says. */
open class AJobToExtend : TenantJob<Unit> {
    override val name = "planted"
    override fun forTenant() {}
    override fun afterRound(turns: List<TenantTurn<Unit>>, lastPause: Duration): Duration = Duration.ofSeconds(1)
}

class ExtendsAJob : AJobToExtend()

/** Uses the turns a job is told of, which every module may do, and is no job. */
class OnlyReadsTurns {
    fun done(turn: TenantTurn<Int>) = turn is TenantTurn.Done
}
