package sa.nitasi.core.organisation

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.ZoneId

/** The rules for what a facility or department may be called. No database. */
class OrganisationTypesTest {

    @Test
    fun `a code is 1 to 20 capital Latin letters, digits and inner hyphens`() {
        listOf("A", "ER", "RUH-MAIN", "WARD-3B", "12345678901234567890").forEach {
            assertThat(Code.of(it).value).isEqualTo(it)
        }
        listOf("", "er", "RUH MAIN", "-ER", "ER-", "123456789012345678901", "طوارئ", "ER\n", "É").forEach {
            assertThatThrownBy { Code.of(it) }.describedAs("'%s'", it).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(Code.of("ER")).isEqualTo(Code.of("ER")).hasSameHashCodeAs(Code.of("ER"))
    }

    @Test
    fun `a name is not empty, not padded, has no control character and at most 200 characters`() {
        val names = Names.of("  قسم الطوارئ ", " Emergency Department\t")
        assertThat(names).isEqualTo(Names("قسم الطوارئ", "Emergency Department"))

        assertThat(Names("ا".repeat(200), "a".repeat(200)).arabic).hasSize(200)
        // Characters, not UTF-16 units: a name of 200 characters outside the basic plane is allowed.
        assertThat(Names("🏥".repeat(200), "Hospital").arabic.codePointCount(0, 400)).isEqualTo(200)

        listOf(
            "" to "Empty",
            " قسم" to "Padded",
            "قسم\nالطوارئ" to "Line break",
            "ا".repeat(201) to "Too long",
            " قسم" to "Padded with a non-breaking space",
        ).forEach { (arabic, why) ->
            assertThatThrownBy { Names(arabic, "Emergency") }.describedAs(why).isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { Names("قسم الطوارئ", arabic) }.describedAs("English: $why").isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { Names.of("   ", "Emergency") }.hasMessageContaining("Arabic name is empty")
    }

    @Test
    fun `a facility's time zone is a named region, never a bare offset`() {
        val names = Names("المستشفى", "The Hospital")
        assertThat(NewFacility(Code.of("H1"), names, ZoneId.of("Asia/Riyadh")).timeZone.id).isEqualTo("Asia/Riyadh")
        listOf("UTC", "Z", "+03:00", "UTC+03:00", "GMT").forEach {
            assertThatThrownBy { NewFacility(Code.of("H1"), names, ZoneId.of(it)) }
                .describedAs(it).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `the department kinds are the clinical advisor's list, stored as the database holds them`() {
        assertThat(DepartmentKind.entries.map { it.stored }).containsExactly(
            "outpatient_clinic", "emergency", "day_care", "ward", "critical_care", "procedural_unit",
            "laboratory", "imaging", "pharmacy", "rehabilitation", "administration",
        )
        DepartmentKind.entries.forEach { assertThat(DepartmentKind.fromStored(it.stored)).isEqualTo(it) }
        assertThatThrownBy { DepartmentKind.fromStored("WARD") }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
