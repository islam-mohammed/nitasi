package sa.nitasi.core.tenancy

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** The tenant ID and the binding (docs/tenancy.md, "Carrying the tenant inside the core"). No database needed. */
class TenantBindingTest {

    private val clinicA = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    private val clinicB = TenantId.parse("0196f3a2-7c1e-7d4b-a210-2b3c4d5e6f71")

    @Test
    fun `a tenant ID is a version 7 UUID written in full, and nothing else`() {
        assertThat(TenantId.parse("0196F3A2-7C1E-7D4B-9A10-2B3C4D5E6F70")).isEqualTo(clinicA)
        assertThat(TenantId.of(clinicA.value)).isEqualTo(clinicA)
        assertThat(clinicA.toString()).isEqualTo("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")

        listOf(
            "00000000-0000-0000-0000-000000000000", // empty
            "aaaaaaaa-0000-0000-0000-000000000001", // no version
            UUID.randomUUID().toString(), // version 4
            "0196f3a2-7c1e-7d4b-1a10-2b3c4d5e6f70", // version 7, wrong variant
            "1-2-3-4-5", // a shortened form that Java accepts
            "0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70 ",
            "not a tenant",
            "",
        ).forEach { text ->
            assertThatThrownBy { TenantId.parse(text) }
                .describedAs("'%s'", text)
                .isInstanceOf(IllegalArgumentException::class.java)
                // A fixed message: the refused value may come from outside, so it is not repeated.
                .message().isIn("Not a tenant ID", "A tenant ID is a version 7 UUID (docs/tenancy.md, rule T3)")
        }
    }

    @Test
    fun `with no tenant bound, reading it is refused`() {
        assertThat(CurrentTenant.isBound).isFalse()
        assertThat(CurrentTenant.orNull()).isNull()
        assertThatThrownBy { CurrentTenant.get() }.isInstanceOf(NoTenantBound::class.java)
    }

    @Test
    fun `the tenant is bound for the work, and gone when it ends`() {
        val seen = TenantBinder.bind(clinicA) { CurrentTenant.get() }

        assertThat(seen).isEqualTo(clinicA)
        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `the tenant is gone when the work fails`() {
        assertThatThrownBy { TenantBinder.bind(clinicA) { error("the work failed") } }
            .hasMessage("the work failed")

        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `a second binding is refused, for another tenant or the same one, and the first stays`() {
        TenantBinder.bind(clinicA) {
            listOf(clinicB, clinicA).forEach { second ->
                var ran = false
                assertThatThrownBy { TenantBinder.bind(second) { ran = true } }
                    .isInstanceOf(TenantAlreadyBound::class.java)
                assertThat(ran).isFalse()
                assertThat(CurrentTenant.get()).isEqualTo(clinicA)
            }
        }
    }

    @Test
    fun `work handed to another thread has no tenant`() {
        val (onPlatformThread, onVirtualThread, onCommonPool) = TenantBinder.bind(clinicA) {
            val platform = Executors.newSingleThreadExecutor().use { it.submit<Boolean> { CurrentTenant.isBound }.get() }
            val virtual = Executors.newVirtualThreadPerTaskExecutor().use { it.submit<Boolean> { CurrentTenant.isBound }.get() }
            val pool = CompletableFuture.supplyAsync { CurrentTenant.isBound }.get()
            Triple(platform, virtual, pool)
        }

        assertThat(onPlatformThread).isFalse()
        assertThat(onVirtualThread).isFalse()
        assertThat(onCommonPool).isFalse()
    }

    @Test
    fun `work on two threads at once keeps its own tenant`() {
        val results = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            (1..200).map { n ->
                val tenant = if (n % 2 == 0) clinicA else clinicB
                threads.submit<Boolean> {
                    TenantBinder.bind(tenant) {
                        Thread.yield()
                        CurrentTenant.get() == tenant
                    }
                }
            }.map { it.get() }
        }

        assertThat(results).containsOnly(true)
    }
}
